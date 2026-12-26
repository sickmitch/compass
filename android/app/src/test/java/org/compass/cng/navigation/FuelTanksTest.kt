package org.compass.cng.navigation

import kotlinx.coroutines.test.runTest
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.offline.OfflineRouter
import org.compass.cng.testing.StraightRoadRepository
import org.compass.cng.testing.StraightRoadRepository.Companion.at
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuelTanksTest {
    private val gas = FuelType.CNG
    private val diesel = FuelType.DIESEL

    /** Gas: 150 of 230 km, reserve 30. Diesel: 40 of 280 km, reserve 30. */
    private val plan = NavigationFuelPlan(230.0, 150.0, 30.0, 10.0,
        reserveTank = NavigationReserveTank(diesel, 40.0, 30.0, 280.0))

    private fun stop(id: String, km: Int, fuel: FuelType, byDriver: Boolean = false) = SelectedCngStop(
        id, "S$id", null, null, at(km), fuelType = fuel, chosenByDriver = byDriver,
    )

    /** Stations as fuel stops; a null station is an ordinary stop at [waypointKm]. */
    private fun route(tripKm: Int, vararg stops: SelectedCngStop?, waypointKm: Int = 0): NavigationRoute {
        val points = stops.map { it?.location ?: at(waypointKm) }
        val base = if (points.isEmpty()) StraightRoadRepository.leg(at(0), at(tripKm)).toNavigationRoute() else {
            StraightRoadRepository.through(listOf(at(0)) + points + at(tripKm))
                .toNavigationRoute(stops.map { NavigationOrderedStop(it?.name ?: "Tappa", it) })
        }
        return base.withPrimaryFuel(gas)
    }

    private fun NavigationRoute.drivingAt(km: Double, completed: Int = 0) = NavigationState(
        phase = NavigationPhase.NAVIGATING,
        route = this,
        navigationPosition = NavigationPosition(at(km), 0, 20.0, 180.0, 5.0, 1_000),
        routeProgressFraction = km * 1_000 / totalDistanceMeters,
        fuelStopProgress = fuelStops.map {
            NavigationFuelStopProgress(it, 1_000.0, if (it.sequence <= completed) {
                NavigationFuelStopLifecycle.COMPLETED
            } else {
                NavigationFuelStopLifecycle.PLANNED
            })
        },
        nextFuelStop = fuelStops.firstOrNull { it.sequence > completed }
            ?.let { NavigationFuelStopProgress(it, 1_000.0) },
        nextIntermediateStop = intermediateStops.firstOrNull()?.let { NavigationIntermediateStopProgress(it, 1_000.0) },
    )

    @Test
    fun gasIsBurntFirstAndEachStopFillsOnlyItsOwnTank() {
        val checked = requireNotNull(
            route(500, stop("1", 100, gas), stop("9", 300, diesel)).withFuelTanks(plan),
        )
        val (first, second, last) = checked.legs
        assertEquals(50.0, first.estimatedRemainingRangeAtArrivalKm!!, 1e-6)
        assertEquals(40.0, first.reserveFuelRangeAtArrivalKm!!, 1e-6)
        assertEquals(230.0, second.availableRangeAtDepartureKm!!, 0.0)
        assertEquals(30.0, second.estimatedRemainingRangeAtArrivalKm!!, 1e-6)
        assertEquals(0.0, second.reserveMarginAtArrivalKm!!, 1e-6)
        assertEquals(30.0, last.availableRangeAtDepartureKm!!, 1e-6)
        assertEquals(280.0, last.reserveFuelRangeAtDepartureKm!!, 0.0)
        assertEquals(80.0, last.reserveFuelRangeAtArrivalKm!!, 1e-6)
    }

    @Test
    fun neitherReserveIsEverUsed() {
        assertNotNull(route(130).withFuelTanks(plan))
        assertNull(route(131).withFuelTanks(plan))
        // A diesel tank already within its reserve adds nothing, but does not block the gas.
        val empty = plan.copy(reserveTank = plan.reserveTank!!.copy(initialRemainingRangeKm = 0.0))
        assertNotNull(route(120).withFuelTanks(empty))
        assertNull(route(121).withFuelTanks(empty))
    }

    @Test
    fun aStopForAnotherFuelOrAnUnknownFullTankAddsNoRange() {
        assertNull(route(150, stop("7", 100, FuelType.GASOLINE)).withFuelTanks(plan))
        val unknown = plan.copy(reserveTank = plan.reserveTank!!.copy(fullRangeKm = null))
        assertNull(route(150, stop("9", 100, diesel)).withFuelTanks(unknown))
        assertNotNull(route(150, stop("9", 100, diesel)).withFuelTanks(plan))
    }

    @Test
    fun tanksAtProgressFollowConsumptionAndCompletedStops() {
        val trip = requireNotNull(route(500, stop("1", 100, gas), stop("1", 100, diesel)).withFuelTanks(plan))
        fun tanks(state: NavigationState) = state.fuelTanksAtProgress(plan)
            .let { it.initialRemainingCngRangeKm to it.reserveTank!!.initialRemainingRangeKm }
        assertEquals(100.0, tanks(trip.drivingAt(50.0)).first, 1e-6)
        // Two stops at one station: each counts only when it is completed, even just before the pump.
        assertEquals(230.0 to 40.0, tanks(trip.drivingAt(99.99, completed = 1)))
        assertEquals(230.0 to 280.0, tanks(trip.drivingAt(99.99, completed = 2)))
        val late = tanks(trip.drivingAt(350.0, completed = 2))
        assertEquals(30.0, late.first, 1e-6)
        assertEquals(230.0, late.second, 1e-6)
    }

    @Test
    fun rerouteKeepsStopsFuelsAndBothTanks() = runTest {
        val repository = StraightRoadRepository()
        val trip = requireNotNull(route(500, stop("1", 100, gas), stop("9", 300, diesel)).withFuelTanks(plan))
        val result = CompassNavigationRouteRecalculator(repository)
            .recalculate(trip.drivingAt(40.0), RouteUpdateReason.CONNECTIVITY_RECOVERY)
        assertEquals(listOf(gas, diesel), result.fuelStops.map(result::fuelOf))
        assertEquals(110.0, result.fuelPlan!!.initialRemainingCngRangeKm, 1e-6)
        assertEquals(diesel, result.fuelPlan.reserveTank!!.fuelType)
        assertEquals(80.0, result.legs.last().reserveFuelRangeAtArrivalKm!!, 1e-6)
        assertTrue(repository.planCalls.isEmpty())

        // After the last stop only the direct leg is left, and the tanks are still known.
        val direct = CompassNavigationRouteRecalculator(repository)
            .recalculate(trip.drivingAt(310.0, completed = 2), RouteUpdateReason.CONNECTIVITY_RECOVERY)
        assertTrue(direct.fuelStops.isEmpty())
        assertEquals(270.0, direct.fuelPlan!!.reserveTank!!.initialRemainingRangeKm, 1e-6)
    }

    @Test
    fun aRerouteThatWouldUseAReservePlansAgainAndKeepsTheDriversStops() = runTest {
        val trip = requireNotNull(route(420, stop("1", 100, gas), null, stop("8", 300, diesel, byDriver = true),
            waypointKm = 200).withFuelTanks(plan))
        val repository = StraightRoadRepository().apply {
            extraKm = 20.0
            plan = { call ->
                extraKm = 0.0
                StraightRoadRepository.suggestion(PredictiveSuggestionState.MIXED_FUEL, 230.0, call.gasKm, 30.0,
                    StraightRoadRepository.mixedPlan(call.reserveFuel, stop("2", 90, gas) to 0))
            }
        }
        val result = CompassNavigationRouteRecalculator(repository)
            .recalculate(trip.drivingAt(0.0), RouteUpdateReason.CONNECTIVITY_RECOVERY)
        val call = repository.planCalls.single()
        assertEquals(listOf(at(200), at(300)), call.stops)
        assertEquals(setOf(1), call.reserveFuel.refuelStopIndexes)
        assertEquals(40.0, call.reserveFuel.estimatedRemainingRangeKm, 1e-6)
        assertEquals(listOf("2", "8"), result.fuelStops.map { it.mimitStationId })
        assertEquals(listOf(1, 3), result.fuelStops.map { it.sequence })
        assertEquals(listOf(false, true), result.fuelStops.map { it.chosenByDriver })
        assertEquals(at(200), result.intermediateStops.single().location)
        assertNotNull(result.fuelPlan?.reserveTank)
    }

    @Test
    fun withoutASafePlanTheRerouteFails() = runTest {
        val trip = requireNotNull(route(130).withFuelTanks(plan))
        val repository = StraightRoadRepository().apply {
            extraKm = 5.0
            plan = { StraightRoadRepository.suggestion(PredictiveSuggestionState.NO_COMPLETE_ITINERARY, 230.0, it.gasKm, 30.0) }
        }
        val error = runCatching {
            CompassNavigationRouteRecalculator(repository).recalculate(trip.drivingAt(0.0), RouteUpdateReason.CONNECTIVITY_RECOVERY)
        }.exceptionOrNull()
        assertEquals(RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE, (error as RoutePreviewException).failure)
    }

    @Test
    fun anUnavailableStationIsExcludedAndReplacedOnBothFuels() = runTest {
        val trip = requireNotNull(route(500, stop("1", 100, gas), stop("9", 300, diesel)).withFuelTanks(plan))
        val repository = StraightRoadRepository().apply {
            plan = { call ->
                StraightRoadRepository.suggestion(PredictiveSuggestionState.MIXED_FUEL, 230.0, call.gasKm, 30.0,
                    StraightRoadRepository.mixedPlan(call.reserveFuel, stop("2", 110, gas) to 0, stop("9", 300, diesel) to 0))
            }
        }
        val result = CompassNavigationRouteRecalculator(repository).replaceUnavailableFuelStop(trip.drivingAt(10.0))
        assertEquals(setOf("1"), repository.planCalls.single().excluded)
        val replaced = (result as FuelStopReplacementResult.Replaced).route
        assertEquals(listOf("2", "9"), replaced.fuelStops.map { it.mimitStationId })
        assertEquals(setOf("1"), replaced.fuelPlan!!.excludedMimitStationIds)

        repository.plan = {
            StraightRoadRepository.suggestion(PredictiveSuggestionState.SEARCH_INCOMPLETE, 230.0, it.gasKm, 30.0)
        }
        assertEquals(FuelStopReplacementResult.NoSafeAlternative,
            CompassNavigationRouteRecalculator(repository).replaceUnavailableFuelStop(trip.drivingAt(10.0)))
    }

    @Test
    fun removingAStopIsRefusedWhenTheRestNeedsIt() = runTest {
        val trip = requireNotNull(route(500, stop("1", 100, gas), stop("9", 300, diesel)).withFuelTanks(plan))
        val recalculator = CompassNavigationRouteRecalculator(StraightRoadRepository())
        val error = runCatching { recalculator.removeNextStop(trip.drivingAt(10.0)) }.exceptionOrNull()
        assertEquals(RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE, (error as RoutePreviewException).failure)
        val spare = requireNotNull(route(110, stop("9", 50, diesel)).withFuelTanks(plan))
        assertNotNull(recalculator.removeNextStop(spare.drivingAt(10.0)).fuelPlan?.reserveTank)
    }

    @Test
    fun offlineRerouteChecksBothTanks() = runTest {
        val local = object : OfflineRouter {
            override val available = true
            override suspend fun route(points: List<Coordinate>, allowHighways: Boolean, direction: RouteOriginDirection?): List<RoutePreview> =
                StraightRoadRepository.through(points).legs
        }
        val recalculator = CompassNavigationRouteRecalculator(StraightRoadRepository(), offlineRouter = local)
        val trip = requireNotNull(route(500, stop("1", 100, gas), stop("1", 100, diesel)).withFuelTanks(plan))
        val offline = trip.drivingAt(40.0).copy(connectivity = NavigationConnectivity.OFFLINE)
        val result = recalculator.recalculate(offline, RouteUpdateReason.CONNECTIVITY_RECOVERY)
        assertEquals(listOf(gas, diesel), result.fuelStops.map(result::fuelOf))
        assertEquals(280.0, result.legs.last().reserveFuelRangeAtDepartureKm!!, 0.0)

        // The same position with nearly empty tanks must not produce a route.
        val low = trip.copy(legs = trip.legs.map { it.copy(availableRangeAtDepartureKm = 30.0, reserveFuelRangeAtDepartureKm = 30.0) })
        val error = runCatching {
            recalculator.recalculate(offline.copy(route = low), RouteUpdateReason.CONNECTIVITY_RECOVERY)
        }.exceptionOrNull()
        assertTrue(error is RoutePreviewException)
        assertFalse(result.fuelStops.any { it.chosenByDriver })
    }
}
