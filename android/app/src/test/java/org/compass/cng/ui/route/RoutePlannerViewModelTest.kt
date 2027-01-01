package org.compass.cng.ui.route

import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.compass.cng.data.preferences.migratedManualFuel
import kotlinx.coroutines.flow.MutableStateFlow
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.fuel.FuelPair
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.favorite.InMemoryFavoritePlaceRepository
import org.compass.cng.domain.geometry.Polyline6Encoder
import org.compass.cng.domain.model.AlongRouteLeg
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.AlongRouteSearchRequest
import org.compass.cng.domain.model.AlongRouteSearchResults
import org.compass.cng.domain.model.GasolineFallback
import org.compass.cng.domain.model.CngItineraryRouteLeg
import org.compass.cng.domain.model.CngRouteLeg
import org.compass.cng.domain.model.CngRouteLegKind
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.DestinationKind
import org.compass.cng.domain.model.DestinationSuggestRequest
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.domain.model.DestinationSuggestions
import org.compass.cng.domain.model.NavigationTarget
import org.compass.cng.domain.model.NormalizedAddress
import org.compass.cng.domain.model.ResolvedDestination
import org.compass.cng.domain.model.ResolvedDestinationSelection
import org.compass.cng.domain.model.Maneuver
import org.compass.cng.domain.model.OpeningAtEta
import org.compass.cng.domain.model.OpeningState
import org.compass.cng.domain.model.OpeningValidation
import org.compass.cng.domain.model.PlaceKind
import org.compass.cng.domain.model.PlaceSearchResult
import org.compass.cng.domain.model.PlaceSearchResults
import org.compass.cng.domain.model.PriceFreshness
import org.compass.cng.domain.model.PredictiveCngStation
import org.compass.cng.domain.model.PredictiveCngItinerary
import org.compass.cng.domain.model.PredictiveDestinationLeg
import org.compass.cng.domain.model.PredictiveItineraryStop
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveRangeBasis
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RankedCngStation
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.RankingBreakdown
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.RouteWithIntermediateStop
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.routingObjective
import org.compass.cng.domain.model.asMultiple
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.server.InMemoryServerConnectionRepository
import org.compass.cng.domain.server.ServerConnection
import org.compass.cng.domain.preferences.AppPreferences
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.domain.preferences.InMemoryAppPreferencesRepository
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.domain.system.BackendSystemInfoRepository
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.navigation.NavigationLocation
import org.compass.cng.navigation.NavigationOrderedStop
import org.compass.cng.navigation.NavigationSession
import org.compass.cng.navigation.toNavigationRoute
import org.compass.cng.domain.vehicle.InMemoryVehicleProfileRepository
import org.compass.cng.domain.vehicle.VehicleProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoutePlannerViewModelTest {
    @Test
    fun offlineSearchEntryPointsAreBlockedWhileLocalSelectionRemainsAvailable() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability().apply { networkChanged(false) }
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val vm = RoutePlannerViewModel(repository, backendAvailability = availability)
        runCurrent()
        vm.openRouteConfiguration()
        for (endpoint in RouteEndpoint.entries) {
            vm.openPlaceSearch(endpoint)
            assertEquals(PlannerStage.CONFIGURE_ROUTE, vm.uiState.value.stage)
        }
        vm.updatePlaceSearchQuery("Verona")
        vm.acceptVoiceQuery("Portami a Verona")
        vm.searchDestinations()
        vm.loadMoreAlongRouteResults()
        vm.selectDestinationSuggestion(destinationSuggestion())
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(vm.placeSearchAvailable.value)
        assertEquals(0, repository.destinationSuggestCalls)
        assertEquals(0, repository.alongRouteSearchCalls)
        assertEquals(0, repository.destinationResolveCalls)
        assertEquals(PLACE_SEARCH_OFFLINE_MESSAGE, vm.uiState.value.message)
        vm.openFavoritePlaces(RouteEndpoint.DESTINATION)
        assertEquals(PlannerStage.FAVORITE_PLACES, vm.uiState.value.stage)
        vm.openMapPointPicker(RouteEndpoint.DESTINATION)
        assertEquals(PlannerStage.MAP_POINT_PICKER, vm.uiState.value.stage)
    }

    @Test
    fun offlineStreetIndexSearchesAndSelectsLocallyWithoutServer() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability().apply { networkChanged(false) }
        val status = kotlinx.coroutines.flow.MutableStateFlow(org.compass.cng.offline.OfflineRoutingStatus(
            packages = listOf(org.compass.cng.offline.OfflineRoutingPackage("regional", "Nord-Est", "fixture", 1024)),
            streetSearch = true,
        ))
        val queries = mutableListOf<String>()
        val match = org.compass.cng.offline.OfflinePlaceMatch(
            "w1", org.compass.cng.domain.model.DestinationKind.ADDRESS, "Via Roma", "Treviso (TV)",
            Coordinate(45.66, 12.24), null,
        )
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val vm = RoutePlannerViewModel(
            repository, backendAvailability = availability, offlineRoutingStatus = status,
            offlinePlaceSearch = { query, _ -> queries += query; listOf(match) },
        )
        runCurrent()
        assertTrue(vm.placeSearchAvailable.value)
        assertTrue(vm.offlinePlaceSearchActive.value)
        vm.openRouteConfiguration()
        vm.openDestinationSearch()
        assertEquals(PlannerStage.DESTINATION_SEARCH, vm.uiState.value.stage)
        vm.updatePlaceSearchQuery("Via Roma Treviso")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("Via Roma Treviso"), queries)
        assertEquals(0, repository.destinationSuggestCalls)
        val suggestion = vm.uiState.value.destinationSuggestions.single()
        assertEquals(OFFLINE_PLACE_PROVIDER, suggestion.provider)
        vm.selectDestinationSuggestion(suggestion)
        runCurrent()
        assertEquals(0, repository.destinationResolveCalls)
        assertEquals(PlannerStage.CONFIGURE_ROUTE, vm.uiState.value.stage)
        assertEquals("Via Roma, Treviso (TV)", vm.uiState.value.destinationDisplayName)
        assertEquals(listOf(OFFLINE_PLACE_ATTRIBUTION), vm.uiState.value.destinationAttributions)
    }

    @Test
    fun backendLossContinuesTheQueryOnTheOfflineStreetIndex() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability().apply {
            networkChanged(true)
            serverResponded(true)
        }
        val status = kotlinx.coroutines.flow.MutableStateFlow(org.compass.cng.offline.OfflineRoutingStatus(
            packages = listOf(org.compass.cng.offline.OfflineRoutingPackage("regional", "Nord-Est", "fixture", 1024)),
            streetSearch = true,
        ))
        val queries = mutableListOf<String>()
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val vm = RoutePlannerViewModel(
            repository, backendAvailability = availability, offlineRoutingStatus = status,
            offlinePlaceSearch = { query, _ -> queries += query; emptyList() },
        )
        runCurrent()
        assertFalse(vm.offlinePlaceSearchActive.value)
        vm.openRouteConfiguration()
        vm.openDestinationSearch()
        vm.updatePlaceSearchQuery("Verona")
        advanceTimeBy(400)
        availability.networkChanged(false)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(vm.offlinePlaceSearchActive.value)
        assertEquals(0, repository.destinationSuggestCalls)
        assertEquals(listOf("Verona"), queries)
        assertEquals(OFFLINE_PLACE_SEARCH_EMPTY_MESSAGE, vm.uiState.value.message)
    }

    @Test
    fun disconnectCancelsSearchDebounceAndRecoveryAllowsExplicitSearchAgain() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability()
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val vm = RoutePlannerViewModel(repository, backendAvailability = availability)
        runCurrent()
        vm.openDestinationSearch()
        vm.updatePlaceSearchQuery("Verona")
        advanceTimeBy(400)
        availability.networkChanged(false)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, repository.destinationSuggestCalls)
        assertNull(vm.uiState.value.operation)
        assertEquals("Verona", vm.uiState.value.placeSearchQuery)
        availability.networkChanged(true)
        assertFalse(vm.placeSearchAvailable.value) // Network alone does not prove server readiness.
        availability.serverResponded(true)
        runCurrent()
        assertTrue(vm.placeSearchAvailable.value)
        assertNull(vm.uiState.value.message)
        assertEquals(0, repository.destinationSuggestCalls)
        val state = vm.uiState.value
        val suggestion = destinationSuggestion()
        repository.destinationSuggestionsResult = Result.success(DestinationSuggestions(
            requireNotNull(state.destinationSearchSessionId), state.destinationSearchRevision + 1, listOf(suggestion)))
        vm.searchDestinations()
        runCurrent()
        assertEquals(1, repository.destinationSuggestCalls)
        assertEquals(listOf(suggestion), vm.uiState.value.destinationSuggestions)
    }

    @Test
    fun backendLossCancelsInFlightSearchAndResolutionAndClearsOldResults() = runTest {
        for (resolving in listOf(false, true)) {
            val availability = org.compass.cng.offline.BackendAvailability()
            val base = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
            var cancelled = false
            val suggestion = destinationSuggestion()
            val repository = object : RoutingRepository by base {
                override suspend fun suggestDestinations(request: DestinationSuggestRequest): DestinationSuggestions {
                    if (resolving) return DestinationSuggestions(request.sessionId, request.revision, listOf(suggestion))
                    try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
                }
                override suspend fun resolveDestination(sessionId: String, revision: Int,
                    suggestion: DestinationSuggestion): ResolvedDestination {
                    try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
                }
            }
            val vm = RoutePlannerViewModel(repository, backendAvailability = availability)
            runCurrent()
            vm.openDestinationSearch()
            vm.updatePlaceSearchQuery("Milano")
            vm.searchDestinations()
            runCurrent()
            if (resolving) {
                vm.selectDestinationSuggestion(suggestion)
                runCurrent()
            }
            assertEquals(if (resolving) PlannerOperation.PLACE_RESOLUTION else PlannerOperation.PLACE_SEARCH,
                vm.uiState.value.operation)
            availability.serverResponded(false)
            runCurrent()
            assertTrue(cancelled)
            assertNull(vm.uiState.value.operation)
            assertNull(vm.uiState.value.pendingDestinationSuggestion)
            assertTrue(vm.uiState.value.destinationSuggestions.isEmpty())
            assertEquals(PLACE_SEARCH_OFFLINE_MESSAGE, vm.uiState.value.message)
            assertEquals(sampleRoute(), vm.uiState.value.baseRoute)
        }
    }

    @Test
    fun unavailableBackendBlocksCngActionsButKeepsFavoriteStopsAndRoutePlanning() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability().apply { networkChanged(false) }
        val direct = sampleRoute(distanceMeters = 100_000.0).copy(provider = org.compass.cng.offline.OFFLINE_PROVIDER)
        val stop = Coordinate(45.45, 10.99)
        val via = RouteWithIntermediateStop(stop, 110_000.0, 4_000.0,
            listOf(sampleRoute(origin = direct.origin, destination = stop),
                sampleRoute(origin = stop, destination = direct.destination)),
            org.compass.cng.offline.OFFLINE_PROVIDER, direct.navigation)
        val repository = FakeRoutingRepository(baseResult = Result.success(direct),
            intermediateRouteResult = Result.success(via))
        val viewModel = RoutePlannerViewModel(repository,
            backendAvailability = availability,
            favoritePlaceRepository = InMemoryFavoritePlaceRepository(listOf(FavoritePlace("stop", "Amici", stop))))
        runCurrent()
        assertFalse(viewModel.cngAvailable.value)
        viewModel.openAddStop()
        viewModel.openPredictiveRange()
        viewModel.searchCngStations()
        viewModel.evaluatePredictiveRange()
        viewModel.acceptPredictiveItinerary()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertTrue(viewModel.uiState.value.message!!.contains("Server non raggiungibile"))
        viewModel.addIntermediateStop()
        viewModel.addCngIntermediateStop()
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, viewModel.uiState.value.stage)
        viewModel.openFavoritePlaces(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.selectFavoritePlace("stop")
        runCurrent()
        assertEquals(PlannerStage.INTERMEDIATE_STOP_PREVIEW, viewModel.uiState.value.stage)
        viewModel.chooseIntermediateStop()
        assertEquals(listOf(stop), viewModel.uiState.value.plannedIntermediateStops.map { it.location })
        viewModel.calculateIntermediateStopsRoute()
        runCurrent()
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
        assertEquals(org.compass.cng.offline.OFFLINE_PROVIDER, viewModel.navigationState.value.route!!.provider)
        availability.networkChanged(true)
        availability.serverResponded(true)
        assertTrue(viewModel.cngAvailable.value)
        viewModel.openPredictiveRange()
        assertEquals(PlannerStage.CONFIGURE_PREDICTIVE, viewModel.uiState.value.stage)
    }

    @Test
    fun backendLossCancelsPendingCngCalculationWithoutClearingTheRoute() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability()
        val base = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        var cancelled = false
        val repository = object : RoutingRepository by base {
            override suspend fun rankedCngStationsAlongItinerary(
                origin: Coordinate, destination: Coordinate, intermediateStops: List<Coordinate>,
                effectiveCngRangeKm: Double?, maximumDetourMinutes: Double, departureAt: OffsetDateTime,
                allowHighways: Boolean,
            ): RankedCngStations {
                try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
            }
        }
        val vm = RoutePlannerViewModel(repository, backendAvailability = availability)
        vm.openAddStop()
        vm.updateEffectiveRange("200")
        vm.updateMaximumDetour("10")
        vm.searchCngStations()
        runCurrent()
        assertEquals(PlannerOperation.CNG_CANDIDATES, vm.uiState.value.operation)
        availability.serverResponded(false)
        runCurrent()
        assertTrue(cancelled)
        assertNull(vm.uiState.value.operation)
        assertFalse(vm.cngAvailable.value)
        assertEquals(sampleRoute(), vm.uiState.value.baseRoute)
        assertTrue(vm.uiState.value.message!!.contains("Server non raggiungibile"))
    }

    @Test
    fun lossOfBackendDoesNotCancelManualLpgSearchWhenOfflineRoutingCanTakeOver() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability()
        val lpg = org.compass.cng.domain.fuel.FuelType.LPG
        val status = kotlinx.coroutines.flow.MutableStateFlow(org.compass.cng.offline.OfflineRoutingStatus(
            packages = listOf(org.compass.cng.offline.OfflineRoutingPackage("regional", "Nord-Est", "fixture", 1024,
                fuels = setOf(lpg))),
        ))
        val base = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val repository = object : RoutingRepository by base {
            override suspend fun rankedCngStationsAlongItinerary(
                origin: Coordinate, destination: Coordinate, intermediateStops: List<Coordinate>,
                effectiveCngRangeKm: Double?, maximumDetourMinutes: Double, departureAt: OffsetDateTime,
                allowHighways: Boolean,
            ): RankedCngStations {
                assertEquals(lpg, org.compass.cng.domain.fuel.routingFuel())
                availability.serverResponded(false)
                kotlinx.coroutines.delay(100)
                return sampleRankedStations()
            }
        }
        val vm = RoutePlannerViewModel(repository, backendAvailability = availability, offlineRoutingStatus = status)
        runCurrent()
        vm.updateManualFuels(lpg.asPair())
        vm.openAddStop()
        vm.updateEffectiveRange("350")
        vm.searchCngStations()
        advanceUntilIdle()
        assertFalse(vm.cngAvailable.value)
        assertEquals(PlannerStage.CNG_CANDIDATES, vm.uiState.value.stage)
        assertEquals(sampleRankedStations(), vm.uiState.value.rankedStations)
    }

    @Test
    fun spokenMetanoOpensExistingCngWorkflowWithoutPlacesSearch() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        runCurrent()
        viewModel.openDestinationSearch()
        viewModel.acceptVoiceQuery("Cerca distributori di metano")
        assertEquals(PlannerStage.CONFIGURE_CNG, viewModel.uiState.value.stage)
        assertEquals(0, repository.destinationSuggestCalls)
        assertEquals(0, repository.destinationResolveCalls)
    }

    private fun systemInfo(version: String) = object : BackendSystemInfoRepository {
        override suspend fun load() = BackendSystemInfo("compass-api", version, "ok")
    }

    private fun routedThrough(stops: List<Coordinate>): RouteWithIntermediateStops {
        val points = listOf(RoutePlannerViewModel.INITIAL_ROUTE_ORIGIN) + stops +
            RoutePlannerViewModel.INITIAL_ROUTE_DESTINATION
        val legs = points.zipWithNext { from, to -> sampleRoute(from, to, 60_000.0, 1_800.0) }
        return RouteWithIntermediateStops(
            stops, legs.sumOf { it.distanceMeters }, legs.sumOf { it.durationSeconds }, legs,
            "valhalla", org.compass.cng.domain.model.NavigationTiming.legacy(legs.sumOf { it.durationSeconds }),
        )
    }

    private fun multiFuelRepository(
        predictiveResult: Result<PredictiveCngSuggestion> =
            Result.success(samplePredictiveSuggestion(PredictiveSuggestionState.SUGGESTED)),
    ) = FakeRoutingRepository(
        baseResult = Result.success(sampleRoute()),
        rankedResult = Result.success(sampleRankedStations()),
        selectedRouteResult = Result.success(sampleSelectedRoute()),
        predictiveResult = predictiveResult,
        multipleIntermediateRouteFactory = ::routedThrough,
    )

    private fun RoutePlannerViewModel.addFuelStop(fuel: FuelType) {
        addIntermediateStop()
        addCngIntermediateStop(fuel)
        searchCngStations()
        selectStation(requireNotNull(uiState.value.rankedStations).candidates.single())
    }

    @Test
    fun gasVehicleAddsGasolineAndGasAtOneStationWithoutSharingTheRange() = runTest {
        val repository = multiFuelRepository()
        val vm = RoutePlannerViewModel(repository, backendSystemInfoRepository = systemInfo("0.8.0"))
        runCurrent()
        vm.addFuelStop(FuelType.GASOLINE)
        vm.addFuelStop(FuelType.CNG)

        assertEquals(listOf(FuelType.GASOLINE to null, FuelType.CNG to 300.0), repository.rankedFuels)
        assertEquals(listOf(FuelType.GASOLINE, FuelType.CNG),
            vm.uiState.value.plannedIntermediateStops.map { it.cngStop?.fuelType })
        vm.calculateIntermediateStopsRoute()
        val route = requireNotNull(vm.navigationState.value.route)
        assertEquals(FuelType.CNG, route.fuelType)
        assertEquals(listOf(FuelType.GASOLINE, FuelType.CNG), route.fuelStops.map(route::fuelOf))
        assertEquals(listOf(1, 2), route.fuelStops.map { it.sequence })

        // Same station: the sequence tells the two stops apart.
        vm.deleteCngStopFromSummary(route.fuelStops.last())
        val remaining = requireNotNull(vm.navigationState.value.route)
        assertEquals(listOf(FuelType.GASOLINE), remaining.fuelStops.map(remaining::fuelOf))
    }

    @Test
    fun olderOrUnreachableBackendExplainsWhyGasolineAndDieselAreUnavailable() = runTest {
        val old = RoutePlannerViewModel(multiFuelRepository(), backendSystemInfoRepository = systemInfo("0.7.1"))
        runCurrent()
        old.addIntermediateStop()
        old.addCngIntermediateStop(FuelType.GASOLINE)
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, old.uiState.value.stage)
        assertTrue(old.uiState.value.message!!.contains("0.8.0"))
        assertNotNull(old.uiState.value.liquidFuelSelectionNotice)
        old.addCngIntermediateStop(FuelType.CNG)
        assertEquals(PlannerStage.CONFIGURE_CNG, old.uiState.value.stage)

        val availability = org.compass.cng.offline.BackendAvailability().apply { networkChanged(false) }
        val offline = RoutePlannerViewModel(multiFuelRepository(), backendAvailability = availability,
            offlineRoutingStatus = MutableStateFlow(org.compass.cng.offline.OfflineRoutingStatus(
                packages = listOf(org.compass.cng.offline.OfflineRoutingPackage("r", "Nord-Est", "fixture", 1,
                    fuels = setOf(FuelType.CNG))))))
        runCurrent()
        offline.addIntermediateStop()
        offline.addCngIntermediateStop(FuelType.GASOLINE)
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, offline.uiState.value.stage)
        assertTrue(offline.uiState.value.message!!.contains("collegamento"))
        // Choosing the vehicle fuel is a preference and does not need the server.
        assertNull(offline.uiState.value.liquidFuelSelectionNotice)
    }

    @Test
    fun offlineAreasWithGasolineAndDieselAllowTheirStopsButNotTheAutomaticPlan() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability().apply { networkChanged(false) }
        val vm = RoutePlannerViewModel(multiFuelRepository(), backendAvailability = availability,
            // An older server does not matter while it is out of reach.
            backendSystemInfoRepository = systemInfo("0.7.1"),
            offlineRoutingStatus = MutableStateFlow(org.compass.cng.offline.OfflineRoutingStatus(
                packages = listOf(org.compass.cng.offline.OfflineRoutingPackage("r", "Nord-Est", "fixture", 1,
                    fuels = setOf(FuelType.CNG), liquidFuels = org.compass.cng.offline.InstalledLiquidFuels(
                        "a".repeat(64), 1, "2026-12-26T08:00:00Z"))))))
        runCurrent()
        vm.updateManualFuels(FuelPair(FuelType.DIESEL, FuelType.CNG))
        vm.addIntermediateStop()
        vm.addCngIntermediateStop(FuelType.DIESEL)
        assertEquals(PlannerStage.CONFIGURE_CNG, vm.uiState.value.stage)
        vm.searchCngStations()
        advanceUntilIdle()
        assertEquals(PlannerStage.CNG_CANDIDATES, vm.uiState.value.stage)

        vm.updateManualFuels(FuelType.DIESEL.asPair())
        vm.openPredictiveRange()
        vm.updateEstimatedRemainingRange("150")
        vm.evaluatePredictiveRange()
        advanceUntilIdle()
        assertNull(vm.uiState.value.predictiveSuggestion)
        assertTrue(vm.uiState.value.message!!.contains("collegamento"))
    }

    @Test
    fun dieselVehicleHasOneRangeOnlyItsOwnStopAndNoGasolineFallback() = runTest {
        val profiles = InMemoryVehicleProfileRepository()
        val repository = multiFuelRepository(
            Result.success(samplePredictiveSuggestion(PredictiveSuggestionState.NO_COMPLETE_ITINERARY)))
        val vm = RoutePlannerViewModel(repository, vehicleProfileRepository = profiles,
            backendSystemInfoRepository = systemInfo("0.8.0"))
        runCurrent()
        vm.updateVehicleProfileName("Diesel")
        vm.updateVehicleProfileFuel(FuelType.DIESEL)
        vm.updateVehicleProfileCngRange("800")
        vm.updateVehicleProfileCngReserve("80")
        assertTrue(vm.saveVehicleProfile(select = true))
        val saved = profiles.load().profiles.single()
        assertEquals(0.0, saved.effectiveGasolineRangeKm, 0.0)
        assertEquals(FuelType.DIESEL, vm.uiState.value.effectiveFuelType)

        vm.addIntermediateStop()
        vm.addCngIntermediateStop(FuelType.GASOLINE)
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, vm.uiState.value.stage)
        vm.addCngIntermediateStop(FuelType.DIESEL)
        vm.updateEffectiveRange("")
        vm.searchCngStations()
        assertEquals(listOf(FuelType.DIESEL to null), repository.rankedFuels)

        vm.navigateBack()
        vm.openTripOptions()
        vm.openPredictiveRange()
        vm.updateEffectiveRange("800")
        vm.updateEstimatedRemainingRange("120")
        vm.evaluatePredictiveRange()
        assertEquals(PlannerStage.PREDICTIVE_STATUS, vm.uiState.value.stage)
        assertFalse(vm.uiState.value.gasolineFallbackPromptVisible)
        assertNull(repository.lastRemainingGasolineRangeKm)
    }

    @Test
    fun automaticGasPlanKeepsTheGasolineStopAsAWaypointThatDoesNotRefillGas() = runTest {
        val repository = multiFuelRepository()
        val vm = RoutePlannerViewModel(repository, backendSystemInfoRepository = systemInfo("0.8.0"))
        runCurrent()
        vm.addFuelStop(FuelType.GASOLINE)
        vm.addFuelStop(FuelType.CNG)
        val gasoline = vm.uiState.value.plannedIntermediateStops.first()
        vm.openTripOptions()
        vm.openPredictiveRange()
        vm.updateEstimatedRemainingRange("120")
        vm.evaluatePredictiveRange()
        assertEquals(listOf(gasoline.location), repository.lastPlanningIntermediateStops)
        vm.acceptPredictiveItinerary()
        assertEquals(listOf(FuelType.CNG, FuelType.GASOLINE),
            vm.uiState.value.plannedIntermediateStops.map { it.cngStop?.fuelType })

        val legs = routedThrough(listOf(gasoline.location))
        val stops = listOf(gasoline)
        assertFalse(legs.preservesCngReserve(stops, 100.0, 300.0, 30.0, FuelType.CNG))
        assertTrue(legs.preservesCngReserve(stops, 100.0, 300.0, 30.0, FuelType.GASOLINE))
    }

    @Test
    fun changingTheGasFuelKeepsGasolineStopsAndDropsTheOldPrimary() = runTest {
        val vm = RoutePlannerViewModel(multiFuelRepository(), backendSystemInfoRepository = systemInfo("0.8.0"))
        runCurrent()
        vm.addFuelStop(FuelType.GASOLINE)
        vm.addFuelStop(FuelType.CNG)
        vm.updateManualFuels(FuelType.LPG.asPair())
        assertEquals(listOf(FuelType.GASOLINE),
            vm.uiState.value.plannedIntermediateStops.map { it.cngStop?.fuelType })
        assertNull(vm.uiState.value.intermediateStopsRoute)
        vm.updateManualFuels(FuelType.DIESEL.asPair())
        assertTrue(vm.uiState.value.plannedIntermediateStops.isEmpty())
    }

    @Test
    fun aGasVehicleUsesOnlyTheLiquidFuelOfItsPair() = runTest {
        val preferences = org.compass.cng.domain.preferences.InMemoryAppPreferencesRepository()
        fun viewModel() = RoutePlannerViewModel(multiFuelRepository(), appPreferencesRepository = preferences,
            backendSystemInfoRepository = systemInfo("0.8.0"))
        val vm = viewModel()
        runCurrent()
        assertEquals(FuelPair(FuelType.GASOLINE, FuelType.CNG), vm.uiState.value.effectiveFuels)
        vm.updateEffectiveRange("250")
        vm.addFuelStop(FuelType.GASOLINE)
        vm.addFuelStop(FuelType.CNG)

        vm.updateManualFuels(FuelPair(FuelType.DIESEL, FuelType.CNG))
        assertEquals(FuelType.DIESEL, vm.uiState.value.reserveFuelType)
        // The gas did not change: its stop and its range stay, the gasoline stop goes.
        assertEquals(listOf(FuelType.CNG), vm.uiState.value.plannedIntermediateStops.map { it.cngStop?.fuelType })
        assertEquals("250", vm.uiState.value.effectiveRangeKmInput)
        assertEquals(vm.uiState.value.effectiveFuels, viewModel().uiState.value.effectiveFuels)

        vm.openDestinationSearch()
        vm.acceptVoiceQuery("distributore di benzina")
        assertTrue(vm.uiState.value.message!!.contains("CNG e gasolio"))
        vm.updateManualFuels(FuelPair(FuelType.DIESEL))
        assertEquals(FuelType.DIESEL, vm.uiState.value.effectiveFuelType)
        assertNull(vm.uiState.value.reserveFuelType)
    }

    @Test
    fun aNewLiquidFuelDoesNotTouchATripUnderway() = runTest {
        val session = NavigationSession()
        val route = sampleSelectedRoute().toNavigationRoute()
        session.preview(route)
        session.start()
        val vm = RoutePlannerViewModel(multiFuelRepository(), navigationSession = session)
        vm.updateManualFuels(FuelPair(FuelType.DIESEL, FuelType.CNG))
        assertNull(vm.uiState.value.pendingActiveFuelChange)
        assertEquals(FuelType.DIESEL, vm.uiState.value.reserveFuelType)
        assertEquals(route, session.state.value.route)
    }

    @Test
    fun vehicleFormKeepsTheLiquidRangeWhenTheGasTankIsAddedOrRemoved() = runTest {
        val vm = RoutePlannerViewModel(multiFuelRepository())
        vm.editVehicleProfile(null)
        vm.updateVehicleProfileReserveFuel(FuelType.DIESEL)
        vm.updateVehicleProfileGasolineRange("700")
        vm.updateVehicleProfileGasolineReserve("60")
        vm.updateVehicleProfileFuel(FuelType.DIESEL)
        assertEquals("700" to "60", vm.uiState.value.run { vehicleProfileCngRangeInput to vehicleProfileCngReserveInput })
        vm.updateVehicleProfileReserveFuel(FuelType.GASOLINE)
        assertEquals(FuelType.GASOLINE, vm.uiState.value.vehicleProfileFuel)
        vm.updateVehicleProfileFuel(FuelType.LPG)
        vm.uiState.value.run {
            assertEquals(FuelType.GASOLINE, vehicleProfileReserveFuel)
            assertEquals("700" to "60", vehicleProfileGasolineRangeInput to vehicleProfileGasolineReserveInput)
            assertEquals("", vehicleProfileCngRangeInput)
        }
    }

    @Test
    fun storedReserveFuelDefaultsToGasoline() {
        assertEquals(FuelType.DIESEL, org.compass.cng.data.preferences.manualReserveFuel("diesel"))
        for (value in listOf(null, "", "lpg")) {
            assertEquals(FuelType.GASOLINE, org.compass.cng.data.preferences.manualReserveFuel(value))
        }
    }

    @Test
    fun spokenGasolineOpensItsOwnStopOnAGasVehicle() = runTest {
        val vm = RoutePlannerViewModel(multiFuelRepository(), backendSystemInfoRepository = systemInfo("0.8.0"))
        runCurrent()
        vm.openDestinationSearch()
        vm.acceptVoiceQuery("distributore di benzina")
        assertEquals(PlannerStage.CONFIGURE_CNG, vm.uiState.value.stage)
        assertEquals(FuelType.GASOLINE, vm.uiState.value.activeStopFuel)
    }

    @Test
    fun spokenWorkSuggestsPrivateFavoriteWithoutProviderCallsOrAutomaticNavigation() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val work = FavoritePlace("work", "Lavoro", Coordinate(45.3, 10.8))
        val viewModel = RoutePlannerViewModel(repository,
            favoritePlaceRepository = InMemoryFavoritePlaceRepository(listOf(work)),
            serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        viewModel.openDestinationSearch()
        viewModel.acceptVoiceQuery("Portami al lavoro")
        assertEquals(PlannerStage.FAVORITE_PLACES, viewModel.uiState.value.stage)
        assertEquals(listOf(work), viewModel.uiState.value.favoritePlaces)
        assertNull(viewModel.uiState.value.destinationLocationMethod)
        viewModel.selectFavoritePlace(work.id)
        advanceTimeBy(1000); runCurrent()
        assertEquals("Lavoro", viewModel.uiState.value.destinationDisplayName)
        assertEquals(RouteLocationMethod.FAVORITES, viewModel.uiState.value.destinationLocationMethod)
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertEquals(0, repository.destinationSuggestCalls)
        assertEquals(0, repository.destinationResolveCalls)
        assertEquals(NavigationPhase.IDLE, viewModel.navigationState.value.phase)
    }

    @Test
    fun spokenAmbiguousFavoriteRequiresChoiceAndCngNeedsExistingRoute() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val places = listOf(FavoritePlace("1", "Caffè", Coordinate(45.0, 9.0)),
            FavoritePlace("2", "Caffe", Coordinate(46.0, 9.0)))
        val viewModel = RoutePlannerViewModel(repository,
            favoritePlaceRepository = InMemoryFavoritePlaceRepository(places),
            serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        viewModel.openDestinationSearch()
        viewModel.acceptVoiceQuery("Portami al caffè")
        assertEquals(PlannerStage.FAVORITE_PLACES, viewModel.uiState.value.stage)
        assertEquals(2, viewModel.uiState.value.favoritePlaces.size)
        assertNull(viewModel.uiState.value.destinationLocationMethod)
        viewModel.openDestinationSearch()
        viewModel.acceptVoiceQuery("Trova un distributore di metano")
        advanceTimeBy(1000); runCurrent()
        assertTrue(viewModel.uiState.value.message!!.contains("imposta prima un percorso"))
        assertEquals(0, repository.destinationSuggestCalls)
    }

    @Test
    fun spokenSplitPortaMiSuggestsWorkInsteadOfSearchingTheLiteralTranscript() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val work = FavoritePlace("work", "Lavoro", Coordinate(45.3, 10.8))
        val viewModel = RoutePlannerViewModel(repository,
            favoritePlaceRepository = InMemoryFavoritePlaceRepository(listOf(work)),
            serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        viewModel.openDestinationSearch()
        viewModel.acceptVoiceQuery("porta mi al lavoro")
        assertEquals(PlannerStage.FAVORITE_PLACES, viewModel.uiState.value.stage)
        assertEquals(listOf(work), viewModel.uiState.value.favoritePlaces)
        assertNull(viewModel.uiState.value.destinationLocationMethod)
        viewModel.selectFavoritePlace(work.id)
        advanceTimeBy(1000); runCurrent()
        assertEquals("Lavoro", viewModel.uiState.value.destinationDisplayName)
        assertEquals(RouteLocationMethod.FAVORITES, viewModel.uiState.value.destinationLocationMethod)
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertEquals(0, repository.destinationSuggestCalls)
        assertEquals(0, repository.destinationResolveCalls)
        assertEquals(NavigationPhase.IDLE, viewModel.navigationState.value.phase)
    }

    @Test
    fun spokenFavoriteCatalogUsesCoordinatesForDifferentNamesAndPhrasings() = runTest {
        val catalog = listOf(FavoritePlace("a", "Officina Rossi", Coordinate(45.3, 10.8)),
            FavoritePlace("b", "Casa mamma", Coordinate(45.2, 10.9)),
            FavoritePlace("c", "Studio 2", Coordinate(45.1, 10.7)))
        for ((spoken, expected) in listOf("Vai da Officina Rossi" to catalog[0],
            "Portami a casamamma" to catalog[1], "Vorrei andare al mio studio due" to catalog[2])) {
            val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
            val viewModel = RoutePlannerViewModel(repository,
                favoritePlaceRepository = InMemoryFavoritePlaceRepository(catalog),
                serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
            viewModel.openDestinationSearch()
            viewModel.acceptVoiceQuery(spoken)
            assertEquals(PlannerStage.FAVORITE_PLACES, viewModel.uiState.value.stage)
            assertEquals(listOf(expected), viewModel.uiState.value.favoritePlaces)
            viewModel.selectFavoritePlace(expected.id)
            advanceTimeBy(1000); runCurrent()
            assertEquals(expected.name, viewModel.uiState.value.destinationDisplayName)
            assertEquals(requireNotNull(expected.location).latitude, viewModel.uiState.value.destinationLatitudeInput.toDouble(), 0.000001)
            assertEquals(requireNotNull(expected.location).longitude, viewModel.uiState.value.destinationLongitudeInput.toDouble(), 0.000001)
            assertEquals(RouteLocationMethod.FAVORITES, viewModel.uiState.value.destinationLocationMethod)
            assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
            assertEquals(0, repository.destinationSuggestCalls)
            assertEquals(0, repository.destinationResolveCalls)
            assertEquals(NavigationPhase.IDLE, viewModel.navigationState.value.phase)
        }
    }

    @Test
    fun approximateAndUnknownExplicitFavoritesStayLocalAndRequireAChoice() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val catalog = listOf(FavoritePlace("gym", "Palestra", Coordinate(45.3, 10.8)))
        val viewModel = RoutePlannerViewModel(repository,
            favoritePlaceRepository = InMemoryFavoritePlaceRepository(catalog),
            serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        for (spoken in listOf("Vai a Palesra", "Portami al preferito xyz")) {
            viewModel.openDestinationSearch()
            viewModel.acceptVoiceQuery(spoken)
            advanceTimeBy(1000); runCurrent()
            assertEquals(PlannerStage.FAVORITE_PLACES, viewModel.uiState.value.stage)
            assertEquals(catalog, viewModel.uiState.value.favoritePlaces)
            assertNull(viewModel.uiState.value.destinationLocationMethod)
            assertEquals(0, repository.destinationSuggestCalls)
        }
    }

    @Test
    fun spokenPartialFavoriteRequiresSelectionEvenWithOneCandidate() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository,
            favoritePlaceRepository = InMemoryFavoritePlaceRepository(listOf(
                FavoritePlace("work", "Lavoro Milano", Coordinate(45.3, 10.8)))),
            serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        viewModel.openDestinationSearch()
        viewModel.acceptVoiceQuery("Portami al lavoro")
        advanceTimeBy(1000); runCurrent()
        assertEquals(PlannerStage.FAVORITE_PLACES, viewModel.uiState.value.stage)
        assertEquals(1, viewModel.uiState.value.favoritePlaces.size)
        assertNull(viewModel.uiState.value.destinationLocationMethod)
        assertEquals(0, repository.destinationSuggestCalls)
    }

    @Test
    fun spokenDistantAddressUsesExistingDebounceAndSearchBias() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val clock = Clock.fixed(Instant.parse("2026-11-05T10:00:00Z"), ZoneOffset.UTC)
        val viewModel = RoutePlannerViewModel(repository, clock = clock,
            serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        val here = Coordinate(45.4, 10.9)
        viewModel.updateFollowLocation(NavigationLocation(here, 5.0, 0.0, null, clock.millis()))
        viewModel.openDestinationSearch()
        repository.destinationSuggestionsResult = Result.success(DestinationSuggestions(
            requireNotNull(viewModel.uiState.value.destinationSearchSessionId), 2, emptyList()))
        viewModel.acceptVoiceQuery("Portami in Via Roma civico ventotto a Palermo")
        runCurrent(); advanceTimeBy(799); runCurrent()
        assertEquals(0, repository.destinationSuggestCalls)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, repository.destinationSuggestCalls)
        assertEquals("Via Roma, 28 a Palermo", repository.lastDestinationSuggestRequest!!.query)
        assertEquals(here, repository.lastDestinationSuggestRequest!!.context.location)
        assertEquals("Via Roma, 28 a Palermo", viewModel.uiState.value.placeSearchQuery)

        viewModel.acceptVoiceQuery("Portami in Via Roma civico ventotto a Palermo")
        runCurrent(); advanceTimeBy(799); runCurrent()
        assertEquals(1, repository.destinationSuggestCalls)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, repository.destinationSuggestCalls)
        assertEquals(
            org.compass.cng.domain.model.DestinationSearchOperation.TEXT_SEARCH,
            repository.lastDestinationSuggestRequest!!.operation,
        )
        assertEquals(0, repository.destinationResolveCalls)
    }

    @Test
    fun arrivalNoticeReturnsToFollowAndCanBeDismissedWithoutRestartingGuidance() = runTest {
        val session = NavigationSession()
        val vm = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())), navigationSession = session,
        )
        runCurrent()
        vm.openNavigationPreview()
        vm.startNavigation()
        session.notifyDestinationReached()
        assertTrue(vm.arrivalNotice.value)
        vm.completeArrival()
        assertEquals(PlannerStage.FOLLOW, vm.uiState.value.stage)
        assertTrue(vm.uiState.value.destinationReachedNotice)
        assertFalse(vm.arrivalNotice.value)
        assertEquals(NavigationPhase.IDLE, vm.navigationState.value.phase)
        vm.dismissArrivalNotice()
        assertFalse(vm.uiState.value.destinationReachedNotice)
    }

    @Test
    fun followFuelButtonListsNearestStationsWithPriceAndEtaWithoutAQuery() = runTest {
        val clock = Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), ZoneOffset.UTC)
        val base = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        var requested: Pair<Boolean, Int>? = null
        val stations = (1..5).map { index ->
            org.compass.cng.domain.model.NearbyFuelStation(
                "$index", "Station $index", "Verona", Coordinate(45.4 + index / 100.0, 11.0),
                distanceMeters = index * 1_000.0, price = null,
                roadDistanceMeters = index * 1_500.0, durationSeconds = index * 120.0,
            )
        }
        val repository = object : RoutingRepository by base {
            override suspend fun nearestFuelStations(position: Coordinate, allowHighways: Boolean, count: Int):
                List<org.compass.cng.domain.model.NearbyFuelStation> {
                requested = allowHighways to count
                return stations
            }
        }
        val vm = RoutePlannerViewModel(repository, clock = clock, serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        runCurrent()
        vm.updateFollowLocation(NavigationLocation(Coordinate(45.4, 11.0), 5.0, null, null, clock.millis()))
        vm.searchNearbyFuel()
        runCurrent()

        val search = requireNotNull(vm.uiState.value.nearbyFuelSearch)
        assertEquals(true to 5, requested)
        assertEquals(stations, search.stations)
        assertFalse(search.loading)
        assertFalse(search.etaLoading)
        assertFalse(search.offline)
        assertEquals(0, base.previewCalls)
        assertEquals("4 min · arrivo " + formatTime(OffsetDateTime.parse("2026-12-19T10:04:00Z")),
            nearbyFuelEta(search.stations[1], search.computedAtEpochMillis))
        vm.useNearbyFuelStation(search.stations.first())
        val trip = vm.uiState.value
        assertEquals(PlannerStage.CONFIGURE_ROUTE, trip.stage)
        // The list was ranked from here, so the origin is the current position, already confirmed.
        assertEquals(RouteLocationMethod.CURRENT_LOCATION, trip.originLocationMethod)
        assertEquals(CurrentLocationAcquisitionStatus.SUCCESS, trip.originCurrentLocationStatus)
        assertEquals(45.4, trip.originLatitudeInput.toDouble(), 1e-9)
        assertEquals(11.0, trip.originLongitudeInput.toDouble(), 1e-9)
        assertEquals(RouteLocationMethod.FUEL_STATION, trip.destinationLocationMethod)
        assertEquals("Station 1", trip.destinationDisplayName)
        assertEquals(45.41, trip.destinationLatitudeInput.toDouble(), 1e-9)
        assertEquals("San Giovanni Lupatoto", displayMunicipality("SAN GIOVANNI LUPATOTO"))
        assertEquals("Sant'Ambrogio di Valpolicella", displayMunicipality("SANT'AMBROGIO DI VALPOLICELLA"))
    }

    @Test
    fun offlineNearestStationsGetEtaFromLocalRoutesAndNoPrice() = runTest {
        val availability = org.compass.cng.offline.BackendAvailability().apply { networkChanged(false) }
        val base = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val near = Coordinate(45.41, 11.0)
        val far = Coordinate(45.42, 11.0)
        val routed = mutableListOf<Coordinate>()
        val repository = object : RoutingRepository by base {
            override suspend fun nearestFuelStations(position: Coordinate, allowHighways: Boolean, count: Int) = listOf(
                org.compass.cng.domain.model.NearbyFuelStation("a", "A", null, near, 1_000.0, null),
                org.compass.cng.domain.model.NearbyFuelStation("b", "B", null, far, 2_000.0, null),
            )

            override suspend fun previewRoute(origin: Coordinate, destination: Coordinate,
                originDirection: org.compass.cng.domain.RouteOriginDirection?, allowHighways: Boolean,
                travelMode: org.compass.cng.domain.model.RouteTravelMode): RoutePreview {
                routed += destination
                // The straight-line nearest station is the longer drive.
                return if (destination == near) sampleRoute(distanceMeters = 9_000.0, durationSeconds = 600.0)
                else sampleRoute(distanceMeters = 3_000.0, durationSeconds = 240.0)
            }
        }
        val vm = RoutePlannerViewModel(repository, backendAvailability = availability, serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        runCurrent()
        vm.updateFollowLocation(NavigationLocation(Coordinate(45.4, 11.0), 5.0, null, null, System.currentTimeMillis()))
        vm.searchNearbyFuel()
        runCurrent()

        val search = requireNotNull(vm.uiState.value.nearbyFuelSearch)
        assertTrue(search.offline)
        assertFalse(search.etaLoading)
        assertEquals(listOf(near, far), routed)
        assertEquals(listOf("b", "a"), search.stations.map { it.id })
        assertEquals(listOf(240.0, 600.0), search.stations.map { it.durationSeconds })
        assertTrue(search.stations.all { it.price == null })
    }

    @Test
    fun nearestStationFailureIsShownAndClosingCancelsTheSearch() = runTest {
        val base = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val repository = object : RoutingRepository by base {
            override suspend fun nearestFuelStations(position: Coordinate, allowHighways: Boolean, count: Int):
                List<org.compass.cng.domain.model.NearbyFuelStation> =
                throw RoutePreviewException(RoutePreviewFailure.NETWORK)
        }
        val vm = RoutePlannerViewModel(repository, serverConnectionRepository = configuredServerRepository(), startInFollowMode = true)
        runCurrent()
        vm.searchNearbyFuel()
        assertNull("No position, no search", vm.uiState.value.nearbyFuelSearch)
        vm.updateFollowLocation(NavigationLocation(Coordinate(45.4, 11.0), 5.0, null, null, System.currentTimeMillis()))
        vm.searchNearbyFuel()
        runCurrent()
        val search = requireNotNull(vm.uiState.value.nearbyFuelSearch)
        assertFalse(search.loading)
        assertTrue(search.stations.isEmpty())
        assertTrue(search.message != null)
        vm.closeNearbyFuelSearch()
        assertNull(vm.uiState.value.nearbyFuelSearch)
    }

    @Test
    fun directNavigationRequestsStartAndCanBeConsumedWithoutChangingRoute() = runTest {
        val vm = RoutePlannerViewModel(FakeRoutingRepository(baseResult = Result.success(sampleRoute())))
        runCurrent()
        vm.requestDirectNavigation()
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, vm.uiState.value.stage)
        assertTrue(vm.uiState.value.directNavigationRequested)
        vm.consumeDirectNavigationRequest()
        assertFalse(vm.uiState.value.directNavigationRequested)
        vm.startNavigation()
        assertEquals(NavigationPhase.NAVIGATING, vm.navigationState.value.phase)
        vm.stopNavigation()
        assertEquals(PlannerStage.FOLLOW, vm.uiState.value.stage)
    }

    @Test
    fun parkingRequiresReplacementConsentAndPersistsAsOneFavorite() = runTest {
        val favorites = InMemoryFavoritePlaceRepository()
        val vm = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
            favoritePlaceRepository = favorites,
        )
        runCurrent()
        val first = Coordinate(45.43, 10.99)
        val second = Coordinate(45.44, 11.0)
        vm.updateFollowLocation(NavigationLocation(first, 5.0, null, null, System.currentTimeMillis()))
        vm.requestSaveParking()
        assertEquals(first, favorites.load().single().location)
        assertTrue(favorites.load().single().isParking)
        assertTrue(vm.uiState.value.parkingNotice!!.contains("preferite"))
        vm.dismissParkingDialog()
        vm.updateFollowLocation(NavigationLocation(second, 5.0, null, null, System.currentTimeMillis()))
        vm.requestSaveParking()
        assertEquals(first, favorites.load().single().location)
        assertEquals(second, vm.uiState.value.pendingParking)
        vm.dismissParkingDialog()
        assertEquals(first, favorites.load().single().location)
        vm.requestSaveParking()
        vm.confirmReplaceParking()
        assertEquals(second, favorites.load().single().location)
        val restored = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
            favoritePlaceRepository = favorites,
        )
        assertEquals("Parcheggio", restored.uiState.value.favoritePlaces.single().name)
        vm.updateFollowLocation(NavigationLocation(first, 5.0, null, null, 1L))
        vm.dismissParkingDialog()
        vm.requestSaveParking()
        assertNull(vm.uiState.value.pendingParking)
        assertEquals(second, favorites.load().single().location)
    }

    @Test
    fun parkingAcceptsFollowFixWhoseGnssTimeRunsAheadOfDeviceClock() = runTest {
        val favorites = InMemoryFavoritePlaceRepository()
        val vm = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
            favoritePlaceRepository = favorites,
        )
        runCurrent()
        val now = System.currentTimeMillis()
        val coordinate = Coordinate(45.43, 10.99)
        vm.updateFollowLocation(
            NavigationLocation(coordinate, 6.0, 0.0, null, now + 1_500L, receivedAtEpochMillis = now),
        )
        vm.requestSaveParking()
        assertEquals(coordinate, favorites.load().single().location)
    }

    @Test
    fun changingToBicycleRecalculatesWithSameEndpointsAndBlocksCngActions() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        runCurrent()
        val original = requireNotNull(viewModel.uiState.value.baseRoute)
        viewModel.openRouteConfiguration()
        viewModel.updateRouteTravelMode(RouteTravelMode.CYCLING)
        assertNull(viewModel.uiState.value.baseRoute)
        assertTrue(viewModel.uiState.value.routeInputsDirty)
        viewModel.applyRouteInputs()
        runCurrent()
        val cycling = requireNotNull(viewModel.uiState.value.baseRoute)
        assertEquals(RouteTravelMode.CYCLING, cycling.travelMode)
        assertEquals(original.origin, cycling.origin)
        assertEquals(original.destination, cycling.destination)
        assertFalse(viewModel.uiState.value.highwayConfirmationPromptVisible)
        viewModel.openPredictiveRange()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        viewModel.addIntermediateStop()
        viewModel.addCngIntermediateStop()
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, viewModel.uiState.value.stage)
        assertEquals(0, repository.candidateCalls)
        assertEquals(0, repository.predictiveCalls)
    }

    @Test
    fun backFromTripCustomizationReturnsToEndpointConfiguration() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )
        runCurrent()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)

        viewModel.navigateBack()

        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertTrue(viewModel.uiState.value.baseRoute != null)
    }

    @Test
    fun backFromEndpointConfigurationNeverLoopsWithTripCustomization() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )
        runCurrent()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)

        viewModel.navigateBack()
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertTrue(viewModel.backLeavesTrip())

        viewModel.navigateBack()
        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.baseRoute)
    }

    @Test
    fun editingEndpointsFromTripCustomizationReturnsOnceThenLeaves() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )
        runCurrent()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)

        viewModel.openRouteConfiguration()
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertFalse(viewModel.backLeavesTrip())
        viewModel.navigateBack()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)

        viewModel.navigateBack()
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        viewModel.navigateBack()
        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
    }

    @Test
    fun optionsPersistThemeVoiceAndHighwaysAndReturnToTheOpeningScreen() = runTest {
        val preferences = InMemoryAppPreferencesRepository(
            AppPreferences(theme = AppThemePreference.SYSTEM, voiceGuidanceDefault = true),
        )
        val backendInfo = BackendSystemInfo(
            service = "compass-api",
            version = "0.1.0",
            status = "ok",
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
            appPreferencesRepository = preferences,
            backendSystemInfoRepository = object : BackendSystemInfoRepository {
                override suspend fun load(): BackendSystemInfo = backendInfo
            },
        )
        runCurrent()

        viewModel.openOptions()
        runCurrent()
        viewModel.updateAppTheme(AppThemePreference.DARK)
        viewModel.updateVoiceGuidanceDefault(false)
        viewModel.updateHighwaysEnabled(false)

        assertEquals(PlannerStage.OPTIONS, viewModel.uiState.value.stage)
        assertEquals(AppThemePreference.DARK, preferences.load().theme)
        assertFalse(preferences.load().voiceGuidanceDefault)
        assertFalse(preferences.load().highwaysEnabled)
        assertFalse(viewModel.navigationState.value.voiceGuidanceEnabled)
        assertEquals(backendInfo, viewModel.uiState.value.backendSystemInfo)

        viewModel.navigateBack()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
    }

    @Test
    fun disabledHighwayPreferenceExcludesThemFromInitialRouteWithoutPrompt() = runTest {
        val preferences = InMemoryAppPreferencesRepository(
            AppPreferences(highwaysEnabled = false),
        )
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            appPreferencesRepository = preferences,
        )

        runCurrent()

        assertEquals(false, repository.lastAllowHighways)
        assertFalse(viewModel.uiState.value.highwayConfirmationPromptVisible)
        assertFalse(viewModel.uiState.value.baseRoute?.allowsHighways ?: true)
    }

    @Test
    fun choosingAnObjectiveSavesItAndRecalculatesTheDirectRoute() = runTest {
        val preferences = InMemoryAppPreferencesRepository()
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository, appPreferencesRepository = preferences,
        )
        runCurrent()
        val calls = repository.previewCalls
        assertEquals(RouteObjective.TIME, viewModel.uiState.value.baseRoute?.objective)

        viewModel.updateRouteObjective(RouteObjective.CONSUMPTION)
        runCurrent()

        assertEquals(RouteObjective.CONSUMPTION, preferences.load().routeObjective)
        assertEquals(RouteObjective.CONSUMPTION, viewModel.uiState.value.baseRoute?.objective)
        assertEquals(calls + 1, repository.previewCalls)
        assertNull(viewModel.uiState.value.message)
    }

    @Test
    fun anOlderServerKeepsTimeAndSaysSo() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        repository.supportsObjectives = false
        val viewModel = RoutePlannerViewModel(repository)
        runCurrent()

        viewModel.updateRouteObjective(RouteObjective.DISTANCE)
        runCurrent()

        assertEquals(RouteObjective.TIME, viewModel.uiState.value.baseRoute?.objective)
        assertEquals(ROUTE_OBJECTIVE_UNSUPPORTED_MESSAGE, viewModel.uiState.value.message)
    }

    @Test
    fun confirmingHighwayUseKeepsTheSummaryClearAndASeparateTripAsksAgain() = runTest {
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute().copy(usesHighways = true)),
        )
        val viewModel = RoutePlannerViewModel(repository)
        runCurrent()

        assertTrue(viewModel.uiState.value.highwayConfirmationPromptVisible)
        viewModel.confirmHighwayRoute()
        viewModel.openNavigationPreview()

        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
        assertFalse(viewModel.uiState.value.highwayConfirmationPromptVisible)

        viewModel.openRouteConfiguration()
        viewModel.updateDestinationLatitude("45.4642")
        viewModel.updateDestinationLongitude("9.1900")
        viewModel.applyRouteInputs()
        runCurrent()
        assertEquals(Coordinate(45.4642, 9.1900), viewModel.uiState.value.activeDestination)
        assertTrue(viewModel.uiState.value.highwayConfirmationPromptVisible)
    }

    @Test
    fun rejectingHighwayRouteRecalculatesOnlyThatRouteWithoutChangingPreference() = runTest {
        val preferences = InMemoryAppPreferencesRepository(
            AppPreferences(highwaysEnabled = true),
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute().copy(usesHighways = true)),
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            appPreferencesRepository = preferences,
        )
        runCurrent()

        assertTrue(viewModel.uiState.value.highwayConfirmationPromptVisible)

        viewModel.recalculateWithoutHighways()
        runCurrent()

        assertEquals(false, repository.lastAllowHighways)
        assertTrue(preferences.load().highwaysEnabled)
        assertFalse(viewModel.uiState.value.highwayConfirmationPromptVisible)
        assertFalse(viewModel.uiState.value.baseRoute?.usesHighways ?: true)
        assertFalse(viewModel.uiState.value.baseRoute?.allowsHighways ?: true)
    }

    @Test
    fun rejectingHighwayRouteExposesProgressUntilRecalculationCompletes() = runTest {
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute().copy(usesHighways = true)),
            highwayExcludedPreviewDelayMillis = 1_000L,
        )
        val viewModel = RoutePlannerViewModel(repository)
        runCurrent()

        viewModel.recalculateWithoutHighways()
        runCurrent()

        assertFalse(viewModel.uiState.value.highwayConfirmationPromptVisible)
        assertEquals(
            PlannerOperation.HIGHWAY_RECALCULATION,
            viewModel.uiState.value.operation,
        )

        advanceTimeBy(999L)
        runCurrent()
        assertEquals(
            PlannerOperation.HIGHWAY_RECALCULATION,
            viewModel.uiState.value.operation,
        )

        advanceTimeBy(1L)
        runCurrent()
        assertNull(viewModel.uiState.value.operation)
    }

    @Test
    fun everyNewNavigationPullsAndAppliesThePersistedVoiceDefault() = runTest {
        val preferences = InMemoryAppPreferencesRepository(
            AppPreferences(voiceGuidanceDefault = true),
        )
        val navigationSession = NavigationSession()
        val viewModel = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(
                baseResult = Result.success(sampleRoute()),
            ),
            navigationSession = navigationSession,
            appPreferencesRepository = preferences,
        )
        runCurrent()
        viewModel.openNavigationPreview()
        assertTrue(navigationSession.state.value.voiceGuidanceEnabled)

        preferences.save(preferences.load().copy(voiceGuidanceDefault = false))
        viewModel.startNavigation()

        assertEquals(NavigationPhase.NAVIGATING, navigationSession.state.value.phase)
        assertFalse(navigationSession.state.value.voiceGuidanceEnabled)
        assertFalse(viewModel.uiState.value.voiceGuidanceDefault)
    }

    @Test
    fun destinationSearchDebouncesOneLocalizedTextSearchByEightHundredMilliseconds() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, emptyList()),
        )

        viewModel.updatePlaceSearchQuery("farma")
        runCurrent()
        advanceTimeBy(799)
        runCurrent()
        assertEquals(0, repository.destinationSuggestCalls)

        viewModel.updatePlaceSearchQuery("farmacia")
        runCurrent()
        advanceTimeBy(799)
        runCurrent()
        assertEquals(0, repository.destinationSuggestCalls)
        advanceTimeBy(1)
        runCurrent()

        assertEquals(1, repository.destinationSuggestCalls)
        assertEquals(
            org.compass.cng.domain.model.DestinationSearchOperation.TEXT_SEARCH,
            repository.lastDestinationSuggestRequest?.operation,
        )
    }

    @Test
    fun explicitSearchCancelsDelayedLocalizedSearchAndUsesTextSearchOnce() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, emptyList()),
        )

        viewModel.updatePlaceSearchQuery("farmacia")
        runCurrent()
        viewModel.searchDestinations()
        runCurrent()
        advanceTimeBy(800)
        runCurrent()

        assertEquals(1, repository.destinationSuggestCalls)
        assertEquals(
            org.compass.cng.domain.model.DestinationSearchOperation.TEXT_SEARCH,
            repository.lastDestinationSuggestRequest?.operation,
        )
    }
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun productionStartModeFollowsGpsWithoutLoadingADefaultRoute() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        val location = NavigationLocation(
            coordinate = Coordinate(45.4642, 9.19),
            accuracyMeters = 4.0,
            speedMetersPerSecond = 8.0,
            bearingDegrees = 25.0,
            timestampEpochMillis = 1_000L,
        )

        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.baseRoute)
        assertEquals("", viewModel.uiState.value.originLatitudeInput)
        assertEquals("", viewModel.uiState.value.destinationLatitudeInput)
        assertEquals(0, repository.previewCalls)

        viewModel.updateFollowLocation(location)

        assertEquals(location, viewModel.uiState.value.followLocation)
        assertEquals(0, repository.previewCalls)
    }

    @Test
    fun applicationFactoryEnablesRouteFreeFollowAtStartup() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel.Factory(
            routingRepository = repository,
            navigationSession = NavigationSession(),
            vehicleProfileRepository = InMemoryVehicleProfileRepository(),
            serverConnectionRepository = configuredServerRepository(),
        ).create(RoutePlannerViewModel::class.java)

        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.baseRoute)
        assertEquals(0, repository.previewCalls)
    }

    @Test
    fun productionStartupOpensServerConfigurationWhenCredentialsAreMissing() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = InMemoryServerConnectionRepository(),
            startInFollowMode = true,
        )

        assertEquals(PlannerStage.SERVER_CONNECTION, viewModel.uiState.value.stage)
        assertEquals("Configura il server Compass per continuare.", viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.baseRoute)
        assertEquals(0, repository.previewCalls)
    }

    @Test
    fun productionStartupDiscardsAnInactiveCachedPreview() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val session = NavigationSession().apply { preview(sampleRoute().toNavigationRoute()) }

        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            navigationSession = session,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )

        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
        assertNull(viewModel.navigationState.value.route)
        assertEquals(0, repository.previewCalls)
    }

    @Test
    fun savingServerProfileInFollowModeDoesNotCreateATrip() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            startInFollowMode = true,
        )

        viewModel.updateServerBaseUrl("https://compass.example.test/")
        viewModel.updateServerUsername("driver")
        viewModel.updateServerPassword("secret")
        viewModel.saveServerConnection()

        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.baseRoute)
        assertEquals(0, repository.previewCalls)
    }

    @Test
    fun tripSelectorSupportsSearchAndCurrentLocationForEitherEndpoint() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        val searchedOrigin = PlaceSearchResult(
            id = "origin",
            displayName = "Verona Porta Nuova",
            address = "Verona",
            location = Coordinate(45.429, 10.982),
            kind = PlaceKind.POI,
            category = "railway_station",
            poiName = "Verona Porta Nuova",
            provider = "fixture",
        )
        val currentDestination = Coordinate(45.0703, 7.6869)

        viewModel.openRouteConfiguration()
        viewModel.openPlaceSearch(RouteEndpoint.ORIGIN)
        viewModel.selectPlace(searchedOrigin)
        viewModel.currentLocationRequested(RouteEndpoint.DESTINATION)
        assertEquals(
            CurrentLocationAcquisitionStatus.ACQUIRING,
            viewModel.uiState.value.destinationCurrentLocationStatus,
        )
        viewModel.useCurrentLocation(currentDestination)

        val configured = viewModel.uiState.value
        assertEquals(PlannerStage.CONFIGURE_ROUTE, configured.stage)
        assertEquals(RouteLocationMethod.SEARCH, configured.originLocationMethod)
        assertEquals("Verona Porta Nuova", configured.originDisplayName)
        assertEquals(
            RouteLocationMethod.CURRENT_LOCATION,
            configured.destinationLocationMethod,
        )
        assertEquals("Posizione attuale", configured.destinationDisplayName)
        assertEquals(
            CurrentLocationAcquisitionStatus.SUCCESS,
            configured.destinationCurrentLocationStatus,
        )
        assertNull(configured.message)
        assertEquals(0, repository.previewCalls)

        viewModel.applyRouteInputs()

        assertEquals(1, repository.previewCalls)
        assertEquals(searchedOrigin.location, repository.lastPreviewOrigin)
        assertEquals(currentDestination, repository.lastPreviewDestination)
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertFalse(viewModel.uiState.value.routeInputsDirty)
    }

    @Test
    fun tripActionsStayLockedUntilEditedInputsAreRecalculated() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()

        viewModel.updateDestinationLongitude("12.5")
        assertTrue(viewModel.uiState.value.routeInputsDirty)

        viewModel.openAddStop()
        viewModel.openPredictiveRange()
        viewModel.openNavigationPreview()
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)

        viewModel.applyRouteInputs()
        assertFalse(viewModel.uiState.value.routeInputsDirty)

        viewModel.openPredictiveRange()
        assertEquals(PlannerStage.CONFIGURE_PREDICTIVE, viewModel.uiState.value.stage)
    }

    @Test
    fun intermediateStopDefaultsToOneThirdOfDrivingTimeAndUsesWaypointRouting() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val stop = Coordinate(45.0, 10.0)
        val via = RouteWithIntermediateStop(
            stop = stop,
            // Added distance deliberately exceeds the former 30 km gate: eligibility is now
            // based only on the ten added driving minutes.
            distanceMeters = 150_000.0,
            durationSeconds = 4_200.0,
            legs = listOf(
                sampleRoute(
                    origin = direct.origin,
                    destination = stop,
                    distanceMeters = 50_000.0,
                    durationSeconds = 1_800.0,
                ),
                sampleRoute(
                    origin = stop,
                    destination = direct.destination,
                    distanceMeters = 100_000.0,
                    durationSeconds = 2_400.0,
                ),
            ),
            provider = "valhalla",
            navigation = direct.navigation.copy(
                routeId = "route_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                drivingDurationSeconds = 4_200.0,
                remainingDrivingDurationSeconds = 4_200.0,
                totalTripDurationSeconds = 4_200.0,
            ),
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            intermediateRouteResult = Result.success(via),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()

        viewModel.addIntermediateStop()
        assertEquals("20,0", viewModel.uiState.value.intermediateStopMaximumAddedMinutesInput)
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(stop)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()

        assertEquals(1, repository.intermediateRouteCalls)
        assertEquals(stop, repository.lastIntermediateStop)
        assertEquals(via.asMultiple(), viewModel.uiState.value.intermediateStopsRoute)
        assertEquals(listOf(stop), viewModel.uiState.value.plannedIntermediateStops.map { it.location })
        assertFalse(viewModel.uiState.value.routeInputsDirty)
    }

    @Test
    fun customAddedTimeLimitDoesNotBlockManualMapSelection() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val stop = Coordinate(45.0, 10.0)
        val via = RouteWithIntermediateStop(
            stop = stop,
            distanceMeters = 101_000.0,
            durationSeconds = 3_960.0,
            legs = listOf(
                sampleRoute(
                    origin = direct.origin,
                    destination = stop,
                    distanceMeters = 50_000.0,
                    durationSeconds = 1_980.0,
                ),
                sampleRoute(
                    origin = stop,
                    destination = direct.destination,
                    distanceMeters = 51_000.0,
                    durationSeconds = 1_980.0,
                ),
            ),
            provider = "valhalla",
            navigation = direct.navigation.copy(
                routeId = "route_custom_added_time_limit",
                drivingDurationSeconds = 3_960.0,
                remainingDrivingDurationSeconds = 3_960.0,
                totalTripDurationSeconds = 3_960.0,
            ),
        )
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(
                baseResult = Result.success(direct),
                intermediateRouteResult = Result.success(via),
            ),
        )

        viewModel.openRouteConfiguration()
        viewModel.addIntermediateStop()
        viewModel.updateIntermediateStopMaximumAddedMinutes("5")
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(stop)
        viewModel.confirmMapPointPicker()

        val preview = viewModel.uiState.value
        assertEquals(PlannerStage.INTERMEDIATE_STOP_PREVIEW, preview.stage)
        assertTrue(preview.plannedIntermediateStops.isEmpty())
        assertEquals(via.asMultiple(), preview.pendingIntermediateStopsRoute)
        assertNull(preview.message)

        viewModel.chooseIntermediateStop()

        val committed = viewModel.uiState.value
        assertEquals(listOf(stop), committed.plannedIntermediateStops.map { it.location })
        assertEquals(via.asMultiple(), committed.intermediateStopsRoute)
        assertEquals(direct.destination, committed.baseRoute?.destination)

        viewModel.calculateIntermediateStopsRoute()

        val completed = viewModel.uiState.value
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, completed.stage)
        assertEquals(listOf(stop), completed.plannedIntermediateStops.map { it.location })
        assertEquals(direct.destination, completed.baseRoute?.destination)
    }

    @Test
    fun backingOutOfAnEmptyIntermediateStopDraftDoesNotCreateAPhantomStop() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )

        viewModel.addIntermediateStop()
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, viewModel.uiState.value.stage)
        assertFalse(viewModel.uiState.value.intermediateStopEnabled)

        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.navigateBack()
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, viewModel.uiState.value.stage)

        viewModel.navigateBack()
        val abandoned = viewModel.uiState.value
        assertEquals(PlannerStage.PREVIEW, abandoned.stage)
        assertFalse(abandoned.intermediateStopEnabled)
        assertTrue(abandoned.plannedIntermediateStops.isEmpty())
        assertNull(abandoned.intermediateStopsRoute)
        assertEquals("", abandoned.intermediateStopLatitudeInput)
        assertEquals("", abandoned.intermediateStopLongitudeInput)

        viewModel.addIntermediateStop()
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, viewModel.uiState.value.stage)
    }

    @Test
    fun backingOutOfIntermediateSearchDoesNotDisableTripActions() = runTest {
        val viewModel = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(
                baseResult = Result.success(sampleRoute()),
            ),
            serverConnectionRepository = configuredServerRepository(),
        )

        viewModel.addIntermediateStop()
        viewModel.openPlaceSearch(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.navigateBack()
        viewModel.navigateBack()

        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertFalse(viewModel.uiState.value.intermediateStopEnabled)
        assertTrue(viewModel.uiState.value.plannedIntermediateStops.isEmpty())
        assertNull(viewModel.uiState.value.destinationSearchSessionId)
        assertTrue(viewModel.uiState.value.destinationSuggestions.isEmpty())
    }

    @Test
    fun recalculatingEndpointsClearsCommittedStopStateAtomically() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val stop = Coordinate(45.4, 11.0)
        val via = RouteWithIntermediateStop(
            stop = stop,
            distanceMeters = 105_000.0,
            durationSeconds = 3_900.0,
            legs = listOf(
                sampleRoute(origin = direct.origin, destination = stop),
                sampleRoute(origin = stop, destination = direct.destination),
            ),
            provider = "valhalla",
            navigation = direct.navigation,
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            intermediateRouteResult = Result.success(via),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()
        viewModel.addIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(stop)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()
        assertTrue(viewModel.uiState.value.intermediateStopEnabled)
        assertEquals(1, viewModel.uiState.value.plannedIntermediateStops.size)

        viewModel.openRouteConfiguration()
        viewModel.applyRouteInputs()

        val recalculated = viewModel.uiState.value
        assertFalse(recalculated.intermediateStopEnabled)
        assertTrue(recalculated.plannedIntermediateStops.isEmpty())
        assertNull(recalculated.intermediateStopsRoute)
        assertEquals("", recalculated.intermediateStopLatitudeInput)
        assertEquals("", recalculated.intermediateStopLongitudeInput)
    }

    @Test
    fun favoritePlaceCanBeSavedRenamedSelectedAndDeletedWithoutSearchCalls() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val favoriteRepository = InMemoryFavoritePlaceRepository()
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            favoritePlaceRepository = favoriteRepository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        val home = Coordinate(45.4384, 10.9916)
        viewModel.openRouteConfiguration()
        viewModel.openMapPointPicker(RouteEndpoint.DESTINATION)
        viewModel.updateMapPickerCoordinate(home)
        viewModel.confirmMapPointPicker()

        viewModel.openFavoritePlaces(RouteEndpoint.DESTINATION)
        viewModel.updateFavoritePlaceName("Casa")
        viewModel.saveFavoritePlace()

        val placeId = viewModel.uiState.value.favoritePlaces.single().id
        assertEquals("Casa", favoriteRepository.load().single().name)
        viewModel.editFavoritePlace(placeId)
        viewModel.updateFavoritePlaceName("Abitazione")
        viewModel.saveFavoritePlace()
        viewModel.selectFavoritePlace(placeId)

        val selected = viewModel.uiState.value
        assertEquals(PlannerStage.CONFIGURE_ROUTE, selected.stage)
        assertEquals(RouteLocationMethod.FAVORITES, selected.destinationLocationMethod)
        assertEquals("Abitazione", selected.destinationDisplayName)
        assertEquals("45.438400", selected.destinationLatitudeInput)
        assertEquals("10.991600", selected.destinationLongitudeInput)
        assertEquals(0, repository.destinationSuggestCalls)
        assertEquals(0, repository.destinationResolveCalls)

        viewModel.openFavoritePlaces(RouteEndpoint.DESTINATION)
        viewModel.deleteFavoritePlace(placeId)
        assertTrue(viewModel.uiState.value.favoritePlaces.isEmpty())
        assertTrue(favoriteRepository.load().isEmpty())
    }

    @Test
    fun favoriteFromASearchExpiresAndIsReadAgainFromItsPlaceId() = runTest {
        val now = java.time.Instant.parse("2027-01-01T08:00:00Z")
        val suggestion = destinationSuggestion()
        val resolved = resolvedDestination(suggestion)
        val moved = Coordinate(45.4650, 9.1920)
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val favorites = InMemoryFavoritePlaceRepository()
        fun planner(instant: java.time.Instant) = RoutePlannerViewModel(
            routingRepository = repository,
            clock = java.time.Clock.fixed(instant, java.time.ZoneOffset.UTC),
            favoritePlaceRepository = favorites,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        val saving = planner(now)
        saving.openRouteConfiguration()
        saving.openPlaceSearch(RouteEndpoint.DESTINATION)
        saving.updatePlaceSearchQuery("Duomo di Milano")
        val session = requireNotNull(saving.uiState.value.destinationSearchSessionId)
        val revision = saving.uiState.value.destinationSearchRevision + 1
        repository.destinationSuggestionsResult =
            Result.success(DestinationSuggestions(session, revision, listOf(suggestion)))
        repository.resolvedDestinationResult =
            Result.success(resolved.copy(sessionId = session, revision = revision))
        saving.searchDestinations()
        saving.selectDestinationSuggestion(suggestion)
        saving.openFavoritePlaces(RouteEndpoint.DESTINATION)
        saving.updateFavoritePlaceName("Duomo")
        saving.saveFavoritePlace()
        val saved = favorites.load().single()
        assertEquals("place-a", saved.providerLocation?.placeId)
        assertFalse(saved.originUnverified)

        val later = planner(now.plus(java.time.Duration.ofDays(30)))
        later.openRouteConfiguration()
        later.openFavoritePlaces(RouteEndpoint.DESTINATION)
        later.selectFavoritePlace(saved.id)
        assertEquals(FAVORITE_WITHOUT_LOCATION, later.uiState.value.favoritePlaceMessage)
        assertEquals(PlannerStage.FAVORITE_PLACES, later.uiState.value.stage)

        repository.locatedPlace = "place-b" to moved
        later.selectFavoritePlace(saved.id)
        assertEquals(PlannerStage.CONFIGURE_ROUTE, later.uiState.value.stage)
        assertEquals("45.465000", later.uiState.value.destinationLatitudeInput)
        assertEquals(moved, favorites.load().single().location)
        assertEquals("place-b", favorites.load().single().providerLocation?.placeId)
    }

    @Test
    fun olderFavoriteAsksItsOriginOnceAndForgetsOnlySearchedCoordinates() = runTest {
        val home = FavoritePlace("home", "Casa", Coordinate(45.4, 10.9), originUnverified = true)
        for (fromSearch in listOf(false, true)) {
            val favorites = InMemoryFavoritePlaceRepository(listOf(home))
            val viewModel = RoutePlannerViewModel(
                routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
                favoritePlaceRepository = favorites,
                startInFollowMode = true,
            )
            viewModel.openRouteConfiguration()
            viewModel.openFavoritePlaces(RouteEndpoint.DESTINATION)
            viewModel.selectFavoritePlace("home")
            assertEquals(home, viewModel.uiState.value.favoriteOriginQuestion)

            viewModel.answerFavoriteOrigin(fromSearch)

            assertNull(viewModel.uiState.value.favoriteOriginQuestion)
            assertFalse(favorites.load().single().originUnverified)
            assertEquals(home.location.takeUnless { fromSearch }, favorites.load().single().location)
            assertEquals(
                if (fromSearch) PlannerStage.FAVORITE_PLACES else PlannerStage.CONFIGURE_ROUTE,
                viewModel.uiState.value.stage,
            )
        }
    }

    @Test
    fun favoriteRepositorySurvivesPlannerRecreation() = runTest {
        val favoriteRepository = InMemoryFavoritePlaceRepository(
            listOf(FavoritePlace("home", "Casa", Coordinate(45.4384, 10.9916))),
        )
        val first = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
            favoritePlaceRepository = favoriteRepository,
        )
        val recreated = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
            favoritePlaceRepository = favoriteRepository,
        )

        assertEquals(first.uiState.value.favoritePlaces, recreated.uiState.value.favoritePlaces)
        assertEquals("Casa", recreated.uiState.value.favoritePlaces.single().name)
    }

    @Test
    fun favoriteIntermediateStopUsesExistingPreviewAndExplicitConfirmation() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0)
        val stop = Coordinate(45.45, 10.99)
        val via = RouteWithIntermediateStop(
            stop = stop,
            distanceMeters = 110_000.0,
            durationSeconds = 4_000.0,
            legs = listOf(
                sampleRoute(origin = direct.origin, destination = stop),
                sampleRoute(origin = stop, destination = direct.destination),
            ),
            provider = "valhalla",
            navigation = direct.navigation,
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            intermediateRouteResult = Result.success(via),
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            favoritePlaceRepository = InMemoryFavoritePlaceRepository(
                listOf(FavoritePlace("pharmacy", "Farmacia", stop)),
            ),
        )

        viewModel.addIntermediateStop()
        viewModel.openFavoritePlaces(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.selectFavoritePlace("pharmacy")

        assertEquals(PlannerStage.INTERMEDIATE_STOP_PREVIEW, viewModel.uiState.value.stage)
        assertEquals(listOf(stop), repository.lastIntermediateStops)
        assertTrue(viewModel.uiState.value.plannedIntermediateStops.isEmpty())
        viewModel.chooseIntermediateStop()
        assertEquals(listOf(stop), viewModel.uiState.value.plannedIntermediateStops.map { it.location })
        assertEquals("Farmacia", viewModel.uiState.value.plannedIntermediateStops.single().privateDisplayName)
        assertEquals(direct.destination, viewModel.uiState.value.baseRoute?.destination)
    }

    @Test
    fun intermediateStopSearchUsesDedicatedAlongRouteIntent() = runTest {
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute(distanceMeters = 100_000.0)),
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
        )
        viewModel.openRouteConfiguration()
        viewModel.addIntermediateStop()
        viewModel.openPlaceSearch(RouteEndpoint.INTERMEDIATE_STOP)
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        val route = requireNotNull(viewModel.uiState.value.baseRoute)
        repository.alongRouteSearchResult = Result.success(
            AlongRouteSearchResults(
                sessionId = session,
                revision = 2,
                routeId = route.navigation.routeId,
                routeRevision = alongRouteRevision(
                    route.navigation.routeId,
                    listOf(AlongRouteLeg(Polyline6Encoder.encode(route.geometry))),
                ),
                routeFingerprint = "a".repeat(64),
                mode = "route_biased",
                limitation = "provider bias",
                nextPageCursor = null,
                results = emptyList(),
            ),
        )

        viewModel.updatePlaceSearchQuery("farmacia")
        viewModel.searchDestinations()

        val context = requireNotNull(
            requireNotNull(repository.lastAlongRouteSearchRequest).route,
        )
        assertEquals(route.navigation.routeId, context.routeId)
        assertEquals(route.origin, context.origin)
        assertEquals(route.destination, context.finalDestination)
        assertEquals(1, context.legs.size)
        assertEquals(route.durationSeconds, context.baselineDurationSeconds)
        assertEquals(route.durationSeconds, context.currentDurationSeconds)
        assertEquals(
            viewModel.uiState.value.intermediateStopMaximumAddedMinutesInput
                .replace(',', '.')
                .toDouble() * 60.0,
            requireNotNull(context.maximumTotalAddedDurationSeconds),
            0.001,
        )
        assertEquals(0, repository.destinationSuggestCalls)
    }

    @Test
    fun intermediateStopSearchWithoutRouteDoesNotCallAnyProvider() = runTest {
        val repository = FakeRoutingRepository(
            baseResult = Result.failure(AssertionError("route was not expected")),
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.openPlaceSearch(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updatePlaceSearchQuery("farmacia")
        viewModel.searchDestinations()

        assertEquals("Calcola prima un percorso.", viewModel.uiState.value.message)
        assertEquals(0, repository.alongRouteSearchCalls)
        assertEquals(0, repository.destinationSuggestCalls)
    }

    @Test
    fun searchedIntermediateStopIsPreviewedOnMapBeforeExplicitChoice() =
        addAlongRouteStop(ownName = "", expectedName = "Tappa intermedia")

    @Test
    fun intermediateStopKeepsTheNameChosenByTheUser() =
        addAlongRouteStop(ownName = " Officina ", expectedName = "Officina")

    private fun addAlongRouteStop(ownName: String, expectedName: String) = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0)
        val suggestion = destinationSuggestion()
        val resolved = resolvedDestination(suggestion)
        val stop = resolved.navigationTarget.location
        val via = RouteWithIntermediateStop(
            stop = stop,
            distanceMeters = 112_000.0,
            durationSeconds = 4_200.0,
            legs = listOf(
                sampleRoute(
                    origin = direct.origin,
                    destination = stop,
                    distanceMeters = 38_000.0,
                    durationSeconds = 1_400.0,
                ),
                sampleRoute(
                    origin = stop,
                    destination = direct.destination,
                    distanceMeters = 74_000.0,
                    durationSeconds = 2_800.0,
                ),
            ),
            provider = "valhalla",
            navigation = direct.navigation.copy(
                routeId = "route_cccccccccccccccccccccccccccccccc",
                drivingDurationSeconds = 4_200.0,
                remainingDrivingDurationSeconds = 4_200.0,
                totalTripDurationSeconds = 4_200.0,
            ),
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            intermediateRouteResult = Result.success(via),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()
        viewModel.addIntermediateStop()
        viewModel.openPlaceSearch(RouteEndpoint.INTERMEDIATE_STOP)
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        val routeRevision = alongRouteRevision(
            direct.navigation.routeId,
            listOf(AlongRouteLeg(Polyline6Encoder.encode(direct.geometry))),
        )
        repository.alongRouteSearchResult = Result.success(
            AlongRouteSearchResults(
                session, 2, direct.navigation.routeId, routeRevision, "b".repeat(64),
                "route_biased", "provider bias", null, listOf(suggestion),
            ),
        )
        repository.alongRouteResolvedResult = Result.success(
            resolved.copy(sessionId = session, revision = 2),
        )
        viewModel.updatePlaceSearchQuery("Duomo di Milano")
        viewModel.searchDestinations()

        viewModel.selectDestinationSuggestion(suggestion)

        val preview = viewModel.uiState.value
        assertEquals(PlannerStage.INTERMEDIATE_STOP_PREVIEW, preview.stage)
        assertEquals(via.asMultiple(), preview.pendingIntermediateStopsRoute)
        assertEquals("Non selezionata", preview.intermediateStopDisplayName)
        assertTrue(preview.destinationSuggestions.isEmpty())

        if (ownName.isNotEmpty()) viewModel.updateIntermediateStopName(ownName)
        viewModel.chooseIntermediateStop()

        val chosen = viewModel.uiState.value
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, chosen.stage)
        assertEquals(listOf(stop), chosen.plannedIntermediateStops.map { it.location })
        // Google names must not reach the map: the stop is neutral unless the user names it.
        assertEquals(expectedName, chosen.plannedIntermediateStops.single().privateDisplayName)
        assertEquals(via.asMultiple(), chosen.intermediateStopsRoute)
        assertEquals(direct, chosen.baseRoute)
        assertFalse(chosen.routeInputsDirty)
        assertNull(chosen.pendingIntermediateStopsRoute)
    }

    @Test
    fun mapSelectedStopIgnoresAddedDrivingTimeLimitAndOpensPreview() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val stop = Coordinate(45.0, 10.0)
        val via = RouteWithIntermediateStop(
            stop = stop,
            distanceMeters = 140_000.0,
            durationSeconds = 5_000.0,
            legs = listOf(
                sampleRoute(
                    origin = direct.origin,
                    destination = stop,
                    distanceMeters = 70_000.0,
                ),
                sampleRoute(
                    origin = stop,
                    destination = direct.destination,
                    distanceMeters = 70_000.0,
                ),
            ),
            provider = "valhalla",
            navigation = direct.navigation.copy(
                routeId = "route_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                drivingDurationSeconds = 5_000.0,
                remainingDrivingDurationSeconds = 5_000.0,
                totalTripDurationSeconds = 5_000.0,
            ),
        )
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(
                baseResult = Result.success(direct),
                intermediateRouteResult = Result.success(via),
            ),
        )
        viewModel.openRouteConfiguration()
        viewModel.addIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(stop)
        viewModel.confirmMapPointPicker()

        val preview = viewModel.uiState.value
        assertEquals(PlannerStage.INTERMEDIATE_STOP_PREVIEW, preview.stage)
        assertNull(preview.intermediateStopsRoute)
        assertTrue(preview.plannedIntermediateStops.isEmpty())
        assertEquals(via.asMultiple(), preview.pendingIntermediateStopsRoute)
        assertNull(preview.message)
    }

    @Test
    fun multipleIntermediateStopsCanBeReorderedBeforeTheCommonSummary() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0)
        val first = Coordinate(45.1, 10.1)
        val second = Coordinate(45.2, 10.2)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = 110_000.0 + stops.size * 1_000.0,
                    durationSeconds = 4_000.0 + stops.size * 60.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin = origin, destination = destination)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation,
                )
            },
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.addIntermediateStop()

        listOf(first, second).forEach { coordinate ->
            viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
            viewModel.updateMapPickerCoordinate(coordinate)
            viewModel.confirmMapPointPicker()
            viewModel.chooseIntermediateStop()
        }
        viewModel.moveIntermediateStop(1, 0)
        viewModel.calculateIntermediateStopsRoute()

        assertEquals(listOf(second, first), repository.lastIntermediateStops)
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
        assertEquals(
            listOf(second, first),
            viewModel.navigationState.value.route?.intermediateStops?.map { it.location },
        )
    }

    @Test
    fun explicitEditReplacesOnlyTheSelectedStopAndNewAddModeNeverReusesIt() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0)
        val first = Coordinate(45.1, 10.1)
        val second = Coordinate(45.2, 10.2)
        val replacement = Coordinate(45.15, 10.15)
        val third = Coordinate(45.3, 10.3)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = 100_000.0 + stops.size * 1_000.0,
                    durationSeconds = 3_600.0 + stops.size * 60.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin = origin, destination = destination)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation,
                )
            },
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.addIntermediateStop()

        for (coordinate in listOf(first, second)) {
            viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
            viewModel.updateMapPickerCoordinate(coordinate)
            viewModel.confirmMapPointPicker()
            viewModel.chooseIntermediateStop()
        }
        val firstId = viewModel.uiState.value.plannedIntermediateStops.first().id

        viewModel.editIntermediateStop(firstId)
        assertEquals(firstId, viewModel.uiState.value.editingIntermediateStopId)
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(replacement)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()

        assertEquals(
            listOf(replacement, second),
            viewModel.uiState.value.plannedIntermediateStops.map { it.location },
        )
        assertEquals(firstId, viewModel.uiState.value.plannedIntermediateStops.first().id)

        viewModel.editIntermediateStop(firstId)
        viewModel.beginAddingIntermediateStop()
        assertNull(viewModel.uiState.value.editingIntermediateStopId)
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(third)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()

        assertEquals(
            listOf(replacement, second, third),
            viewModel.uiState.value.plannedIntermediateStops.map { it.location },
        )
    }

    @Test
    fun alongRouteSelectionIsInsertedInTheBackendEvaluatedLeg() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val existing = Coordinate(45.2, 10.2)
        val searched = Coordinate(45.1, 10.1)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = 100_000.0 + stops.size * 1_000.0,
                    durationSeconds = 3_600.0 + stops.size * 60.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin = origin, destination = destination)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation,
                )
            },
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
        )
        viewModel.addIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(existing)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()

        viewModel.openPlaceSearch(RouteEndpoint.INTERMEDIATE_STOP)
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        val routed = requireNotNull(viewModel.uiState.value.intermediateStopsRoute)
        val legs = routed.legs.map { AlongRouteLeg(Polyline6Encoder.encode(it.geometry)) }
        val suggestion = destinationSuggestion().copy(insertionLegIndex = 0)
        repository.alongRouteSearchResult = Result.success(
            AlongRouteSearchResults(
                sessionId = session,
                revision = 2,
                routeId = routed.navigation.routeId,
                routeRevision = alongRouteRevision(routed.navigation.routeId, legs),
                routeFingerprint = "d".repeat(64),
                mode = "route_time_filtered",
                limitation = "time filtered",
                nextPageCursor = null,
                results = listOf(suggestion),
            ),
        )
        val resolved = resolvedDestination(suggestion).let { value ->
            value.copy(
                sessionId = session,
                revision = 2,
                selection = value.selection.copy(location = searched),
                navigationTarget = NavigationTarget(
                    searched,
                    suggestion.providerRef,
                    "Punto selezionato",
                ),
            )
        }
        repository.alongRouteResolvedResult = Result.success(resolved)

        viewModel.updatePlaceSearchQuery("farmacia")
        viewModel.searchDestinations()
        viewModel.selectDestinationSuggestion(suggestion)
        viewModel.chooseIntermediateStop()

        assertEquals(
            listOf(searched, existing),
            viewModel.uiState.value.plannedIntermediateStops.map { it.location },
        )
        assertEquals(listOf(searched, existing), repository.lastIntermediateStops)
    }

    @Test
    fun manualCngStopCoexistsWithOrdinaryStopsAndKeepsItsDwellTime() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val ordinary = Coordinate(45.1, 10.1)
        val selected = sampleSelectedRoute()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            rankedResult = Result.success(sampleRankedStations()),
            selectedRouteResult = Result.success(selected),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = 101_000.0,
                    durationSeconds = 3_660.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin, destination, 1_000.0, 60.0)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation.copy(
                        drivingDurationSeconds = 3_660.0,
                        remainingDrivingDurationSeconds = 3_660.0,
                        totalTripDurationSeconds = 3_660.0,
                    ),
                )
            },
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.addIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(ordinary)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()

        viewModel.addCngIntermediateStop()
        viewModel.searchCngStations()
        viewModel.selectStation(sampleRankedStations().candidates.single())

        val stops = viewModel.uiState.value.plannedIntermediateStops
        assertEquals(2, stops.size)
        assertFalse(stops.first().isCng)
        assertTrue(stops.last().isCng)
        assertEquals(selected.selectedStop.dwellTimeSeconds, stops.last().cngStop?.dwellTimeSeconds)
        assertEquals(listOf(ordinary, selected.selectedStop.location), repository.lastIntermediateStops)

        val cngId = stops.last().id
        val additional = Coordinate(45.3, 10.3)
        viewModel.editIntermediateStop(cngId)
        viewModel.beginAddingIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(additional)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()

        val afterAdd = viewModel.uiState.value.plannedIntermediateStops
        assertEquals(3, afterAdd.size)
        assertEquals(cngId, afterAdd[1].id)
        assertTrue(afterAdd[1].isCng)
        assertEquals(additional, afterAdd[2].location)

        viewModel.calculateIntermediateStopsRoute()
        assertEquals(1, viewModel.navigationState.value.route?.fuelStops?.size)
        assertEquals(2, viewModel.navigationState.value.route?.intermediateStops?.size)
    }

    @Test
    fun cngPlanModeSendsTheRoutedManualStopsToPredictivePlanning() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val stop = Coordinate(45.1, 10.1)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            predictiveResult = Result.success(
                samplePredictiveSuggestion(PredictiveSuggestionState.NOT_NEEDED),
            ),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = 105_000.0,
                    durationSeconds = 3_900.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin, destination, 1_000.0, 60.0)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation.copy(
                        drivingDurationSeconds = 3_900.0,
                        remainingDrivingDurationSeconds = 3_900.0,
                        totalTripDurationSeconds = 3_900.0,
                    ),
                )
            },
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.addIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(stop)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()
        viewModel.navigateBack()
        viewModel.openPredictiveRange()
        viewModel.updateEstimatedRemainingRange("120")
        viewModel.addIntermediateStopForCngPlan()

        assertEquals(IntermediateStopsMode.CNG_PLAN, viewModel.uiState.value.intermediateStopsMode)
        viewModel.calculateIntermediateStopsRoute()

        assertEquals(listOf(stop), repository.lastPlanningIntermediateStops)
        assertEquals(PlannerStage.PREDICTIVE_STATUS, viewModel.uiState.value.stage)
    }

    @Test
    fun cngPlanInitializesStopTimeBudgetBeforeMapOrAlongRouteSelection() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val stop = Coordinate(45.1, 10.1)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = 101_000.0,
                    durationSeconds = 3_660.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin, destination, 1_000.0, 60.0)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation,
                )
            },
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openPredictiveRange()

        viewModel.addIntermediateStopForCngPlan()

        assertEquals("20,0", viewModel.uiState.value.intermediateStopMaximumAddedMinutesInput)
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(stop)
        viewModel.confirmMapPointPicker()

        assertEquals(PlannerStage.INTERMEDIATE_STOP_PREVIEW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.message)
        assertEquals(listOf(stop), repository.lastIntermediateStops)
    }

    @Test
    fun predictiveFuelStopsUseServerLegOrderAroundManualStops() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val manual = Coordinate(45.1, 10.1)
        val originalSuggestion = samplePredictiveSuggestion(PredictiveSuggestionState.SUGGESTED)
        val orderedSuggestion = originalSuggestion.copy(
            itinerary = requireNotNull(originalSuggestion.itinerary).let { itinerary ->
                itinerary.copy(
                    stops = itinerary.stops.map { it.copy(insertionLegIndex = 0) },
                )
            },
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            predictiveResult = Result.success(orderedSuggestion),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = stops.size * 1_000.0 + 1_000.0,
                    durationSeconds = stops.size * 60.0 + 60.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin, destination, 1_000.0, 60.0)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation,
                )
            },
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.addIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(manual)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()
        viewModel.navigateBack()
        viewModel.openPredictiveRange()
        viewModel.updateEstimatedRemainingRange("120")

        viewModel.evaluatePredictiveRange()
        viewModel.acceptPredictiveItinerary()

        val fuel = requireNotNull(orderedSuggestion.itinerary).stops.single().station.location
        assertEquals(listOf(fuel, manual), repository.lastIntermediateStops)
        assertNull(repository.lastItineraryStationIds)
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
        assertEquals(
            listOf(true, false),
            viewModel.uiState.value.plannedIntermediateStops.map { it.isCng },
        )

        viewModel.navigateBack()

        assertEquals(PlannerStage.PREDICTIVE_ITINERARY, viewModel.uiState.value.stage)
        assertEquals(listOf(manual), viewModel.uiState.value.plannedIntermediateStops.map {
            it.location
        })
    }

    @Test
    fun recalculatingPredictivePlanReplacesGeneratedCngStops() = runTest {
        val direct = sampleRoute(distanceMeters = 100_000.0, durationSeconds = 3_600.0)
        val manual = Coordinate(45.1, 10.1)
        val originalSuggestion = samplePredictiveSuggestion(PredictiveSuggestionState.SUGGESTED)
        val firstSuggestion = originalSuggestion.copy(
            itinerary = requireNotNull(originalSuggestion.itinerary).let { itinerary ->
                itinerary.copy(stops = itinerary.stops.map { it.copy(insertionLegIndex = 0) })
            },
        )
        val replacementLocation = Coordinate(44.9, 10.4)
        val replacementSuggestion = firstSuggestion.copy(
            candidates = firstSuggestion.candidates.map { candidate ->
                candidate.copy(
                    station = candidate.station.copy(
                        mimitStationId = "replacement-cng",
                        name = "Rifornimento sostitutivo",
                        location = replacementLocation,
                    ),
                )
            },
            itinerary = requireNotNull(firstSuggestion.itinerary).let { itinerary ->
                itinerary.copy(
                    stops = itinerary.stops.map { stop ->
                        stop.copy(
                            station = stop.station.copy(
                                mimitStationId = "replacement-cng",
                                name = "Rifornimento sostitutivo",
                                location = replacementLocation,
                            ),
                        )
                    },
                )
            },
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            predictiveResult = Result.success(firstSuggestion),
            multipleIntermediateRouteFactory = { stops ->
                val points = listOf(direct.origin) + stops + direct.destination
                RouteWithIntermediateStops(
                    stops = stops,
                    distanceMeters = stops.size * 1_000.0 + 1_000.0,
                    durationSeconds = stops.size * 60.0 + 60.0,
                    legs = points.zipWithNext().map { (origin, destination) ->
                        sampleRoute(origin, destination, 1_000.0, 60.0)
                    },
                    provider = "valhalla",
                    navigation = direct.navigation,
                )
            },
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openPredictiveRange()
        viewModel.updateEstimatedRemainingRange("120")
        viewModel.addIntermediateStopForCngPlan()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(manual)
        viewModel.confirmMapPointPicker()
        viewModel.chooseIntermediateStop()
        viewModel.calculateIntermediateStopsRoute()
        viewModel.acceptPredictiveItinerary()

        assertEquals(
            listOf("43690"),
            viewModel.uiState.value.plannedIntermediateStops.mapNotNull {
                it.cngStop?.mimitStationId
            },
        )

        repository.predictiveResult = Result.success(replacementSuggestion)
        viewModel.openPredictiveRange()
        viewModel.evaluatePredictiveRange()
        viewModel.acceptPredictiveItinerary()

        assertEquals(listOf(manual), repository.lastPlanningIntermediateStops)
        assertEquals(listOf(replacementLocation, manual), repository.lastIntermediateStops)
        assertEquals(
            listOf("replacement-cng"),
            viewModel.uiState.value.plannedIntermediateStops.mapNotNull {
                it.cngStop?.mimitStationId
            },
        )
        assertEquals(2, viewModel.uiState.value.plannedIntermediateStops.size)
    }

    @Test
    fun backCancelsMapStopRecalculationWithoutDiscardingTheExistingTrip() = runTest {
        val direct = sampleRoute(distanceMeters = 20_000.0, durationSeconds = 1_200.0)
        val stop = Coordinate(45.1, 10.1)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            intermediateRouteResult = Result.success(
                RouteWithIntermediateStop(
                    stop = stop,
                    distanceMeters = 21_000.0,
                    durationSeconds = 1_260.0,
                    legs = listOf(
                        sampleRoute(origin = direct.origin, destination = stop),
                        sampleRoute(origin = stop, destination = direct.destination),
                    ),
                    provider = "valhalla",
                    navigation = direct.navigation,
                ),
            ),
            intermediateRouteDelayMillis = 60_000L,
        )
        val viewModel = RoutePlannerViewModel(repository)
        runCurrent()
        viewModel.addIntermediateStop()
        viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
        viewModel.updateMapPickerCoordinate(stop)
        viewModel.confirmMapPointPicker()
        runCurrent()

        assertEquals(PlannerStage.MAP_POINT_PICKER, viewModel.uiState.value.stage)
        assertEquals(PlannerOperation.INTERMEDIATE_STOP_ROUTE, viewModel.uiState.value.operation)

        viewModel.navigateBack()
        val restored = viewModel.uiState.value
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, restored.stage)
        assertNull(restored.operation)
        assertEquals(direct, restored.baseRoute)
        assertTrue(restored.plannedIntermediateStops.isEmpty())
    }

    @Test
    fun emptyTripEndpointsDoNotSubmitOrShowAValidationError() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )

        viewModel.openRouteConfiguration()
        viewModel.applyRouteInputs()

        assertEquals(0, repository.previewCalls)
        assertNull(viewModel.uiState.value.message)
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
    }

    @Test
    fun backingOutOfANewTripReturnsToRouteFreeFollow() = runTest {
        val viewModel = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )

        viewModel.openRouteConfiguration()
        viewModel.navigateBack()

        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.baseRoute)
    }

    @Test
    fun terminatingNavigationReturnsToRouteFreeFollow() = runTest {
        val viewModel = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )
        viewModel.openNavigationPreview()
        viewModel.startNavigation()

        viewModel.stopNavigation()

        assertEquals(PlannerStage.FOLLOW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.baseRoute)
        assertEquals(NavigationPhase.IDLE, viewModel.navigationState.value.phase)
        assertNull(viewModel.navigationState.value.route)
    }

    @Test
    fun defaultUiStateIsRouteFreeAndHasNoPreselectedEndpoints() {
        val state = RoutePlannerUiState()

        assertEquals(PlannerStage.FOLLOW, state.stage)
        assertNull(state.operation)
        assertEquals("", state.originLatitudeInput)
        assertEquals("", state.destinationLatitudeInput)
        assertEquals("Non selezionata", state.originDisplayName)
        assertEquals("Non selezionata", state.destinationDisplayName)
    }

    @Test
    fun exposesLoadedBaseRouteAndOpensCngConfiguration() = runTest {
        val route = sampleRoute()
        val viewModel = RoutePlannerViewModel(FakeRoutingRepository(baseResult = Result.success(route)))

        assertEquals(route, viewModel.uiState.value.baseRoute)
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.operation)

        viewModel.openAddStop()

        assertEquals(PlannerStage.CONFIGURE_CNG, viewModel.uiState.value.stage)
        assertEquals("300", viewModel.uiState.value.effectiveRangeKmInput)
        assertEquals("10", viewModel.uiState.value.maximumDetourMinutesInput)
    }

    @Test
    fun startNavigationCreatesExplicitRoutePreviewSession() = runTest {
        val route = sampleRoute()
        val viewModel = RoutePlannerViewModel(FakeRoutingRepository(baseResult = Result.success(route)))

        viewModel.openNavigationPreview()

        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
        assertEquals(NavigationPhase.ROUTE_PREVIEW, viewModel.navigationState.value.phase)
        assertEquals(route.navigation.routeId, viewModel.navigationState.value.route?.routeId)

        viewModel.navigateBack()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertEquals(NavigationPhase.IDLE, viewModel.navigationState.value.phase)
    }

    @Test
    fun recreatedViewModelReattachesToApplicationNavigationSession() = runTest {
        val route = sampleRoute()
        val session = NavigationSession().apply {
            preview(route.toNavigationRoute())
            start()
        }
        val repository = FakeRoutingRepository(baseResult = Result.success(route))

        val recreated = RoutePlannerViewModel(
            routingRepository = repository,
            navigationSession = session,
        )

        assertEquals(PlannerStage.NAVIGATION_PREVIEW, recreated.uiState.value.stage)
        assertEquals(route.navigation.routeId, recreated.navigationState.value.route?.routeId)
        assertEquals(NavigationPhase.NAVIGATING, recreated.navigationState.value.phase)
        assertEquals(0, repository.previewCalls)
    }

    @Test
    fun addingStopDuringNavigationUsesCurrentOriginAndPreservesFutureStops() = runTest {
        val origin = Coordinate(45.4, 11.0)
        val ordinary = Coordinate(45.0, 10.7)
        val cng = SelectedCngStop(
            mimitStationId = "1001",
            name = "Metano futuro",
            municipality = "Parma",
            province = "PR",
            location = Coordinate(44.8, 10.5),
        )
        val destination = Coordinate(44.4, 10.0)
        val direct = sampleRoute(origin, destination, 100_000.0, 3_600.0)
        fun routed(stops: List<Coordinate>): RouteWithIntermediateStops {
            val points = listOf(origin) + stops + destination
            val legs = points.zipWithNext().map { (legOrigin, legDestination) ->
                sampleRoute(legOrigin, legDestination, 1_000.0, 60.0)
            }
            return RouteWithIntermediateStops(
                stops = stops,
                distanceMeters = legs.sumOf(RoutePreview::distanceMeters),
                durationSeconds = legs.sumOf(RoutePreview::durationSeconds),
                legs = legs,
                provider = "valhalla",
                navigation = direct.navigation,
            )
        }
        val activeRoute = routed(listOf(ordinary, cng.location)).toNavigationRoute(
            listOf(
                NavigationOrderedStop(label = "Modena"),
                NavigationOrderedStop(label = "Metano futuro", cngStop = cng),
            ),
        )
        val session = NavigationSession().apply {
            preview(activeRoute)
            start()
            updateLocation(
                NavigationLocation(
                    coordinate = origin,
                    accuracyMeters = 5.0,
                    speedMetersPerSecond = 10.0,
                    bearingDegrees = 180.0,
                    timestampEpochMillis = 1_000L,
                ),
            )
        }
        val repository = FakeRoutingRepository(
            baseResult = Result.success(direct),
            multipleIntermediateRouteFactory = ::routed,
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            navigationSession = session,
        )

        viewModel.openIntermediateStopsFromNavigation()

        val state = viewModel.uiState.value
        assertEquals(PlannerStage.INTERMEDIATE_STOPS, state.stage)
        assertEquals(NavigationPhase.ROUTE_PREVIEW, session.state.value.phase)
        assertEquals("Posizione attuale", state.originDisplayName)
        assertEquals(origin, repository.lastPreviewOrigin)
        assertEquals(listOf(ordinary, cng.location), repository.lastIntermediateStops)
        assertEquals(listOf("Modena", "Metano futuro"), state.plannedIntermediateStops.map {
            it.privateDisplayName
        })
        assertEquals(listOf(false, true), state.plannedIntermediateStops.map { it.isCng })
    }

    @Test
    fun mapsNetworkFailureToStableBaseRouteMessage() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(
                baseResult = Result.failure(RoutePreviewException(RoutePreviewFailure.NETWORK)),
            ),
        )

        assertEquals("Impossibile contattare il server Compass.", viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.baseRoute)
        assertEquals(PlannerStage.SERVER_CONNECTION, viewModel.uiState.value.stage)
    }

    @Test
    fun savesPersistentServerConnectionAndReturnsWithoutInventingAReroute() = runTest {
        val routing = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val connections = InMemoryServerConnectionRepository(
            ServerConnection.create(
                baseUrl = "https://old.example.it/",
                username = "old-user",
                password = "old-password",
            ),
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = routing,
            serverConnectionRepository = connections,
        )

        viewModel.openServerConnection()
        assertEquals(PlannerStage.SERVER_CONNECTION, viewModel.uiState.value.stage)
        assertEquals("https://old.example.it/", viewModel.uiState.value.serverBaseUrlInput)
        viewModel.updateServerBaseUrl("https://new.example.it/compass")
        viewModel.updateServerUsername("road-user")
        viewModel.updateServerPassword("road-password")
        viewModel.saveServerConnection()

        assertEquals("https://new.example.it/compass/", connections.load().baseUrl)
        assertEquals("road-user", connections.load().username)
        assertEquals("road-password", connections.load().password)
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertEquals(1, routing.previewCalls)
    }

    @Test
    fun refusesInsecureServerUntilHttpFallbackIsAccepted() = runTest {
        val connections = InMemoryServerConnectionRepository()
        val viewModel = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
            serverConnectionRepository = connections,
        )
        viewModel.openServerConnection()
        viewModel.updateServerBaseUrl("http://192.0.2.1:8000/")
        viewModel.updateServerUsername("road-user")
        viewModel.updateServerPassword("road-password")

        viewModel.saveServerConnection()

        assertEquals(PlannerStage.SERVER_CONNECTION, viewModel.uiState.value.stage)
        assertTrue(viewModel.uiState.value.message.orEmpty().contains("accettare esplicitamente"))
    }

    @Test
    fun editsRouteCoordinatesAndClearsRouteDependentState() = runTest {
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            rankedResult = Result.success(sampleRankedStations()),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openAddStop()
        viewModel.searchCngStations()
        assertEquals(PlannerStage.CNG_CANDIDATES, viewModel.uiState.value.stage)
        assertTrue(viewModel.uiState.value.rankedStations?.candidates?.isNotEmpty() == true)

        viewModel.openRouteConfiguration()
        viewModel.updateDestinationLongitude("200")
        viewModel.applyRouteInputs()

        assertEquals(1, repository.previewCalls)
        assertEquals(
            "Inserisci una longitudine valida per la destinazione, tra -180 e 180.",
            viewModel.uiState.value.message,
        )
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)

        val rome = Coordinate(latitude = 41.9028, longitude = 12.4964)
        val florence = Coordinate(latitude = 43.7696, longitude = 11.2558)
        viewModel.updateOriginLatitude("41.9028")
        viewModel.updateOriginLongitude("12.4964")
        viewModel.updateDestinationLatitude("43.7696")
        viewModel.updateDestinationLongitude("11.2558")
        viewModel.applyRouteInputs()

        assertEquals(2, repository.previewCalls)
        assertEquals(rome, repository.lastPreviewOrigin)
        assertEquals(florence, repository.lastPreviewDestination)
        assertEquals(rome, viewModel.uiState.value.activeOrigin)
        assertEquals(florence, viewModel.uiState.value.activeDestination)
        assertEquals(rome, viewModel.uiState.value.baseRoute?.origin)
        assertEquals(florence, viewModel.uiState.value.baseRoute?.destination)
        assertEquals("41.902800", viewModel.uiState.value.originLatitudeInput)
        assertEquals("11.255800", viewModel.uiState.value.destinationLongitudeInput)
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertFalse(viewModel.uiState.value.routeInputsDirty)
        assertNull(viewModel.uiState.value.rankedStations)
        assertNull(viewModel.uiState.value.selectedRoute)
        assertNull(viewModel.uiState.value.predictiveSuggestion)
    }

    @Test
    fun searchesAndResolvesGoogleDestinationWithoutRoutingByText() = runTest {
        val suggestion = destinationSuggestion()
        val resolved = resolvedDestination(suggestion)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            destinationSuggestionsResult = Result.success(
                DestinationSuggestions("9b6c53a0-3e77-4c73-92cb-1cbb2fbd67da", 1, listOf(suggestion)),
            ),
            resolvedDestinationResult = Result.success(resolved),
        )
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )

        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, listOf(suggestion)),
        )
        repository.resolvedDestinationResult = Result.success(
            resolved.copy(sessionId = session, revision = 2),
        )
        viewModel.updatePlaceSearchQuery("Duomo di Milano")
        viewModel.searchDestinations()

        assertEquals(listOf(suggestion), viewModel.uiState.value.destinationSuggestions)
        viewModel.selectDestinationSuggestion(suggestion)

        assertEquals(1, repository.destinationSuggestCalls)
        assertEquals(1, repository.destinationResolveCalls)
        assertEquals(0, repository.previewCalls)
        assertEquals("45.464100", viewModel.uiState.value.destinationLatitudeInput)
        assertEquals("9.191900", viewModel.uiState.value.destinationLongitudeInput)
        assertEquals(resolved.selection.formattedAddress, viewModel.uiState.value.destinationDisplayName)
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertTrue(viewModel.uiState.value.routeInputsDirty)
    }

    @Test
    fun placeWithoutANameIsLabelledWithTheWordsOfTheUser() = runTest {
        val suggestion = destinationSuggestion().copy(title = "", subtitle = null, addressPreview = null)
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, listOf(suggestion)),
        )
        val resolved = resolvedDestination(suggestion)
        repository.resolvedDestinationResult = Result.success(
            resolved.copy(
                sessionId = session,
                revision = 2,
                selection = resolved.selection.copy(formattedAddress = null),
            ),
        )
        viewModel.updatePlaceSearchQuery("Duomo di Milano ")
        viewModel.searchDestinations()

        viewModel.selectDestinationSuggestion(suggestion)

        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertEquals("Duomo di Milano", viewModel.uiState.value.destinationDisplayName)
        assertNull(viewModel.uiState.value.pendingResolvedDestination)
    }

    @Test
    fun duplicateTapDoesNotResolveSelectionTwice() = runTest {
        val suggestion = destinationSuggestion()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, listOf(suggestion)),
        )
        repository.resolvedDestinationResult = Result.success(
            resolvedDestination(suggestion).copy(sessionId = session, revision = 2),
        )
        viewModel.updatePlaceSearchQuery("Duomo di Milano")
        viewModel.searchDestinations()

        viewModel.selectDestinationSuggestion(suggestion)
        viewModel.selectDestinationSuggestion(suggestion)

        assertEquals(1, repository.destinationResolveCalls)
    }

    @Test
    fun ignoresSuggestionResponseForAnOlderRevision() = runTest {
        val suggestion = destinationSuggestion()
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 0, listOf(suggestion)),
        )

        viewModel.updatePlaceSearchQuery("Verona")
        viewModel.searchDestinations()

        assertTrue(viewModel.uiState.value.destinationSuggestions.isEmpty())
        assertNull(viewModel.uiState.value.message)
    }

    @Test
    fun searchWithoutGpsDoesNotInventABiasCoordinate() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, emptyList()),
        )

        viewModel.updatePlaceSearchQuery("Roma")
        viewModel.searchDestinations()

        assertNull(repository.lastDestinationSuggestRequest?.context?.location)
        assertNull(repository.lastDestinationSuggestRequest?.context?.biasRadiusMeters)
    }

    @Test
    fun genericPlaceSearchUsesTheRecentDeviceLocationAsItsOnlyBias() = runTest {
        val now = Instant.parse("2026-09-12T08:00:00Z")
        val verona = Coordinate(45.4384, 10.9916)
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            clock = Clock.fixed(now, ZoneOffset.UTC),
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.updateFollowLocation(
            NavigationLocation(
                coordinate = verona,
                accuracyMeters = 8.0,
                speedMetersPerSecond = 0.0,
                bearingDegrees = null,
                timestampEpochMillis = now.toEpochMilli(),
            ),
        )
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, emptyList()),
        )

        viewModel.updatePlaceSearchQuery("farmacia")
        viewModel.searchDestinations()

        assertEquals(verona, repository.lastDestinationSuggestRequest?.context?.location)
        assertEquals(
            25_000.0,
            requireNotNull(repository.lastDestinationSuggestRequest?.context?.biasRadiusMeters),
            0.0,
        )
    }

    @Test
    fun destinationSearchUsesTheSelectedOriginForBiasAndDistanceContext() = runTest {
        val sanGiovanniLupatoto = Coordinate(45.37913, 11.043577)
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.openRouteConfiguration()
        viewModel.openMapPointPicker(RouteEndpoint.ORIGIN)
        viewModel.updateMapPickerCoordinate(sanGiovanniLupatoto)
        viewModel.confirmMapPointPicker()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, emptyList()),
        )

        viewModel.updatePlaceSearchQuery("farmacia")
        viewModel.searchDestinations()

        assertEquals(
            sanGiovanniLupatoto,
            repository.lastDestinationSuggestRequest?.context?.location,
        )
        assertEquals(
            25_000.0,
            requireNotNull(repository.lastDestinationSuggestRequest?.context?.biasRadiusMeters),
            0.0,
        )
    }

    @Test
    fun settledCategorySearchUsesSelectedOriginWithoutExplicitSubmit() = runTest {
        val sanGiovanniLupatoto = Coordinate(45.37913, 11.043577)
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            serverConnectionRepository = configuredServerRepository(),
            startInFollowMode = true,
        )
        viewModel.openRouteConfiguration()
        viewModel.openMapPointPicker(RouteEndpoint.ORIGIN)
        viewModel.updateMapPickerCoordinate(sanGiovanniLupatoto)
        viewModel.confirmMapPointPicker()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 1, emptyList()),
        )

        viewModel.updatePlaceSearchQuery("farmacia")
        runCurrent()
        advanceTimeBy(800)
        runCurrent()

        val request = requireNotNull(repository.lastDestinationSuggestRequest)
        assertEquals(
            org.compass.cng.domain.model.DestinationSearchOperation.TEXT_SEARCH,
            request.operation,
        )
        assertEquals(sanGiovanniLupatoto, request.context.location)
        assertEquals(25_000.0, requireNotNull(request.context.biasRadiusMeters), 0.0)
    }

    @Test
    fun mapStagesReplaceGoogleAddressWithNeutralDestinationLabel() = runTest {
        val suggestion = destinationSuggestion()
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, listOf(suggestion)),
        )
        repository.resolvedDestinationResult = Result.success(
            resolvedDestination(suggestion).copy(sessionId = session, revision = 2),
        )
        viewModel.updateEffectiveRange("240")
        viewModel.updateReserveRange("35")
        viewModel.updateMaximumDetour("12")
        viewModel.updatePlaceSearchQuery("Duomo di Milano")
        viewModel.searchDestinations()
        viewModel.selectDestinationSuggestion(suggestion)
        assertEquals("Piazza del Duomo, Milano", viewModel.uiState.value.destinationDisplayName)

        viewModel.applyRouteInputs()
        viewModel.openNavigationPreview()

        assertEquals("Destinazione selezionata", viewModel.uiState.value.destinationDisplayName)
        assertEquals(resolvedDestination(suggestion).navigationTarget.location, repository.lastPreviewDestination)
        assertEquals("240", viewModel.uiState.value.effectiveRangeKmInput)
        assertEquals("35", viewModel.uiState.value.reserveRangeKmInput)
        assertEquals("12", viewModel.uiState.value.maximumDetourMinutesInput)
    }

    @Test
    fun currentDeviceLocationPrefillsVisibleOriginBeforeRouteCalculation() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        val current = Coordinate(45.5, 9.2)

        viewModel.currentLocationRequested()
        assertEquals(
            CurrentLocationAcquisitionStatus.ACQUIRING,
            viewModel.uiState.value.originCurrentLocationStatus,
        )
        assertNull(viewModel.uiState.value.message)
        viewModel.useCurrentLocationAsOrigin(current)

        assertEquals(1, repository.previewCalls)
        assertEquals(PlannerStage.CONFIGURE_ROUTE, viewModel.uiState.value.stage)
        assertEquals("45.500000", viewModel.uiState.value.originLatitudeInput)
        assertEquals("9.200000", viewModel.uiState.value.originLongitudeInput)
        assertEquals(RoutePlannerViewModel.INITIAL_ROUTE_ORIGIN, repository.lastPreviewOrigin)
        assertEquals("Posizione attuale", viewModel.uiState.value.originDisplayName)
        assertEquals(
            CurrentLocationAcquisitionStatus.SUCCESS,
            viewModel.uiState.value.originCurrentLocationStatus,
        )
        assertNull(viewModel.uiState.value.message)
        assertEquals(RoutePlannerViewModel.INITIAL_ROUTE_ORIGIN, viewModel.uiState.value.baseRoute?.origin)

        viewModel.applyRouteInputs()

        assertEquals(2, repository.previewCalls)
        assertEquals(current, repository.lastPreviewOrigin)
        assertEquals(current, viewModel.uiState.value.baseRoute?.origin)
        assertEquals("Posizione attuale", viewModel.uiState.value.originDisplayName)
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertFalse(viewModel.uiState.value.routeInputsDirty)
    }

    @Test
    fun mapPointReplacesCurrentLocationForEitherEndpoint() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )
        viewModel.openRouteConfiguration()

        listOf(RouteEndpoint.ORIGIN, RouteEndpoint.DESTINATION).forEach { endpoint ->
            viewModel.currentLocationRequested(endpoint)
            viewModel.useCurrentLocation(Coordinate(45.5, 9.2))
            viewModel.openMapPointPicker(endpoint)
            viewModel.updateMapPickerCoordinate(Coordinate(45.4, 11.0))
            viewModel.confirmMapPointPicker()
        }

        val state = viewModel.uiState.value
        assertEquals(RouteLocationMethod.COORDINATES, state.originLocationMethod)
        assertEquals(CurrentLocationAcquisitionStatus.IDLE, state.originCurrentLocationStatus)
        assertEquals(RouteLocationMethod.COORDINATES, state.destinationLocationMethod)
        assertEquals(CurrentLocationAcquisitionStatus.IDLE, state.destinationCurrentLocationStatus)
    }

    @Test
    fun resolvedSearchResultReplacesCurrentLocation() = runTest {
        val suggestion = destinationSuggestion()
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openRouteConfiguration()
        viewModel.currentLocationRequested(RouteEndpoint.DESTINATION)
        viewModel.useCurrentLocation(Coordinate(45.5, 9.2))
        viewModel.openDestinationSearch()
        val session = requireNotNull(viewModel.uiState.value.destinationSearchSessionId)
        repository.destinationSuggestionsResult = Result.success(
            DestinationSuggestions(session, 2, listOf(suggestion)),
        )
        repository.resolvedDestinationResult = Result.success(
            resolvedDestination(suggestion).copy(sessionId = session, revision = 2),
        )
        viewModel.updatePlaceSearchQuery("Duomo di Milano")
        viewModel.searchDestinations()
        viewModel.selectDestinationSuggestion(suggestion)

        val state = viewModel.uiState.value
        assertEquals(RouteLocationMethod.SEARCH, state.destinationLocationMethod)
        assertEquals(CurrentLocationAcquisitionStatus.IDLE, state.destinationCurrentLocationStatus)
    }

    @Test
    fun currentLocationFailureIsScopedToTheSelectedEndpointWithoutErrorMessage() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )
        viewModel.openRouteConfiguration()

        viewModel.currentLocationRequested(RouteEndpoint.DESTINATION)
        viewModel.currentLocationUnavailable()

        val state = viewModel.uiState.value
        assertEquals(
            CurrentLocationAcquisitionStatus.FAILURE,
            state.destinationCurrentLocationStatus,
        )
        assertEquals(
            CurrentLocationAcquisitionStatus.IDLE,
            state.originCurrentLocationStatus,
        )
        assertEquals(RouteLocationMethod.CURRENT_LOCATION, state.destinationLocationMethod)
        assertNull(state.message)
    }

    @Test
    fun explainsWhichNavigationPermissionIsMissing() = runTest {
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(baseResult = Result.success(sampleRoute())),
        )

        viewModel.navigationPermissionDenied(
            locationGranted = true,
            notificationsGranted = false,
        )

        assertEquals(
            "Autorizza le notifiche per mantenere visibile la navigazione in background.",
            viewModel.uiState.value.message,
        )
    }

    @Test
    fun validatesCngSearchInputsWithoutCallingRepository() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openAddStop()
        viewModel.updateMaximumDetour("999")

        viewModel.searchCngStations()

        assertEquals(0, repository.candidateCalls)
        assertEquals(
            "Inserisci un tempo massimo di deviazione tra 0 e 240 minuti.",
            viewModel.uiState.value.message,
        )
    }

    @Test
    fun predictiveConfigurationRequiresCallerEstimatedRemainingRange() = runTest {
        val repository = FakeRoutingRepository(baseResult = Result.success(sampleRoute()))
        val viewModel = RoutePlannerViewModel(repository)

        viewModel.openPredictiveRange()

        assertEquals(PlannerStage.CONFIGURE_PREDICTIVE, viewModel.uiState.value.stage)
        assertEquals("", viewModel.uiState.value.estimatedRemainingRangeKmInput)
        assertEquals("30", viewModel.uiState.value.reserveRangeKmInput)

        viewModel.evaluatePredictiveRange()

        assertEquals(0, repository.predictiveCalls)
        assertEquals(
            "Inserisci l'autonomia CNG residua stimata. Zero è ammesso.",
            viewModel.uiState.value.message,
        )
    }

    @Test
    fun lpgVehicleOverridesManualFuelAndEditDoesNotPersistTripRange() = runTest {
        val profiles = InMemoryVehicleProfileRepository()
        val manual = org.compass.cng.domain.preferences.InMemoryAppPreferencesRepository()
        val vm = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
            vehicleProfileRepository = profiles, appPreferencesRepository = manual,
        )
        val lpg = org.compass.cng.domain.fuel.FuelType.LPG
        val cng = org.compass.cng.domain.fuel.FuelType.CNG
        vm.editVehicleProfile(null)
        vm.updateVehicleProfileName("Sandero")
        vm.updateVehicleProfileFuel(lpg)
        vm.updateVehicleProfileCngRange("480")
        vm.updateVehicleProfileGasolineRange("0")
        assertTrue(vm.saveVehicleProfile())
        assertNull(profiles.load().selectedProfileId)
        val saved = profiles.load().profiles.single()
        vm.selectVehicleProfile(saved.id)
        assertEquals(lpg, vm.uiState.value.effectiveFuelType)
        assertEquals("480", vm.uiState.value.effectiveRangeKmInput)
        vm.updateEffectiveRange("420")
        assertEquals(480.0, profiles.load().profiles.single().effectiveCngRangeKm, 0.0)
        vm.clearVehicleProfileSelection()
        assertEquals(cng, vm.uiState.value.effectiveFuelType)
        assertEquals(RoutePlannerUiState.DEFAULT_EFFECTIVE_RANGE_KM, vm.uiState.value.effectiveRangeKmInput)
        vm.updateManualFuels(lpg.asPair())
        assertEquals("", vm.uiState.value.effectiveRangeKmInput)
        val recreated = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
            vehicleProfileRepository = profiles, appPreferencesRepository = manual,
        )
        assertEquals(lpg, recreated.uiState.value.effectiveFuelType)
        recreated.updateManualFuels(cng.asPair())
        recreated.selectVehicleProfile(saved.id)
        recreated.editVehicleProfile(saved)
        recreated.updateVehicleProfileName("Sandero GPL")
        assertTrue(recreated.saveVehicleProfile())
        assertEquals(saved.id, profiles.load().selectedProfileId)
        recreated.deleteVehicleProfile(saved.id)
        assertNull(profiles.load().selectedProfileId)
        assertEquals(cng, recreated.uiState.value.effectiveFuelType)
    }

    @Test
    fun activeFuelChangeKeepsOriginalRouteUntilSafeReplacementIsConfirmed() = runTest {
        val session = NavigationSession()
        val route = sampleSelectedRoute().toNavigationRoute()
        session.preview(route)
        session.start()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            predictiveResult = Result.success(samplePredictiveSuggestion(PredictiveSuggestionState.NOT_NEEDED)),
        )
        val vm = RoutePlannerViewModel(routingRepository = repository, navigationSession = session)
        val cng = org.compass.cng.domain.fuel.FuelType.CNG
        val lpg = org.compass.cng.domain.fuel.FuelType.LPG
        vm.updateManualFuels(lpg.asPair())
        assertEquals(lpg, vm.uiState.value.pendingActiveFuelChange?.fuelType)
        assertEquals(route, session.state.value.route)
        assertEquals(cng, vm.uiState.value.effectiveFuelType)
        vm.confirmActiveFuelChange("480", "10")
        advanceUntilIdle()
        assertEquals(route, session.state.value.route)
        assertEquals(cng, vm.uiState.value.effectiveFuelType)
        vm.confirmActiveFuelChange("480", "380")
        advanceUntilIdle()
        assertEquals(lpg, vm.uiState.value.effectiveFuelType)
        assertEquals(lpg, session.state.value.route?.fuelType)
        assertEquals(route.destination, session.state.value.route?.destination)
        assertTrue(requireNotNull(session.state.value.route).fuelStops.isEmpty())
    }

    @Test
    fun initialFuelSelectionDifferentiatesNewInstallAndUpgrade() {
        assertNull(migratedManualFuel(null, initialized = false, existingInstall = false))
        assertEquals(org.compass.cng.domain.fuel.FuelType.CNG,
            migratedManualFuel(null, initialized = false, existingInstall = true))
        assertNull(migratedManualFuel("", initialized = true, existingInstall = true))
        assertEquals(org.compass.cng.domain.fuel.FuelType.LPG,
            migratedManualFuel("lpg", initialized = true, existingInstall = true))
    }

    @Test
    fun selectedVehicleProfilePrefillsCngAndGasolinePolicyAcrossViewModels() = runTest {
        val profiles = InMemoryVehicleProfileRepository()
        val first = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
            vehicleProfileRepository = profiles,
        )
        first.openVehicleProfiles()
        first.updateVehicleProfileName("Panda Natural Power")
        first.updateVehicleProfileFuel(org.compass.cng.domain.fuel.FuelType.CNG)
        first.updateVehicleProfileCngRange("240")
        first.updateVehicleProfileCngReserve("25")
        first.updateVehicleProfileGasolineRange("520")
        first.updateVehicleProfileGasolineReserve("50")

        first.saveVehicleProfile(select = true)

        assertEquals("Panda Natural Power", first.uiState.value.vehicleProfiles.selectedProfile?.name)
        assertEquals("240", first.uiState.value.effectiveRangeKmInput)
        assertEquals("25", first.uiState.value.reserveRangeKmInput)
        assertEquals("520", first.uiState.value.effectiveGasolineRangeKmInput)
        assertEquals("50", first.uiState.value.gasolineReserveRangeKmInput)

        val recreated = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
            vehicleProfileRepository = profiles,
        )
        assertEquals("Panda Natural Power", recreated.uiState.value.vehicleProfiles.selectedProfile?.name)
        assertEquals("240", recreated.uiState.value.effectiveRangeKmInput)
        assertEquals("50", recreated.uiState.value.gasolineReserveRangeKmInput)
    }

    @Test
    fun extendedPlanningCanClearASelectedVehicleAndKeepEditableValues() = runTest {
        val profiles = InMemoryVehicleProfileRepository().apply {
            save(VehicleProfile("panda", "Panda", 240.0, 25.0, 520.0, 50.0))
            select("panda")
        }
        val viewModel = RoutePlannerViewModel(
            routingRepository = FakeRoutingRepository(Result.success(sampleRoute())),
            vehicleProfileRepository = profiles,
        )

        viewModel.openPredictiveRange()
        viewModel.clearVehicleProfileSelection()

        assertNull(viewModel.uiState.value.vehicleProfiles.selectedProfile)
        assertNull(profiles.load().selectedProfileId)
        assertEquals("240", viewModel.uiState.value.effectiveRangeKmInput)
        assertEquals("25", viewModel.uiState.value.reserveRangeKmInput)
        assertEquals("", viewModel.uiState.value.estimatedRemainingRangeKmInput)
        assertEquals("10", viewModel.uiState.value.maximumDetourMinutesInput)
    }

    @Test
    fun gasolineFallbackUsesProfileReserveAndStaysVisibleInNavigation() = runTest {
        val fallback = GasolineFallback(
            estimatedRemainingGasolineRangeKm = 220.0,
            reserveGasolineRangeKm = 30.0,
            usableGasolineRangeKm = 190.0,
            cngRangeUsedBeforeSwitchKm = 35.0,
            requiredGasolineRangeKm = 175.0,
            gasolineMarginAtDestinationKm = 15.0,
            strategy = "direct_after_cng_reserve",
        )
        val suggestion = samplePredictiveSuggestion(
            PredictiveSuggestionState.NO_COMPLETE_ITINERARY,
        ).copy(
            state = PredictiveSuggestionState.GASOLINE_FALLBACK,
            gasolineFallback = fallback,
        )
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            predictiveResult = Result.success(suggestion),
        )
        val profiles = InMemoryVehicleProfileRepository().apply {
            save(VehicleProfile("panda", "Panda", 300.0, 30.0, 500.0, 30.0))
            select("panda")
        }
        // Backends before 0.9.0 only know the direct gasoline check.
        val viewModel = RoutePlannerViewModel(
            routingRepository = repository,
            vehicleProfileRepository = profiles,
            backendSystemInfoRepository = systemInfo("0.8.0"),
        )
        runCurrent()
        viewModel.openPredictiveRange()
        viewModel.updateEstimatedRemainingRange("120")
        viewModel.updateEstimatedRemainingGasolineRange("220")

        viewModel.evaluatePredictiveRangeWithGasolineFallback()

        assertEquals(220.0, requireNotNull(repository.lastRemainingGasolineRangeKm), 0.0)
        assertEquals(30.0, requireNotNull(repository.lastGasolineReserveRangeKm), 0.0)
        assertEquals(PlannerStage.PREDICTIVE_STATUS, viewModel.uiState.value.stage)
        viewModel.openGasolineFallbackNavigation()
        assertEquals(fallback, viewModel.navigationState.value.route?.gasolineFallback)
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
    }

    @Test
    fun exposesOnlyReachablePredictiveSuggestionsAndRangeBasis() = runTest {
        val suggestion = samplePredictiveSuggestion(PredictiveSuggestionState.SUGGESTED)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            predictiveResult = Result.success(suggestion),
        )
        val clock = Clock.fixed(Instant.parse("2026-08-30T08:00:00Z"), ZoneOffset.ofHours(2))
        val viewModel = RoutePlannerViewModel(repository, clock = clock)
        viewModel.openPredictiveRange()
        viewModel.updateEffectiveRange("300")
        viewModel.updateEstimatedRemainingRange("120,5")
        viewModel.updateReserveRange("30")
        viewModel.updateMaximumDetour("10")

        viewModel.evaluatePredictiveRange()

        assertEquals(1, repository.predictiveCalls)
        assertEquals(120.5, repository.lastRemainingRangeKm, 0.0)
        assertEquals(30.0, repository.lastReserveRangeKm, 0.0)
        assertEquals("2026-08-30T10:00+02:00", repository.lastDepartureAt.toString())
        assertEquals(PlannerStage.PREDICTIVE_ITINERARY, viewModel.uiState.value.stage)
        assertEquals(CngWorkflowMode.PREDICTIVE, viewModel.uiState.value.workflowMode)
        assertEquals(sampleRoute().origin, repository.lastPredictiveOrigin)
        assertEquals(sampleRoute().destination, repository.lastPredictiveDestination)
        assertSame(suggestion, viewModel.uiState.value.predictiveSuggestion)
        assertNull(viewModel.uiState.value.rankedStations)
        assertEquals("43690", viewModel.uiState.value.predictiveSuggestion?.itinerary?.stops?.single()?.station?.mimitStationId)

        viewModel.navigateBack()
        assertEquals(PlannerStage.CONFIGURE_PREDICTIVE, viewModel.uiState.value.stage)
    }

    @Test
    fun calculatesCompleteThreeStopRouteForTheSixtyFiveKilometerEdgeCase() = runTest {
        val suggestion = sampleMultiStopPredictiveSuggestion()
        val routed = sampleMultiStopSelectedRoute()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            predictiveResult = Result.success(suggestion),
            selectedItineraryResult = Result.success(routed),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openPredictiveRange()
        viewModel.updateEffectiveRange("100")
        viewModel.updateEstimatedRemainingRange("65")
        viewModel.updateReserveRange("30")

        viewModel.evaluatePredictiveRange()
        assertEquals(PlannerStage.PREDICTIVE_ITINERARY, viewModel.uiState.value.stage)
        assertEquals(
            listOf("43690", "3473", "3618"),
            viewModel.uiState.value.predictiveSuggestion
                ?.itinerary
                ?.stops
                ?.map { it.station.mimitStationId },
        )

        viewModel.acceptPredictiveItinerary()

        assertEquals(listOf("43690", "3473", "3618"), repository.lastItineraryStationIds)
        assertEquals(100.0, repository.lastItineraryEffectiveRangeKm, 0.0)
        assertEquals(65.0, repository.lastRemainingRangeKm, 0.0)
        assertEquals(30.0, repository.lastReserveRangeKm, 0.0)
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
        assertEquals(NavigationPhase.ROUTE_PREVIEW, viewModel.navigationState.value.phase)
        assertEquals(routed.selectedStops.map { it.mimitStationId }, viewModel.uiState.value
            .selectedItineraryRoute?.selectedStops?.map { it.mimitStationId })
        assertEquals(
            suggestion.itinerary?.stops?.first()?.price,
            viewModel.uiState.value.selectedItineraryRoute?.selectedStops?.first()?.price,
        )
        assertNull(viewModel.uiState.value.selectedRoute)

        viewModel.navigateBack()
        assertEquals(PlannerStage.PREDICTIVE_ITINERARY, viewModel.uiState.value.stage)
    }

    @Test
    fun destinationReachableProducesExplicitNoSuggestionStatus() = runTest {
        val suggestion = samplePredictiveSuggestion(PredictiveSuggestionState.NOT_NEEDED)
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(
                baseResult = Result.success(sampleRoute()),
                predictiveResult = Result.success(suggestion),
            ),
        )
        viewModel.openPredictiveRange()
        viewModel.updateEstimatedRemainingRange("300")

        viewModel.evaluatePredictiveRange()

        assertEquals(PlannerStage.PREDICTIVE_STATUS, viewModel.uiState.value.stage)
        assertEquals(PredictiveSuggestionState.NOT_NEEDED, viewModel.uiState.value.predictiveSuggestion?.state)
        assertNull(viewModel.uiState.value.rankedStations)
    }

    @Test
    fun noReachableStationProducesSafetyStatusInsteadOfCandidates() = runTest {
        val suggestion = samplePredictiveSuggestion(PredictiveSuggestionState.NO_REACHABLE_STATION)
        val viewModel = RoutePlannerViewModel(
            FakeRoutingRepository(
                baseResult = Result.success(sampleRoute()),
                predictiveResult = Result.success(suggestion),
            ),
        )
        viewModel.openPredictiveRange()
        viewModel.updateEstimatedRemainingRange("40")

        viewModel.evaluatePredictiveRange()

        assertEquals(PlannerStage.PREDICTIVE_STATUS, viewModel.uiState.value.stage)
        assertEquals(
            PredictiveSuggestionState.NO_REACHABLE_STATION,
            viewModel.uiState.value.predictiveSuggestion?.state,
        )
        assertNull(viewModel.uiState.value.rankedStations)
    }

    @Test
    fun searchesRankedStationsWithDeviceDepartureOffset() = runTest {
        val ranked = sampleRankedStations()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            rankedResult = Result.success(ranked),
        )
        val clock = Clock.fixed(Instant.parse("2026-08-30T08:00:00Z"), ZoneOffset.ofHours(2))
        val viewModel = RoutePlannerViewModel(repository, clock = clock)
        viewModel.openAddStop()
        viewModel.updateEffectiveRange("350,5")
        viewModel.updateMaximumDetour("12.5")

        viewModel.searchCngStations()

        assertEquals(PlannerStage.CNG_CANDIDATES, viewModel.uiState.value.stage)
        assertSame(ranked, viewModel.uiState.value.rankedStations)
        assertEquals(350.5, repository.lastRangeKm, 0.0)
        assertEquals(12.5, repository.lastDetourMinutes, 0.0)
        assertEquals("2026-08-30T10:00+02:00", repository.lastDepartureAt.toString())
        assertEquals(sampleRoute().origin, repository.lastCandidateOrigin)
        assertEquals(sampleRoute().destination, repository.lastCandidateDestination)
    }

    @Test
    fun selectsOfficialStationIdAndExposesTwoLegRoute() = runTest {
        val ranked = sampleRankedStations()
        val selectedRoute = sampleSelectedRoute()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            rankedResult = Result.success(ranked),
            selectedRouteResult = Result.success(selectedRoute),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openAddStop()
        viewModel.searchCngStations()

        viewModel.selectStation(ranked.candidates.single())

        assertEquals("43690", repository.lastSelectedStationId)
        assertEquals(sampleRoute().origin, repository.lastSelectedOrigin)
        assertEquals(sampleRoute().destination, repository.lastSelectedDestination)
        assertEquals(PlannerStage.NAVIGATION_PREVIEW, viewModel.uiState.value.stage)
        assertEquals(NavigationPhase.ROUTE_PREVIEW, viewModel.navigationState.value.phase)
        assertEquals(selectedRoute.selectedStop.mimitStationId, viewModel.uiState.value
            .selectedRoute?.selectedStop?.mimitStationId)
        assertEquals(
            ranked.candidates.single().opening,
            viewModel.uiState.value.selectedRoute?.selectedStop?.opening,
        )
        assertEquals(
            ranked.candidates.single().price,
            viewModel.uiState.value.selectedRoute?.selectedStop?.price,
        )
        assertFalse(viewModel.uiState.value.isBusy)
    }

    @Test
    fun downstreamRequestsUseEditedRouteCoordinates() = runTest {
        val customOrigin = Coordinate(latitude = 41.9028, longitude = 12.4964)
        val customDestination = Coordinate(latitude = 43.7696, longitude = 11.2558)
        val ranked = sampleRankedStations()
        val suggestion = samplePredictiveSuggestion(PredictiveSuggestionState.SUGGESTED)
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            rankedResult = Result.success(ranked),
            selectedRouteResult = Result.success(sampleSelectedRoute()),
            predictiveResult = Result.success(suggestion),
            selectedItineraryResult = Result.success(sampleMultiStopSelectedRoute()),
        )
        val viewModel = RoutePlannerViewModel(repository)

        viewModel.openRouteConfiguration()
        viewModel.updateOriginLatitude("41.9028")
        viewModel.updateOriginLongitude("12.4964")
        viewModel.updateDestinationLatitude("43.7696")
        viewModel.updateDestinationLongitude("11.2558")
        viewModel.applyRouteInputs()

        viewModel.openAddStop()
        viewModel.searchCngStations()
        assertEquals(customOrigin, repository.lastCandidateOrigin)
        assertEquals(customDestination, repository.lastCandidateDestination)

        viewModel.selectStation(ranked.candidates.single())
        assertEquals(customOrigin, repository.lastSelectedOrigin)
        assertEquals(customDestination, repository.lastSelectedDestination)

        viewModel.removeCngStop()
        viewModel.openPredictiveRange()
        viewModel.updateEstimatedRemainingRange("120")
        viewModel.evaluatePredictiveRange()
        assertEquals(customOrigin, repository.lastPredictiveOrigin)
        assertEquals(customDestination, repository.lastPredictiveDestination)

        viewModel.acceptPredictiveItinerary()
        assertEquals(customOrigin, repository.lastItineraryOrigin)
        assertEquals(customDestination, repository.lastItineraryDestination)
    }

    @Test
    fun selectedStationFailureKeepsCandidateResultsRetryable() = runTest {
        val ranked = sampleRankedStations()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            rankedResult = Result.success(ranked),
            selectedRouteResult = Result.failure(
                RoutePreviewException(RoutePreviewFailure.STATION_UNAVAILABLE),
            ),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openAddStop()
        viewModel.searchCngStations()

        viewModel.selectStation(ranked.candidates.single())

        assertEquals(PlannerStage.CNG_CANDIDATES, viewModel.uiState.value.stage)
        assertEquals("La stazione selezionata non è raggiungibile.", viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.selectedRoute)
        assertNull(viewModel.uiState.value.pendingStation)
    }

    @Test
    fun backAndRemoveStopPreserveExplicitPlannerStages() = runTest {
        val ranked = sampleRankedStations()
        val repository = FakeRoutingRepository(
            baseResult = Result.success(sampleRoute()),
            rankedResult = Result.success(ranked),
            selectedRouteResult = Result.success(sampleSelectedRoute()),
        )
        val viewModel = RoutePlannerViewModel(repository)
        viewModel.openAddStop()
        viewModel.searchCngStations()
        viewModel.selectStation(ranked.candidates.single())

        viewModel.navigateBack()
        assertEquals(PlannerStage.CNG_CANDIDATES, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.selectedRoute)
        assertTrue(viewModel.uiState.value.rankedStations?.candidates?.isNotEmpty() == true)

        viewModel.removeCngStop()
        assertEquals(PlannerStage.PREVIEW, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.rankedStations)
    }

    private fun configuredServerRepository() = InMemoryServerConnectionRepository(
        ServerConnection.create(
            baseUrl = "https://compass.example.test/",
            username = "driver",
            password = "secret",
        ),
    )

    private fun destinationSuggestion() = DestinationSuggestion(
        id = "google_places_new:place-a",
        provider = "google_places_new",
        providerRef = "place-a",
        kind = DestinationKind.BUSINESS,
        title = "Duomo di Milano",
        subtitle = "Piazza del Duomo, Milano",
        addressPreview = "Piazza del Duomo, Milano",
        distanceMeters = 250,
        providerRank = 0,
        attribution = "Google Maps",
    )

    private fun resolvedDestination(suggestion: DestinationSuggestion) = ResolvedDestination(
        sessionId = "9b6c53a0-3e77-4c73-92cb-1cbb2fbd67da",
        revision = 1,
        selection = ResolvedDestinationSelection(
            provider = suggestion.provider,
            providerRef = suggestion.providerRef,
            formattedAddress = "Piazza del Duomo, Milano",
            addressComponents = emptyList(),
            normalizedAddress = NormalizedAddress(
                street = null,
                streetNumber = null,
                locality = "Milano",
                province = null,
                region = null,
                postalCode = null,
                country = "Italia",
            ),
            location = Coordinate(45.4641, 9.1919),
            kind = suggestion.kind,
            attribution = listOf("Google Maps"),
            fieldSources = mapOf(
                "formatted_address" to "google_places_new",
                "address_components" to "google_places_new",
                "location" to "google_places_new",
            ),
        ),
        navigationTarget = NavigationTarget(
            location = Coordinate(45.4641, 9.1919),
            providerRef = suggestion.providerRef,
            mapLabel = "Destinazione selezionata",
        ),
    )

    private class FakeRoutingRepository(
        private val baseResult: Result<RoutePreview>,
        private val rankedResult: Result<RankedCngStations> = Result.failure(
            AssertionError("rankedCngStations was not expected"),
        ),
        private val selectedRouteResult: Result<RouteWithCngStop> = Result.failure(
            AssertionError("routeWithCngStop was not expected"),
        ),
        var predictiveResult: Result<PredictiveCngSuggestion> = Result.failure(
            AssertionError("predictiveCngStations was not expected"),
        ),
        private val selectedItineraryResult: Result<RouteWithCngItinerary> = Result.failure(
            AssertionError("routeWithCngItinerary was not expected"),
        ),
        private val intermediateRouteResult: Result<RouteWithIntermediateStop> = Result.failure(
            AssertionError("routeWithIntermediateStop was not expected"),
        ),
        private val multipleIntermediateRouteFactory:
            ((List<Coordinate>) -> RouteWithIntermediateStops)? = null,
        private val intermediateRouteDelayMillis: Long = 0L,
        private val highwayExcludedPreviewDelayMillis: Long = 0L,
        private val placeSearchResult: Result<PlaceSearchResults> = Result.failure(
            AssertionError("searchPlaces was not expected"),
        ),
        var destinationSuggestionsResult: Result<DestinationSuggestions> = Result.failure(
            AssertionError("suggestDestinations was not expected"),
        ),
        var resolvedDestinationResult: Result<ResolvedDestination> = Result.failure(
            AssertionError("resolveDestination was not expected"),
        ),
        var alongRouteSearchResult: Result<AlongRouteSearchResults> = Result.failure(
            AssertionError("searchAlongRoute was not expected"),
        ),
        var alongRouteResolvedResult: Result<ResolvedDestination> = Result.failure(
            AssertionError("resolveAlongRoute was not expected"),
        ),
    ) : RoutingRepository {
        var supportsObjectives = true
        var previewCalls = 0
        var destinationSuggestCalls = 0
        var alongRouteSearchCalls = 0
        var destinationResolveCalls = 0
        var intermediateRouteCalls = 0
        var lastIntermediateStop: Coordinate? = null
        var lastIntermediateStops: List<Coordinate>? = null
        var lastPlanningIntermediateStops: List<Coordinate>? = null
        /** Fuel and range of each station search. */
        val rankedFuels = mutableListOf<Pair<org.compass.cng.domain.fuel.FuelType, Double?>>()
        var lastDestinationSuggestRequest: DestinationSuggestRequest? = null
        var lastAlongRouteSearchRequest: AlongRouteSearchRequest? = null
        var candidateCalls = 0
        var predictiveCalls = 0
        var lastRangeKm = 0.0
        var lastRemainingRangeKm = 0.0
        var lastReserveRangeKm = 0.0
        var lastDetourMinutes = 0.0
        var lastPreviewOrigin: Coordinate? = null
        var lastPreviewDestination: Coordinate? = null
        var lastCandidateOrigin: Coordinate? = null
        var lastCandidateDestination: Coordinate? = null
        var lastPredictiveOrigin: Coordinate? = null
        var lastPredictiveDestination: Coordinate? = null
        var lastSelectedOrigin: Coordinate? = null
        var lastSelectedDestination: Coordinate? = null
        var lastItineraryOrigin: Coordinate? = null
        var lastItineraryDestination: Coordinate? = null
        lateinit var lastDepartureAt: OffsetDateTime
        var lastSelectedStationId: String? = null
        var lastItineraryStationIds: List<String>? = null
        var lastItineraryEffectiveRangeKm = 0.0
        var lastRemainingGasolineRangeKm: Double? = null
        var lastGasolineReserveRangeKm: Double? = null
        var lastAllowHighways: Boolean? = null

        override suspend fun searchPlaces(query: String, limit: Int): PlaceSearchResults =
            placeSearchResult.getOrThrow()

        override suspend fun suggestDestinations(
            request: DestinationSuggestRequest,
        ): DestinationSuggestions {
            destinationSuggestCalls += 1
            lastDestinationSuggestRequest = request
            return destinationSuggestionsResult.getOrThrow()
        }

        override suspend fun searchAlongRoute(
            request: AlongRouteSearchRequest,
        ): AlongRouteSearchResults {
            alongRouteSearchCalls += 1
            lastAlongRouteSearchRequest = request
            return alongRouteSearchResult.getOrThrow()
        }

        override suspend fun resolveAlongRoute(
            search: AlongRouteSearchResults,
            suggestion: DestinationSuggestion,
            currentRoute: org.compass.cng.domain.model.AlongRouteContext,
        ): ResolvedDestination = alongRouteResolvedResult.getOrThrow()

        var locatedPlace: Pair<String, Coordinate>? = null

        override suspend fun locatePlace(placeId: String): Pair<String, Coordinate>? = locatedPlace

        override suspend fun resolveDestination(
            sessionId: String,
            revision: Int,
            suggestion: DestinationSuggestion,
        ): ResolvedDestination {
            destinationResolveCalls += 1
            return resolvedDestinationResult.getOrThrow()
        }

        override suspend fun previewRoute(
            origin: Coordinate,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
        ): RoutePreview {
            previewCalls += 1
            lastPreviewOrigin = origin
            lastPreviewDestination = destination
            val route = baseResult.getOrThrow()
            return if (route.origin == origin && route.destination == destination) {
                route
            } else {
                route.copy(
                    origin = origin,
                    destination = destination,
                    geometry = listOf(origin, destination),
                )
            }
        }

        override suspend fun previewRoute(
            origin: Coordinate,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
            allowHighways: Boolean,
        ): RoutePreview {
            lastAllowHighways = allowHighways
            if (!allowHighways && highwayExcludedPreviewDelayMillis > 0L) {
                delay(highwayExcludedPreviewDelayMillis)
            }
            val route = previewRoute(origin, destination, originDirection)
            return route.copy(
                allowsHighways = allowHighways,
                usesHighways = route.usesHighways && allowHighways,
                objective = if (supportsObjectives) routingObjective() else RouteObjective.TIME,
            )
        }

        override suspend fun routeWithIntermediateStop(
            origin: Coordinate,
            intermediateStop: Coordinate,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
        ): RouteWithIntermediateStop {
            intermediateRouteCalls += 1
            lastIntermediateStop = intermediateStop
            return intermediateRouteResult.getOrThrow()
        }

        override suspend fun routeWithIntermediateStops(
            origin: Coordinate,
            intermediateStops: List<Coordinate>,
            destination: Coordinate,
            originDirection: RouteOriginDirection?,
        ): RouteWithIntermediateStops {
            if (intermediateRouteDelayMillis > 0L) delay(intermediateRouteDelayMillis)
            lastIntermediateStops = intermediateStops
            lastIntermediateStop = intermediateStops.singleOrNull()
            intermediateRouteCalls += 1
            return multipleIntermediateRouteFactory?.invoke(intermediateStops)
                ?: intermediateRouteResult.getOrThrow().asMultiple()
        }

        override suspend fun rankedCngStations(
            origin: Coordinate,
            destination: Coordinate,
            effectiveCngRangeKm: Double,
            maximumDetourMinutes: Double,
            departureAt: OffsetDateTime,
        ): RankedCngStations {
            candidateCalls += 1
            lastCandidateOrigin = origin
            lastCandidateDestination = destination
            lastRangeKm = effectiveCngRangeKm
            lastDetourMinutes = maximumDetourMinutes
            lastDepartureAt = departureAt
            val ranked = rankedResult.getOrThrow()
            val route = ranked.baseRoute
            return if (route.origin == origin && route.destination == destination) {
                ranked
            } else {
                ranked.copy(
                    baseRoute = route.copy(
                        origin = origin,
                        destination = destination,
                        geometry = listOf(origin, destination),
                    ),
                )
            }
        }

        override suspend fun rankedCngStationsAlongItinerary(
            origin: Coordinate,
            destination: Coordinate,
            intermediateStops: List<Coordinate>,
            effectiveCngRangeKm: Double?,
            maximumDetourMinutes: Double,
            departureAt: OffsetDateTime,
        ): RankedCngStations {
            lastPlanningIntermediateStops = intermediateStops
            rankedFuels += org.compass.cng.domain.fuel.routingFuel() to effectiveCngRangeKm
            return rankedCngStations(
                origin, destination, effectiveCngRangeKm ?: 0.0, maximumDetourMinutes, departureAt,
            )
        }

        override suspend fun routeWithCngStop(
            origin: Coordinate,
            destination: Coordinate,
            mimitStationId: String,
            originDirection: RouteOriginDirection?,
        ): RouteWithCngStop {
            lastSelectedOrigin = origin
            lastSelectedDestination = destination
            lastSelectedStationId = mimitStationId
            return selectedRouteResult.getOrThrow()
        }

        override suspend fun predictiveCngStations(
            origin: Coordinate,
            destination: Coordinate,
            effectiveCngRangeKm: Double,
            estimatedRemainingCngRangeKm: Double,
            reserveCngRangeKm: Double,
            maximumDetourMinutes: Double,
            departureAt: OffsetDateTime,
            excludedMimitStationIds: Set<String>,
            estimatedRemainingGasolineRangeKm: Double?,
            reserveGasolineRangeKm: Double?,
            originDirection: RouteOriginDirection?,
        ): PredictiveCngSuggestion {
            predictiveCalls += 1
            lastPredictiveOrigin = origin
            lastPredictiveDestination = destination
            lastRangeKm = effectiveCngRangeKm
            lastRemainingRangeKm = estimatedRemainingCngRangeKm
            lastReserveRangeKm = reserveCngRangeKm
            lastDetourMinutes = maximumDetourMinutes
            lastDepartureAt = departureAt
            lastRemainingGasolineRangeKm = estimatedRemainingGasolineRangeKm
            lastGasolineReserveRangeKm = reserveGasolineRangeKm
            val suggestion = predictiveResult.getOrThrow()
            val route = suggestion.baseRoute
            return if (route.origin == origin && route.destination == destination) {
                suggestion
            } else {
                suggestion.copy(
                    baseRoute = route.copy(
                        origin = origin,
                        destination = destination,
                        geometry = listOf(origin, destination),
                    ),
                )
            }
        }

        override suspend fun predictiveCngStationsAlongItinerary(
            origin: Coordinate,
            destination: Coordinate,
            intermediateStops: List<Coordinate>,
            effectiveCngRangeKm: Double,
            estimatedRemainingCngRangeKm: Double,
            reserveCngRangeKm: Double,
            maximumDetourMinutes: Double,
            departureAt: OffsetDateTime,
            excludedMimitStationIds: Set<String>,
            estimatedRemainingGasolineRangeKm: Double?,
            reserveGasolineRangeKm: Double?,
            originDirection: RouteOriginDirection?,
        ): PredictiveCngSuggestion {
            lastPlanningIntermediateStops = intermediateStops
            return predictiveCngStations(
                origin, destination, effectiveCngRangeKm, estimatedRemainingCngRangeKm,
                reserveCngRangeKm, maximumDetourMinutes, departureAt,
                excludedMimitStationIds, estimatedRemainingGasolineRangeKm,
                reserveGasolineRangeKm, originDirection,
            )
        }

        override suspend fun routeWithCngItinerary(
            origin: Coordinate,
            destination: Coordinate,
            mimitStationIds: List<String>,
            effectiveCngRangeKm: Double,
            estimatedRemainingCngRangeKm: Double,
            reserveCngRangeKm: Double,
            originDirection: RouteOriginDirection?,
        ): RouteWithCngItinerary {
            lastItineraryOrigin = origin
            lastItineraryDestination = destination
            lastItineraryStationIds = mimitStationIds
            lastItineraryEffectiveRangeKm = effectiveCngRangeKm
            lastRemainingRangeKm = estimatedRemainingCngRangeKm
            lastReserveRangeKm = reserveCngRangeKm
            return selectedItineraryResult.getOrThrow()
        }
    }

    private fun sampleRoute(
        origin: Coordinate = RoutePlannerViewModel.INITIAL_ROUTE_ORIGIN,
        destination: Coordinate = RoutePlannerViewModel.INITIAL_ROUTE_DESTINATION,
        distanceMeters: Double = 210_925.0,
        durationSeconds: Double = 6_773.406,
    ) = RoutePreview(
        origin = origin,
        destination = destination,
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        geometry = listOf(origin, destination),
        maneuvers = listOf(sampleManeuver()),
        provider = "valhalla",
    )

    private fun sampleRankedStations(): RankedCngStations {
        val eta = OffsetDateTime.parse("2026-08-30T10:19:11+02:00")
        return RankedCngStations(
            departureAt = OffsetDateTime.parse("2026-08-30T10:00:00+02:00"),
            maximumDetourMinutes = 10.0,
            baseRoute = sampleRoute(),
            candidates = listOf(
                RankedCngStation(
                    stationId = 716,
                    mimitStationId = "43690",
                    name = "S.ZENONE OVEST",
                    municipality = "SAN ZENONE AL LAMBRO",
                    province = "MI",
                    location = Coordinate(45.321004, 9.376063),
                    distanceFromPreviousWaypointMeters = 23_106.0,
                    detourMinutes = 1.08,
                    stationEta = eta,
                    destinationEta = OffsetDateTime.parse("2026-08-30T11:53:58+02:00"),
                    opening = OpeningAtEta(
                        state = OpeningState.OPEN,
                        validation = OpeningValidation.VALID,
                        openingHours = "24/7",
                        source = "osm",
                        sourceConfidence = 0.95,
                        evaluatedAt = eta,
                        timezone = "Europe/Rome",
                        nextChangeAt = null,
                        warnings = emptyList(),
                    ),
                    phone = "+39 02 1234567",
                    brand = "Enilive",
                    operator = null,
                    osmMatchConfidence = 0.95,
                    price = CngPrice(
                        unitPrice = 1.599,
                        currency = "EUR",
                        unit = "kg",
                        serviceMode = "served",
                        observedAt = OffsetDateTime.parse("2026-08-29T04:00:00Z"),
                        ingestedAt = OffsetDateTime.parse("2026-08-29T06:00:00Z"),
                        sourceName = "mimit",
                        ageSeconds = 100_000.0,
                        freshness = PriceFreshness.FRESH,
                    ),
                    ranking = RankingBreakdown(
                        rank = 1,
                        totalScore = 0.91,
                        detourScore = 0.89,
                        openingScore = 1.0,
                        priceScore = 0.8,
                        priceFreshnessScore = 0.9,
                    ),
                ),
            ),
        )
    }

    private fun sampleSelectedRoute(): RouteWithCngStop {
        val stop = Coordinate(45.321004, 9.376063)
        return RouteWithCngStop(
            selectedStop = SelectedCngStop(
                mimitStationId = "43690",
                name = "S.ZENONE OVEST",
                municipality = "SAN ZENONE AL LAMBRO",
                province = "MI",
                location = stop,
            ),
            distanceMeters = 210_930.0,
            durationSeconds = 6_839.0,
            legs = listOf(
                CngRouteLeg(
                    kind = CngRouteLegKind.ORIGIN_TO_CNG_STATION,
                    route = sampleRoute(
                        RoutePlannerViewModel.INITIAL_ROUTE_ORIGIN,
                        stop,
                        distanceMeters = 23_106.0,
                        durationSeconds = 1_151.0,
                    ),
                ),
                CngRouteLeg(
                    kind = CngRouteLegKind.CNG_STATION_TO_DESTINATION,
                    route = sampleRoute(
                        stop,
                        RoutePlannerViewModel.INITIAL_ROUTE_DESTINATION,
                        distanceMeters = 187_824.0,
                        durationSeconds = 5_688.0,
                    ),
                ),
            ),
            provider = "valhalla",
        )
    }

    private fun samplePredictiveSuggestion(
        state: PredictiveSuggestionState,
    ): PredictiveCngSuggestion {
        val isNotNeeded = state == PredictiveSuggestionState.NOT_NEEDED
        val ranked = sampleRankedStations()
        val candidates = if (state == PredictiveSuggestionState.SUGGESTED) {
            listOf(
                PredictiveCngStation(
                    station = ranked.candidates.single(),
                    estimatedRemainingRangeAtArrivalKm = 96.9,
                    reserveMarginAtArrivalKm = 66.9,
                ),
            )
        } else {
            emptyList()
        }
        val itinerary = if (state == PredictiveSuggestionState.SUGGESTED) {
            PredictiveCngItinerary(
                stops = listOf(
                    samplePredictiveStop(
                        sequence = 1,
                        station = SelectedCngStop(
                            mimitStationId = "43690",
                            name = "S.ZENONE OVEST",
                            municipality = "SAN ZENONE AL LAMBRO",
                            province = "MI",
                            location = ranked.candidates.single().location,
                        ),
                        legDistanceMeters = 23_106.0,
                        legDurationSeconds = 1_151.0,
                        availableRangeKm = 120.0,
                        remainingRangeKm = 96.894,
                        reserveMarginKm = 66.894,
                    ),
                ),
                destinationLeg = PredictiveDestinationLeg(
                    distanceMeters = 187_824.0,
                    durationSeconds = 5_688.0,
                    availableRangeAtDepartureKm = 300.0,
                    estimatedRemainingRangeAtArrivalKm = 112.176,
                    reserveMarginAtArrivalKm = 82.176,
                    destinationEta = OffsetDateTime.parse("2026-08-30T11:53:59+02:00"),
                ),
                totalDistanceMeters = 210_930.0,
                totalDurationSeconds = 6_839.0,
                refuelAssumption = "full_effective_range_after_each_stop",
                distanceModel = "road_network",
            )
        } else {
            null
        }
        return PredictiveCngSuggestion(
            state = state,
            departureAt = ranked.departureAt,
            maximumDetourMinutes = ranked.maximumDetourMinutes,
            baseRoute = ranked.baseRoute,
            rangeBasis = PredictiveRangeBasis(
                effectiveCngRangeKm = 300.0,
                estimatedRemainingCngRangeKm = if (isNotNeeded) 300.0 else 120.0,
                reserveCngRangeKm = 30.0,
                usableRangeBeforeReserveKm = if (isNotNeeded) 270.0 else 90.0,
                remainingRouteDistanceKm = 210.925,
                rangeShortfallToDestinationKm = if (isNotNeeded) 0.0 else 120.925,
                destinationReachableWithReserve = isNotNeeded,
                consumptionModel = "caller_estimated_remaining_range",
            ),
            candidates = candidates,
            itinerary = itinerary,
        )
    }

    private fun sampleMultiStopPredictiveSuggestion(): PredictiveCngSuggestion {
        val firstRanked = sampleRankedStations().candidates.single().copy(
            distanceFromPreviousWaypointMeters = 20_000.0,
        )
        val stops = listOf(
            samplePredictiveStop(
                sequence = 1,
                station = SelectedCngStop(
                    "43690",
                    "S.ZENONE OVEST",
                    "SAN ZENONE AL LAMBRO",
                    "MI",
                    Coordinate(45.321004, 9.376063),
                ),
                legDistanceMeters = 20_000.0,
                legDurationSeconds = 600.0,
                availableRangeKm = 65.0,
                remainingRangeKm = 45.0,
                reserveMarginKm = 15.0,
            ),
            samplePredictiveStop(
                sequence = 2,
                station = SelectedCngStop(
                    "3473",
                    "SOMAGLIA OVEST",
                    "SOMAGLIA",
                    "LO",
                    Coordinate(45.14197, 9.634009),
                ),
                legDistanceMeters = 60_000.0,
                legDurationSeconds = 1_800.0,
                availableRangeKm = 100.0,
                remainingRangeKm = 40.0,
                reserveMarginKm = 10.0,
            ),
            samplePredictiveStop(
                sequence = 3,
                station = SelectedCngStop(
                    "3618",
                    "S.MARTINO OVEST",
                    "PARMA",
                    "PR",
                    Coordinate(44.825945, 10.37959),
                ),
                legDistanceMeters = 60_000.0,
                legDurationSeconds = 1_800.0,
                availableRangeKm = 100.0,
                remainingRangeKm = 40.0,
                reserveMarginKm = 10.0,
            ),
        )
        return PredictiveCngSuggestion(
            state = PredictiveSuggestionState.SUGGESTED,
            departureAt = OffsetDateTime.parse("2026-08-30T10:00:00+02:00"),
            maximumDetourMinutes = 10.0,
            baseRoute = sampleRoute(distanceMeters = 210_000.0, durationSeconds = 6_300.0),
            rangeBasis = PredictiveRangeBasis(
                effectiveCngRangeKm = 100.0,
                estimatedRemainingCngRangeKm = 65.0,
                reserveCngRangeKm = 30.0,
                usableRangeBeforeReserveKm = 35.0,
                remainingRouteDistanceKm = 210.0,
                rangeShortfallToDestinationKm = 175.0,
                destinationReachableWithReserve = false,
                consumptionModel = "caller_estimated_remaining_range",
            ),
            candidates = listOf(
                PredictiveCngStation(
                    station = firstRanked,
                    estimatedRemainingRangeAtArrivalKm = 45.0,
                    reserveMarginAtArrivalKm = 15.0,
                ),
            ),
            itinerary = PredictiveCngItinerary(
                stops = stops,
                destinationLeg = PredictiveDestinationLeg(
                    distanceMeters = 70_000.0,
                    durationSeconds = 2_100.0,
                    availableRangeAtDepartureKm = 100.0,
                    estimatedRemainingRangeAtArrivalKm = 30.0,
                    reserveMarginAtArrivalKm = 0.0,
                    destinationEta = OffsetDateTime.parse("2026-08-30T11:45:00+02:00"),
                ),
                totalDistanceMeters = 210_000.0,
                totalDurationSeconds = 6_300.0,
                refuelAssumption = "full_effective_range_after_each_stop",
                distanceModel = "road_network",
            ),
        )
    }

    private fun samplePredictiveStop(
        sequence: Int,
        station: SelectedCngStop,
        legDistanceMeters: Double,
        legDurationSeconds: Double,
        availableRangeKm: Double,
        remainingRangeKm: Double,
        reserveMarginKm: Double,
    ): PredictiveItineraryStop {
        val ranked = sampleRankedStations().candidates.single()
        return PredictiveItineraryStop(
            sequence = sequence,
            station = station,
            arrivalAt = OffsetDateTime.parse("2026-08-30T10:30:00+02:00")
                .plusMinutes((sequence - 1L) * 30),
            legDistanceMeters = legDistanceMeters,
            legDurationSeconds = legDurationSeconds,
            availableRangeAtDepartureKm = availableRangeKm,
            estimatedRemainingRangeAtArrivalKm = remainingRangeKm,
            reserveMarginAtArrivalKm = reserveMarginKm,
            opening = ranked.opening,
            phone = ranked.phone,
            brand = ranked.brand,
            operator = ranked.operator,
            osmMatchConfidence = ranked.osmMatchConfidence,
            price = ranked.price,
        )
    }

    private fun sampleMultiStopSelectedRoute(): RouteWithCngItinerary {
        val suggestion = sampleMultiStopPredictiveSuggestion()
        val stops = requireNotNull(suggestion.itinerary).stops.map { it.station }
        val points = listOf(RoutePlannerViewModel.INITIAL_ROUTE_ORIGIN) +
            stops.map(SelectedCngStop::location) + RoutePlannerViewModel.INITIAL_ROUTE_DESTINATION
        val distances = listOf(20_000.0, 60_000.0, 60_000.0, 70_000.0)
        val durations = listOf(600.0, 1_800.0, 1_800.0, 2_100.0)
        val remaining = listOf(45.0, 40.0, 40.0, 30.0)
        val margins = listOf(15.0, 10.0, 10.0, 0.0)
        return RouteWithCngItinerary(
            selectedStops = stops,
            distanceMeters = distances.sum(),
            durationSeconds = durations.sum(),
            legs = distances.indices.map { index ->
                CngItineraryRouteLeg(
                    sequence = index + 1,
                    kind = when (index) {
                        0 -> CngRouteLegKind.ORIGIN_TO_CNG_STATION
                        distances.lastIndex -> CngRouteLegKind.CNG_STATION_TO_DESTINATION
                        else -> CngRouteLegKind.CNG_STATION_TO_CNG_STATION
                    },
                    route = sampleRoute(
                        origin = points[index],
                        destination = points[index + 1],
                        distanceMeters = distances[index],
                        durationSeconds = durations[index],
                    ),
                    availableRangeAtDepartureKm = if (index == 0) 65.0 else 100.0,
                    estimatedRemainingRangeAtArrivalKm = remaining[index],
                    reserveMarginAtArrivalKm = margins[index],
                )
            },
            provider = "valhalla",
            rangeValidation = "all_legs_preserve_reserve",
        )
    }

    private fun sampleManeuver() = Maneuver(
        type = 1,
        instruction = "Parti verso sud.",
        distanceMeters = 100.0,
        durationSeconds = 18.0,
        beginShapeIndex = 0,
        endShapeIndex = 1,
        streetNames = listOf("Via Roma"),
        travelMode = "drive",
        travelType = "car",
    )
}

private fun FuelType.asPair() = FuelPair.of(this, FuelType.GASOLINE)
