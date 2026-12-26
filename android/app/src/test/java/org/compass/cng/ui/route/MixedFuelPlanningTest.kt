package org.compass.cng.ui.route

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.domain.system.BackendSystemInfoRepository
import org.compass.cng.domain.vehicle.InMemoryVehicleProfileRepository
import org.compass.cng.domain.vehicle.VehicleProfile
import org.compass.cng.navigation.NavigationState
import org.compass.cng.testing.StraightRoadRepository
import org.compass.cng.testing.StraightRoadRepository.Companion.at
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MixedFuelPlanningTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repository = StraightRoadRepository()
    private val profiles = InMemoryVehicleProfileRepository().apply {
        save(VehicleProfile("van", "Van", 230.0, 30.0, 280.0, 30.0, FuelType.CNG, FuelType.DIESEL))
        select("van")
    }

    private fun stop(id: String, km: Int, fuel: FuelType) =
        SelectedCngStop(id, "S$id", null, null, at(km), fuelType = fuel)

    private fun TestScope.planner(version: String = "0.9.0"): RoutePlannerViewModel {
        val info = object : BackendSystemInfoRepository {
            override suspend fun load() = BackendSystemInfo("compass-api", version, "ok")
        }
        val vm = RoutePlannerViewModel(repository, vehicleProfileRepository = profiles,
            backendSystemInfoRepository = info)
        advanceUntilIdle()
        vm.updateOriginLatitude("45.0"); vm.updateOriginLongitude("9.0")
        vm.updateDestinationLatitude("40.0"); vm.updateDestinationLongitude("9.0")
        vm.applyRouteInputs()
        advanceUntilIdle()
        assertEquals(at(500), vm.uiState.value.baseRoute?.destination)
        vm.openPredictiveRange()
        return vm
    }

    private fun proposeGasThenDiesel() {
        repository.plan = { call ->
            StraightRoadRepository.suggestion(PredictiveSuggestionState.MIXED_FUEL, 230.0, call.gasKm, 30.0,
                StraightRoadRepository.mixedPlan(call.reserveFuel, stop("1", 100, FuelType.CNG) to 0,
                    stop("9", 250, FuelType.DIESEL) to 0),
                reserveFuel = call.reserveFuel)
        }
    }

    private fun TestScope.proposal(vm: RoutePlannerViewModel) {
        proposeGasThenDiesel()
        vm.updateEstimatedRemainingRange("150")
        vm.evaluatePredictiveRange()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.gasolineFallbackPromptVisible)
        assertTrue(repository.planCalls.isEmpty())
        vm.updateEstimatedRemainingGasolineRange("0")
        vm.evaluatePredictiveRangeWithGasolineFallback()
        advanceUntilIdle()
    }

    @Test
    fun gasComesFirstThenTheDriverIsAskedAndThePlanWaitsForAcceptance() = runTest {
        val vm = planner()
        proposal(vm)
        assertEquals(FuelType.DIESEL, repository.planCalls.single().reserveFuel.fuelType)
        assertEquals(0.0, repository.planCalls.single().reserveFuel.estimatedRemainingRangeKm, 0.0)
        assertEquals(280.0, repository.planCalls.single().reserveFuel.fullRangeKm!!, 0.0)
        assertEquals(PlannerStage.PREDICTIVE_ITINERARY, vm.uiState.value.stage)
        assertTrue(vm.uiState.value.plannedIntermediateStops.isEmpty())
        assertEquals(NavigationState().route, vm.navigationState.value.route)
        // The residual range belongs to the trip, never to the profile.
        assertEquals(280.0, profiles.load().selectedProfile!!.effectiveGasolineRangeKm, 0.0)

        vm.acceptMixedFuelPlan()
        advanceUntilIdle()
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, vm.uiState.value.stage)
        val route = requireNotNull(vm.navigationState.value.route)
        assertEquals(listOf(FuelType.CNG, FuelType.DIESEL), route.fuelStops.map(route::fuelOf))
        assertEquals(FuelType.DIESEL, route.fuelPlan?.reserveTank?.fuelType)
        // 250 km after the diesel stop: 50 on gas, 200 on diesel.
        assertEquals(80.0, route.legs.last().reserveFuelRangeAtArrivalKm!!, 1e-6)

        vm.navigateBack()
        assertEquals(PlannerStage.PREDICTIVE_ITINERARY, vm.uiState.value.stage)
        assertTrue(vm.uiState.value.plannedIntermediateStops.isEmpty())
        assertNull(vm.uiState.value.activeFuelTanks)
    }

    @Test
    fun theProposalCanBeModifiedOrCancelled() = runTest {
        val vm = planner()
        proposal(vm)
        vm.navigateBack()
        assertEquals(PlannerStage.CONFIGURE_PREDICTIVE, vm.uiState.value.stage)
        assertEquals("0", vm.uiState.value.estimatedRemainingGasolineRangeKmInput)

        repository.planCalls.clear()
        proposal(vm)
        vm.discardMixedFuelPlan()
        assertEquals(PlannerStage.PREVIEW, vm.uiState.value.stage)
        assertNull(vm.uiState.value.predictiveSuggestion)
        vm.openNavigationPreview()
        assertNull(vm.navigationState.value.route?.fuelPlan)
    }

    @Test
    fun aRoadLongerThanPlannedIsNotAccepted() = runTest {
        val vm = planner()
        proposal(vm)
        repository.extraKm = 60.0
        vm.acceptMixedFuelPlan()
        advanceUntilIdle()
        assertEquals(PlannerStage.PREDICTIVE_ITINERARY, vm.uiState.value.stage)
        assertNull(vm.navigationState.value.route)
        assertTrue(vm.uiState.value.message!!.contains("riserva"))
    }

    @Test
    fun removingANeededStopFromTheAcceptedPlanIsRefused() = runTest {
        val vm = planner()
        proposal(vm)
        vm.acceptMixedFuelPlan()
        advanceUntilIdle()
        val route = requireNotNull(vm.navigationState.value.route)
        for (stop in route.fuelStops) {
            vm.deleteCngStopFromSummary(stop)
            advanceUntilIdle()
            assertEquals(route, vm.navigationState.value.route)
            assertTrue(vm.uiState.value.message!!.contains("piano carburante"))
        }
        // Planning again replaces the stops of the old plan instead of keeping them as the driver's.
        vm.editCngPlan()
        assertTrue(vm.uiState.value.plannedIntermediateStops.isEmpty())
    }

    @Test
    fun gasAlreadyInReserveAsksForTheOtherTankWithoutAGasSearch() = runTest {
        val vm = planner()
        proposeGasThenDiesel()
        vm.updateEstimatedRemainingRange("0")
        vm.evaluatePredictiveRange()
        assertTrue(vm.uiState.value.gasolineFallbackPromptVisible)
        vm.updateEstimatedRemainingGasolineRange("200")
        vm.evaluatePredictiveRangeWithGasolineFallback()
        advanceUntilIdle()
        // No usable gas is sent as the reserve itself: the reserve is never lowered.
        assertEquals(30.0, repository.planCalls.single().gasKm, 0.0)
        assertEquals(30.0, repository.planCalls.single().gasReserveKm, 0.0)
    }

    @Test
    fun aResidualAboveTheFullTankOrMissingIsRejected() = runTest {
        val vm = planner()
        vm.updateEstimatedRemainingRange("150")
        for (value in listOf("", "281")) {
            vm.updateEstimatedRemainingGasolineRange(value)
            vm.evaluatePredictiveRangeWithGasolineFallback()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.message!!.contains("gasolio"))
        }
        assertTrue(repository.planCalls.isEmpty())
    }

    @Test
    fun anOlderBackendIsNotAskedForADieselReserve() = runTest {
        val vm = planner("0.8.0")
        vm.updateEstimatedRemainingRange("150")
        vm.evaluatePredictiveRange()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.gasolineFallbackPromptVisible)
        assertTrue(vm.uiState.value.message!!.contains("0.9.0"))
        assertTrue(repository.planCalls.isEmpty())
    }

    @Test
    fun profileStoresTheReserveFuelAndOneFuelVehiclesHaveNone() = runTest {
        val vm = RoutePlannerViewModel(repository, vehicleProfileRepository = profiles)
        assertEquals(FuelType.DIESEL, vm.uiState.value.reserveFuelType)
        vm.editVehicleProfile(profiles.load().selectedProfile)
        assertEquals(FuelType.DIESEL, vm.uiState.value.vehicleProfileReserveFuel)
        vm.updateVehicleProfileReserveFuel(FuelType.GASOLINE)
        assertTrue(vm.saveVehicleProfile())
        assertEquals(FuelType.GASOLINE, vm.uiState.value.reserveFuelType)
        assertNotNull(profiles.load().selectedProfile)
        vm.editVehicleProfile(profiles.load().selectedProfile)
        vm.updateVehicleProfileFuel(FuelType.GASOLINE)
        assertTrue(vm.saveVehicleProfile())
        assertNull(vm.uiState.value.reserveFuelType)
    }

    @Test
    fun supportStartsWithBackend090() {
        fun info(version: String) = BackendSystemInfo("compass-api", version, "ok").supportsMixedFuel
        assertTrue(info("0.9.0") && info("0.10.1") && info("1.0.0"))
        assertFalse(info("0.8.9") || info("dev"))
    }
}
