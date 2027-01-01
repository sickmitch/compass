package org.compass.cng.ui.route

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.compass.cng.BuildConfig
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.favorite.FavoritePlaceRepository
import org.compass.cng.domain.favorite.InMemoryFavoritePlaceRepository
import org.compass.cng.domain.favorite.MAX_FAVORITE_PLACE_NAME_LENGTH
import org.compass.cng.domain.favorite.PARKING_PLACE_ID
import org.compass.cng.domain.favorite.ProviderLocation
import org.compass.cng.domain.fuel.FuelPair
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.fuel.RoutingFuel
import org.compass.cng.domain.model.AlongRouteSearchRequest
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.DestinationKind
import org.compass.cng.domain.model.DestinationSearchContext
import org.compass.cng.domain.model.DestinationSearchIntent
import org.compass.cng.domain.model.DestinationSuggestRequest
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.domain.model.NavigationTarget
import org.compass.cng.domain.model.NearbyFuelStation
import org.compass.cng.domain.model.NormalizedAddress
import org.compass.cng.domain.model.PlaceSearchResult
import org.compass.cng.domain.model.PlaceSearchSource
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RankedCngStation
import org.compass.cng.domain.model.ResolvedDestination
import org.compass.cng.domain.model.ResolvedDestinationSelection
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.mergePlannedFuelStops
import org.compass.cng.domain.model.plannedFuelStops
import org.compass.cng.domain.model.withNavigationDetailsFrom
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.RoutingObjective
import org.compass.cng.domain.model.routingObjective
import org.compass.cng.domain.preferences.AppPreferencesRepository
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.domain.preferences.InMemoryAppPreferencesRepository
import org.compass.cng.domain.server.InMemoryServerConnectionRepository
import org.compass.cng.domain.server.ServerConnectionRepository
import org.compass.cng.domain.system.BackendSystemInfoRepository
import org.compass.cng.domain.system.InMemoryBackendSystemInfoRepository
import org.compass.cng.domain.vehicle.InMemoryVehicleProfileRepository
import org.compass.cng.domain.vehicle.VehicleProfile
import org.compass.cng.domain.vehicle.VehicleProfileRepository
import org.compass.cng.navigation.FollowLocationPolicy
import org.compass.cng.navigation.NavigationFuelPlan
import org.compass.cng.navigation.NavigationFuelStop
import org.compass.cng.navigation.NavigationLocation
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.navigation.NavigationRoute
import org.compass.cng.navigation.NavigationSession
import org.compass.cng.navigation.toNavigationRoute
import org.compass.cng.navigation.withFuelTanks
import org.compass.cng.offline.BackendAvailability
import org.compass.cng.offline.OFFLINE_TIMEOUT_MESSAGE
import org.compass.cng.offline.OfflinePlaceMatch
import org.compass.cng.offline.OfflineRouteTimeout
import org.compass.cng.offline.OfflineRoutingStatus
import org.compass.cng.voice.FavoriteVoiceResolver
import org.compass.cng.voice.ItalianVoiceQuery

class RoutePlannerViewModel(
    private val routingRepository: RoutingRepository,
    private val clock: Clock = Clock.systemDefaultZone(),
    initialOrigin: Coordinate = INITIAL_ROUTE_ORIGIN,
    initialDestination: Coordinate = INITIAL_ROUTE_DESTINATION,
    private val navigationSession: NavigationSession = NavigationSession(),
    private val vehicleProfileRepository: VehicleProfileRepository =
        InMemoryVehicleProfileRepository(),
    private val serverConnectionRepository: ServerConnectionRepository =
        InMemoryServerConnectionRepository(),
    private val favoritePlaceRepository: FavoritePlaceRepository =
        InMemoryFavoritePlaceRepository(),
    private val appPreferencesRepository: AppPreferencesRepository =
        InMemoryAppPreferencesRepository(),
    private val backendSystemInfoRepository: BackendSystemInfoRepository =
        InMemoryBackendSystemInfoRepository(),
    private val startInFollowMode: Boolean = false,
    private val eventLogger: (String) -> Unit = {},
    private val backendAvailability: BackendAvailability =
        BackendAvailability(),
    private val offlineRoutingStatus: StateFlow<OfflineRoutingStatus> =
        MutableStateFlow(OfflineRoutingStatus()),
    private val offlinePlaceSearch: suspend (String, Coordinate?) -> List<OfflinePlaceMatch> =
        { _, _ -> emptyList() },
) : ViewModel() {
    val cngAvailable = backendAvailability.available
    val offlinePackageStatus = offlineRoutingStatus
    private val onlinePlaceSearch = backendAvailability.available

    /** Online Places search, or the local street/locality index when the server is unreachable. */
    val placeSearchAvailable: StateFlow<Boolean> = combine(onlinePlaceSearch, offlineRoutingStatus) {
            online, offline -> online || offline.streetSearch
        }.stateIn(viewModelScope, SharingStarted.Eagerly,
            onlinePlaceSearch.value || offlineRoutingStatus.value.streetSearch)

    /** True while search runs only on installed areas: streets and localities, no POIs. */
    val offlinePlaceSearchActive: StateFlow<Boolean> = combine(onlinePlaceSearch, offlineRoutingStatus) {
            online, offline -> !online && offline.streetSearch
        }.stateIn(viewModelScope, SharingStarted.Eagerly,
            !onlinePlaceSearch.value && offlineRoutingStatus.value.streetSearch)

    private fun offlinePlaceSearchReady() = !onlinePlaceSearch.value && offlineRoutingStatus.value.streetSearch
    val navigationState = navigationSession.state
    val arrivalNotice = navigationSession.arrivalNotice
    private val restoredNavigation = navigationSession.state.value.let { restored ->
        if (
            startInFollowMode &&
            restored.route != null &&
            restored.phase == NavigationPhase.ROUTE_PREVIEW &&
            !navigationSession.restoredNavigationWasActive
        ) {
            navigationSession.clear()
            navigationSession.state.value
        } else {
            restored
        }
    }
    val shouldResumeRestoredNavigation: Boolean =
        navigationSession.restoredNavigationWasActive &&
            restoredNavigation.route != null &&
            restoredNavigation.phase != NavigationPhase.ROUTE_PREVIEW
    private val initialVehicleProfiles = vehicleProfileRepository.load()
    private val initialServerConnection = serverConnectionRepository.load()
    private val providerLocations = ProviderLocationRegistry(
        restoredNavigation.route?.let { route ->
            route.intermediateStops.map { it.location } + route.origin + route.destination
        }.orEmpty(),
    )
    private val initialFavoritePlaces = favoritePlaceRepository.load()
    private val initialAppPreferences = appPreferencesRepository.load()
    private val mutableUiState = MutableStateFlow(
        restoredNavigation.route?.let { activeRoute ->
            RoutePlannerUiState(
                stage = PlannerStage.NAVIGATION_PREVIEW,
                operation = null,
                activeOrigin = activeRoute.origin,
                activeDestination = activeRoute.destination,
                routeTravelMode = activeRoute.travelMode,
                originLatitudeInput = activeRoute.origin.latitude.toCoordinateInput(),
                originLongitudeInput = activeRoute.origin.longitude.toCoordinateInput(),
                destinationLatitudeInput = activeRoute.destination.latitude.toCoordinateInput(),
                destinationLongitudeInput = activeRoute.destination.longitude.toCoordinateInput(),
                baseRoute = activeRoute.asRoutePreview(),
                intermediateStopEnabled = activeRoute.intermediateStops.isNotEmpty(),
                plannedIntermediateStops = activeRoute.intermediateStops.map { stop ->
                    PlannedIntermediateStop(
                        id = "restored-${stop.sequence}",
                        location = stop.location,
                        locationMethod = RouteLocationMethod.COORDINATES,
                        privateDisplayName = "Tappa intermedia",
                    )
                },
            ).withVehicleProfiles(initialVehicleProfiles)
                .copy(favoritePlaces = initialFavoritePlaces)
                .withServerConnection(initialServerConnection)
        } ?: if (startInFollowMode) {
            RoutePlannerUiState(
                activeOrigin = initialOrigin,
                activeDestination = initialDestination,
            )
        } else {
            RoutePlannerUiState(
                stage = PlannerStage.PREVIEW,
                operation = PlannerOperation.BASE_ROUTE,
                activeOrigin = initialOrigin,
                activeDestination = initialDestination,
                originLatitudeInput = initialOrigin.latitude.toCoordinateInput(),
                originLongitudeInput = initialOrigin.longitude.toCoordinateInput(),
                destinationLatitudeInput = initialDestination.latitude.toCoordinateInput(),
                destinationLongitudeInput = initialDestination.longitude.toCoordinateInput(),
            )
        }.withVehicleProfiles(initialVehicleProfiles)
            .copy(favoritePlaces = initialFavoritePlaces)
            .withServerConnection(initialServerConnection)
            .copy(
                appTheme = initialAppPreferences.theme,
                voiceGuidanceDefault = initialAppPreferences.voiceGuidanceDefault,
                highwaysEnabled = initialAppPreferences.highwaysEnabled,
                routeObjective = initialAppPreferences.routeObjective,
                manualFuelPreference = initialAppPreferences.manualFuelPreference,
                manualReserveFuelPreference = initialAppPreferences.manualReserveFuelPreference,
            )
            .let { state ->
                if (
                    startInFollowMode &&
                    restoredNavigation.route == null &&
                    !initialServerConnection.hasCredentials
                ) {
                    state.copy(
                        stage = PlannerStage.SERVER_CONNECTION,
                        message = "Configura il server Compass per continuare.",
                    )
                } else {
                    state
                }
            }
    )
    val uiState: StateFlow<RoutePlannerUiState> = mutableUiState.asStateFlow()

    private var requestJob: Job? = null
    private var destinationSearchJob: Job? = null
    private var pendingIntermediateResolution: ResolvedDestination? = null
    private var pendingIntermediateDraft: PlannedIntermediateStop? = null
    private var cngSelectionReturnsToStops: Boolean = false
    private var optionsReturnStage: PlannerStage = PlannerStage.FOLLOW

    /**
     * True only while the endpoint editor was opened from an already calculated trip, so Back
     * returns to that trip once. Every other Back from the editor leaves trip creation, which
     * keeps the PREVIEW <-> CONFIGURE_ROUTE pair from forming a loop.
     */
    private var routeConfigurationReturnsToPreview: Boolean = false
    private val serverConnection = ServerConnectionController(
        state = mutableUiState,
        repository = serverConnectionRepository,
        backendSystemInfoRepository = backendSystemInfoRepository,
        scope = viewModelScope,
    )

    private fun requirePlaceSearchServer(allowOffline: Boolean = false): Boolean {
        if (onlinePlaceSearch.value) return true
        if (allowOffline && offlinePlaceSearchReady()) return true
        mutableUiState.value = mutableUiState.value.copy(message = PLACE_SEARCH_OFFLINE_MESSAGE)
        return false
    }

    private fun requireCngServer(allowOffline: Boolean = false): Boolean {
        if (cngAvailable.value) return true
        if (allowOffline && offlineRoutingStatus.value.ready) return true
        mutableUiState.value = mutableUiState.value.copy(
            message = "Server non raggiungibile: il piano carburante richiede una connessione.",
        )
        return false
    }

    private fun liquidNotice(allowOffline: Boolean): String? = liquidFuelNotice(
        cngAvailable.value, mutableUiState.value.backendSystemInfo,
        allowOffline && offlineRoutingStatus.value.hasLiquidFuels,
    )

    /** Online, gasoline and diesel need a server that knows them; offline, areas with their data. */
    private fun requireFuelServer(fuel: FuelType, allowOffline: Boolean = false): Boolean {
        if (fuel.isGas) return requireCngServer(allowOffline)
        val notice = liquidNotice(allowOffline) ?: return true
        mutableUiState.value = mutableUiState.value.copy(message = notice)
        return false
    }

    init {
        viewModelScope.launch {
            // Fuel support depends on the server version: read it at every reconnection.
            cngAvailable.collect { available -> if (available) refreshBackendSystemInfo() }
        }
        viewModelScope.launch {
            cngAvailable.collect { available ->
                val state = mutableUiState.value
                val searchingPlaces = state.operation in setOf(
                    PlannerOperation.PLACE_SEARCH, PlannerOperation.PLACE_RESOLUTION,
                ) || (state.stage == PlannerStage.DESTINATION_SEARCH && state.operation == null)
                if (!available && searchingPlaces) {
                    destinationSearchJob?.cancel()
                    destinationSearchJob = null
                    val localSearch = offlineRoutingStatus.value.streetSearch
                    mutableUiState.value = state.copy(
                        operation = null,
                        destinationSearchRevision = state.destinationSearchRevision + 1,
                        destinationSuggestions = emptyList(),
                        alongRouteSearchResults = null,
                        pendingDestinationSuggestion = null,
                        pendingResolvedDestination = null,
                        message = if (localSearch) null else PLACE_SEARCH_OFFLINE_MESSAGE,
                    )
                    // Continue the same query on the installed street index.
                    if (localSearch && state.stage == PlannerStage.DESTINATION_SEARCH &&
                        state.placeSearchQuery.isNotBlank()
                    ) scheduleDestinationSuggestions(immediate = true)
                } else if (available && state.message == PLACE_SEARCH_OFFLINE_MESSAGE) {
                    mutableUiState.value = state.copy(message = null)
                }
                val calculatingCng = state.operation in setOf(
                    PlannerOperation.CNG_CANDIDATES, PlannerOperation.PREDICTIVE_CANDIDATES,
                    PlannerOperation.SELECTED_ROUTE,
                ) || (state.operation == PlannerOperation.HIGHWAY_RECALCULATION &&
                    (state.selectedRoute != null || state.selectedItineraryRoute != null))
                val manualFuelOperation = state.pendingActiveFuelChange == null && when (state.operation) {
                    PlannerOperation.CNG_CANDIDATES -> true
                    PlannerOperation.SELECTED_ROUTE -> state.stage == PlannerStage.CNG_CANDIDATES
                    PlannerOperation.HIGHWAY_RECALCULATION -> state.selectedRoute != null &&
                        state.selectedItineraryRoute == null
                    else -> false
                }
                val operationFuel = state.selectedRoute?.selectedStop?.fuelType ?: state.activeStopFuel
                val canUseLocalFuelGraph = manualFuelOperation && (
                    if (operationFuel.isGas) offlineRoutingStatus.value.ready
                    else offlineRoutingStatus.value.hasLiquidFuels
                )
                if (!available && calculatingCng && !canUseLocalFuelGraph) {
                    requestJob?.cancel()
                    mutableUiState.value = mutableUiState.value.copy(operation = null, pendingStation = null)
                    requireCngServer()
                }
            }
        }
        if (navigationState.value.voiceGuidanceEnabled != initialAppPreferences.voiceGuidanceDefault) {
            navigationSession.setVoiceGuidanceEnabled(initialAppPreferences.voiceGuidanceDefault)
        }
        if (restoredNavigation.route == null && !startInFollowMode) loadBaseRoute()
    }

    fun retryBaseRoute() = loadBaseRoute(
        successStage = if (mutableUiState.value.stage == PlannerStage.CONFIGURE_ROUTE) {
            PlannerStage.CONFIGURE_ROUTE
        } else {
            PlannerStage.PREVIEW
        },
    )

    /** Show the nearest stations of the active fuel with driving time, and price when online. */
    fun searchNearbyFuel() {
        val state = mutableUiState.value
        val origin = state.followLocation?.coordinate ?: return
        if (state.stage != PlannerStage.FOLLOW) return
        requestJob?.cancel()
        if (!state.effectiveFuelType.isGas) {
            liquidNotice(allowOffline = true)?.let { notice ->
                mutableUiState.value = state.copy(
                    nearbyFuelSearch = NearbyFuelSearch(loading = false, message = notice),
                )
                return
            }
        }
        mutableUiState.value = state.copy(nearbyFuelSearch = NearbyFuelSearch())
        requestJob = viewModelScope.launch(routingContext(state.effectiveFuelType)) {
            val stations = try {
                routingRepository.nearestFuelStations(origin, state.highwaysEnabled)
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                updateNearbyFuelSearch { NearbyFuelSearch(loading = false, message = error.failure.candidateMessage()) }
                return@launch
            } catch (_: Exception) {
                updateNearbyFuelSearch { NearbyFuelSearch(loading = false, message = "Ricerca distributori non disponibile.") }
                return@launch
            }
            val missingEta = stations.filter { it.durationSeconds == null }
            updateNearbyFuelSearch {
                NearbyFuelSearch(
                    stations = stations, loading = false, etaLoading = missingEta.isNotEmpty(),
                    offline = !backendAvailability.available.value,
                    computedAtEpochMillis = clock.millis(),
                )
            }
            // Offline, or a backend without driving costs: route each station in turn.
            for (station in missingEta) {
                val route = try {
                    routingRepository.previewRoute(origin, station.location, null, state.highwaysEnabled,
                        RouteTravelMode.DRIVING)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                } ?: continue
                updateNearbyFuelSearch { search ->
                    search.copy(stations = search.stations.map {
                        if (it.id == station.id) it.copy(
                            roadDistanceMeters = route.distanceMeters,
                            durationSeconds = route.durationSeconds,
                        ) else it
                    })
                }
            }
            // Keep the list in ascending driving distance once every time is known.
            updateNearbyFuelSearch { search ->
                search.copy(etaLoading = false, stations = search.stations.sortedWith(
                    compareBy<NearbyFuelStation> { it.roadDistanceMeters == null }
                        .thenBy { it.roadDistanceMeters ?: it.distanceMeters }
                        .thenBy { it.distanceMeters }.thenBy { it.id },
                ))
            }
        }
    }

    private fun updateNearbyFuelSearch(update: (NearbyFuelSearch) -> NearbyFuelSearch) {
        val current = mutableUiState.value
        val search = current.nearbyFuelSearch ?: return
        mutableUiState.value = current.copy(nearbyFuelSearch = update(search))
    }

    fun closeNearbyFuelSearch() {
        requestJob?.cancel()
        mutableUiState.value = mutableUiState.value.copy(nearbyFuelSearch = null)
    }

    fun useNearbyFuelStation(station: NearbyFuelStation) {
        val state = mutableUiState.value
        if (state.nearbyFuelSearch?.stations?.contains(station) != true) return
        closeNearbyFuelSearch()
        openRouteConfiguration()
        // The list was ranked from the follow position: that position is the trip origin.
        val origin = state.followLocation?.coordinate
        mutableUiState.value = mutableUiState.value.let { current ->
            val withOrigin = if (origin == null) current else current.copy(
                originLatitudeInput = origin.latitude.toCoordinateInput(),
                originLongitudeInput = origin.longitude.toCoordinateInput(),
                originDisplayName = "Posizione attuale",
                originAttributions = emptyList(),
                originLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.SUCCESS,
            )
            withOrigin.copy(
                destinationLatitudeInput = station.location.latitude.toCoordinateInput(),
                destinationLongitudeInput = station.location.longitude.toCoordinateInput(),
                destinationDisplayName = station.name ?: "Distributore ${state.effectiveFuelType.abbreviation}",
                destinationLocationMethod = RouteLocationMethod.FUEL_STATION,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                destinationAttributions = emptyList(),
                currentLocationTarget = null,
                routeInputsDirty = true,
            )
        }
    }

    fun openRouteConfiguration() {
        if (!mutableUiState.value.isBusy) {
            val state = mutableUiState.value
            if (state.stage != PlannerStage.CONFIGURE_ROUTE) {
                routeConfigurationReturnsToPreview = state.baseRoute != null &&
                    state.stage in setOf(PlannerStage.PREVIEW, PlannerStage.NAVIGATION_PREVIEW)
            }
            val inputs = if (state.stage == PlannerStage.FOLLOW) {
                state.withVehicleProfiles(state.vehicleProfiles).copy(
                    estimatedRemainingRangeKmInput = "",
                    estimatedRemainingGasolineRangeKmInput = "",
                )
            } else state
            mutableUiState.value = inputs.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                message = null,
            )
        }
    }

    fun updateRouteTravelMode(mode: RouteTravelMode) {
        val state = mutableUiState.value
        if (state.isBusy || state.routeTravelMode == mode) return
        navigationSession.clear()
        mutableUiState.value = state.copy(
            routeTravelMode = mode,
            baseRoute = null,
            intermediateStopEnabled = false,
            intermediateStopRoute = null,
            plannedIntermediateStops = emptyList(),
            intermediateStopsRoute = null,
            pendingIntermediateStopsRoute = null,
            pendingIntermediateStopRoute = null,
            pendingIntermediateStopCoordinate = null,
            editingIntermediateStopId = null,
            rankedStations = null,
            predictiveSuggestion = null,
            workflowMode = null,
            pendingStation = null,
            selectedRoute = null,
            selectedItineraryRoute = null,
            routeInputsDirty = true,
            highwayConfirmationPromptVisible = false,
            highwayUseConfirmed = false,
            message = null,
        )
    }

    fun openFavoritePlaces(endpoint: RouteEndpoint) {
        val state = mutableUiState.value
        if (state.isBusy) return
        mutableUiState.value = state.copy(
            stage = PlannerStage.FAVORITE_PLACES,
            placeSearchTarget = endpoint,
            favoritePlaceTarget = endpoint,
            favoritePlaces = favoritePlaceRepository.load(),
            favoritePlaceNameInput = "",
            editingFavoritePlaceId = null,
            favoriteDraftCoordinate = state.favoriteCandidate(endpoint),
            favoritePlaceMessage = null,
            message = null,
        )
    }

    fun openOptions() {
        val state = mutableUiState.value
        if (state.isBusy || state.stage == PlannerStage.OPTIONS) return
        optionsReturnStage = state.stage
        val settings = if (state.stage == PlannerStage.SERVER_CONNECTION) state
        else serverConnection.withSavedConnection(state)
        val withFavoriteDraft = if (state.stage == PlannerStage.FAVORITE_PLACES) settings
        else settings.copy(
            favoritePlaceTarget = RouteEndpoint.DESTINATION,
            favoritePlaces = favoritePlaceRepository.load(),
            favoritePlaceNameInput = "",
            editingFavoritePlaceId = null,
            favoriteDraftCoordinate = state.followLocation?.coordinate
                ?: navigationState.value.rawLocation?.coordinate
                ?: state.originCoordinateOrNull(),
            favoritePlaceMessage = null,
        )
        mutableUiState.value = withFavoriteDraft.copy(
            stage = PlannerStage.OPTIONS,
            serverConnectionMessage = null,
            message = null,
        )
        refreshBackendSystemInfo()
    }

    fun updateAppTheme(theme: AppThemePreference) {
        val state = mutableUiState.value
        val saved = runCatching {
            appPreferencesRepository.save(
                appPreferencesRepository.load().copy(theme = theme),
            )
        }.getOrElse {
            mutableUiState.value = state.copy(message = "Impossibile salvare il tema.")
            return
        }
        mutableUiState.value = state.copy(appTheme = saved.theme, message = null)
    }

    fun updateVoiceGuidanceDefault(enabled: Boolean) {
        val state = mutableUiState.value
        val saved = runCatching {
            appPreferencesRepository.save(
                appPreferencesRepository.load().copy(voiceGuidanceDefault = enabled),
            )
        }.getOrElse {
            mutableUiState.value = state.copy(message = "Impossibile salvare la preferenza voce.")
            return
        }
        navigationSession.setVoiceGuidanceEnabled(saved.voiceGuidanceDefault)
        mutableUiState.value = state.copy(
            voiceGuidanceDefault = saved.voiceGuidanceDefault,
            message = null,
        )
    }

    fun updateHighwaysEnabled(enabled: Boolean) {
        val state = mutableUiState.value
        val saved = runCatching {
            appPreferencesRepository.save(
                appPreferencesRepository.load().copy(highwaysEnabled = enabled),
            )
        }.getOrElse {
            mutableUiState.value = state.copy(
                message = "Impossibile salvare la preferenza autostrade.",
            )
            return
        }
        mutableUiState.value = state.copy(
            highwaysEnabled = saved.highwaysEnabled,
            highwayUseConfirmed = saved.highwaysEnabled && state.highwayUseConfirmed,
            message = null,
        )
    }

    /** Saves the objective of new routes. The trip preview recalculates its route with it. */
    fun updateRouteObjective(objective: RouteObjective) {
        val state = mutableUiState.value
        if (state.isBusy) return
        val saved = runCatching {
            appPreferencesRepository.save(
                appPreferencesRepository.load().copy(routeObjective = objective),
            )
        }.getOrElse {
            mutableUiState.value = state.copy(
                message = "Impossibile salvare il criterio del percorso.",
            )
            return
        }
        mutableUiState.value = state.copy(routeObjective = saved.routeObjective, message = null)
        if (
            state.stage == PlannerStage.PREVIEW && state.baseRoute != null &&
            state.baseRoute.travelMode == RouteTravelMode.DRIVING &&
            state.plannedIntermediateStops.isEmpty() &&
            state.baseRoute.objective != saved.routeObjective
        ) loadBaseRoute()
    }

    private fun routingContext(fuel: FuelType) =
        RoutingFuel(fuel) + RoutingObjective(mutableUiState.value.routeObjective)

    fun confirmHighwayRoute() {
        val state = mutableUiState.value
        if (!state.highwayConfirmationPromptVisible) return
        mutableUiState.value = state.copy(
            highwayConfirmationPromptVisible = false,
            highwayUseConfirmed = true,
            message = null,
        )
    }

    fun recalculateWithoutHighways() {
        val state = mutableUiState.value
        if (!state.highwayConfirmationPromptVisible || state.isBusy) return
        if (state.selectedItineraryRoute != null && !requireCngServer()) return
        val recalculatedFuel = state.selectedRoute?.selectedStop?.fuelType ?: state.effectiveFuelType
        if (state.selectedRoute != null && !requireFuelServer(recalculatedFuel, allowOffline = true)) return
        requestJob?.cancel()
        requestJob = viewModelScope.launch(
            RoutingFuel(recalculatedFuel) +
                RoutingObjective(currentCalculatedRoutePreview()?.objective ?: state.routeObjective),
        ) {
            mutableUiState.value = state.copy(
                highwayConfirmationPromptVisible = false,
                operation = PlannerOperation.HIGHWAY_RECALCULATION,
                message = null,
            )
            try {
                when {
                    state.selectedItineraryRoute != null -> {
                        val suggestion = requireNotNull(state.predictiveSuggestion)
                        val recalculated = routingRepository.routeWithCngItinerary(
                            origin = state.selectedItineraryRoute.asRoutePreview().origin,
                            destination = state.selectedItineraryRoute.asRoutePreview().destination,
                            mimitStationIds = state.selectedItineraryRoute.selectedStops.map {
                                it.mimitStationId
                            },
                            effectiveCngRangeKm = suggestion.rangeBasis.effectiveCngRangeKm,
                            estimatedRemainingCngRangeKm =
                                suggestion.rangeBasis.estimatedRemainingCngRangeKm,
                            reserveCngRangeKm = suggestion.rangeBasis.reserveCngRangeKm,
                            allowHighways = false,
                        )
                        val previousStops = state.selectedItineraryRoute.selectedStops.associateBy {
                            it.mimitStationId
                        }
                        val route = recalculated.copy(
                            selectedStops = recalculated.selectedStops.map { stop ->
                                previousStops[stop.mimitStationId]
                                    ?.let(stop::withNavigationDetailsFrom)
                                    ?: stop
                            },
                        )
                        previewNavigation(
                            route.toNavigationRoute(
                                maximumDetourMinutes = suggestion.maximumDetourMinutes,
                            ),
                        )
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            selectedItineraryRoute = route,
                            message = null,
                        )
                    }
                    state.selectedRoute != null -> {
                        val recalculated = routingRepository.routeWithCngStop(
                            origin = state.selectedRoute.asRoutePreview().origin,
                            destination = state.selectedRoute.asRoutePreview().destination,
                            mimitStationId = state.selectedRoute.selectedStop.mimitStationId,
                            allowHighways = false,
                        )
                        val route = recalculated.copy(
                            selectedStop = recalculated.selectedStop.withNavigationDetailsFrom(
                                state.selectedRoute.selectedStop,
                            ),
                        )
                        previewNavigation(route.toNavigationRoute())
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            selectedRoute = route,
                            message = null,
                        )
                    }
                    state.intermediateStopsRoute != null -> {
                        val route = routingRepository.routeWithIntermediateStops(
                            origin = state.intermediateStopsRoute.asRoutePreview().origin,
                            intermediateStops = state.plannedIntermediateStops.map { it.location },
                            destination = state.intermediateStopsRoute.asRoutePreview().destination,
                            allowHighways = false,
                            travelMode = state.routeTravelMode,
                        )
                        if (state.stage == PlannerStage.NAVIGATION_PREVIEW) {
                            previewNavigation(
                                route.toNavigationRoute(
                                    state.plannedIntermediateStops.toNavigationStops(),
                                ),
                            )
                        }
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            intermediateStopsRoute = route,
                            message = null,
                        )
                    }
                    state.intermediateStopRoute != null -> {
                        val preview = state.intermediateStopRoute.asRoutePreview()
                        val route = routingRepository.routeWithIntermediateStop(
                            origin = preview.origin,
                            intermediateStop = state.intermediateStopRoute.stop,
                            destination = preview.destination,
                            allowHighways = false,
                            travelMode = state.routeTravelMode,
                        )
                        if (state.stage == PlannerStage.NAVIGATION_PREVIEW) {
                            previewNavigation(route.toNavigationRoute())
                        }
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            intermediateStopRoute = route,
                            baseRoute = route.asRoutePreview(),
                            message = null,
                        )
                    }
                    state.baseRoute != null -> {
                        val route = routingRepository.previewRoute(
                            origin = state.baseRoute.origin,
                            destination = state.baseRoute.destination,
                            allowHighways = false,
                            travelMode = state.routeTravelMode,
                        )
                        if (state.stage == PlannerStage.NAVIGATION_PREVIEW) {
                            previewNavigation(route.toNavigationRoute())
                        }
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            baseRoute = route,
                            message = null,
                        )
                    }
                    else -> mutableUiState.value = mutableUiState.value.copy(operation = null)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = if (error.failure == RoutePreviewFailure.NO_ROUTE) {
                        "Non è disponibile un percorso senza autostrade."
                    } else {
                        error.failure.baseRouteMessage()
                    },
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = "Impossibile ricalcolare il percorso senza autostrade.",
                )
            }
        }
    }

    private fun showHighwayConfirmationIfNeeded(route: RoutePreview?) {
        val state = mutableUiState.value
        val needsConfirmation = !state.highwayUseConfirmed &&
            route?.travelMode == RouteTravelMode.DRIVING &&
            state.highwaysEnabled && route.allowsHighways && route.usesHighways
        mutableUiState.value = state.copy(highwayConfirmationPromptVisible = needsConfirmation)
    }

    private fun currentCalculatedRoutePreview(): RoutePreview? = mutableUiState.value.let { state ->
        state.selectedItineraryRoute?.asRoutePreview()
            ?: state.selectedRoute?.asRoutePreview()
            ?: state.intermediateStopsRoute?.asRoutePreview()
            ?: state.intermediateStopRoute?.asRoutePreview()
            ?: state.baseRoute
    }

    fun refreshBackendSystemInfo() = serverConnection.refreshBackendSystemInfo()

    fun updateFavoritePlaceName(value: String) {
        if (
            value.length <= MAX_FAVORITE_PLACE_NAME_LENGTH &&
            value.none { it == '\n' || it == '\r' }
        ) {
            mutableUiState.value = mutableUiState.value.copy(
                favoritePlaceNameInput = value,
                favoritePlaceMessage = null,
            )
        }
    }

    fun saveFavoritePlace() {
        val state = mutableUiState.value
        if (state.isBusy || (state.stage != PlannerStage.FAVORITE_PLACES &&
                state.stage != PlannerStage.OPTIONS)) return
        val name = state.favoritePlaceNameInput.trim()
        val coordinate = state.favoriteDraftCoordinate
        val editingId = state.editingFavoritePlaceId
        if (editingId == PARKING_PLACE_ID) return
        when {
            coordinate == null -> {
                mutableUiState.value = state.copy(
                    favoritePlaceMessage = "Scegli prima una posizione da salvare.",
                )
                return
            }
            name.isEmpty() -> {
                mutableUiState.value = state.copy(
                    favoritePlaceMessage = "Inserisci un nome per il luogo preferito.",
                )
                return
            }
            state.favoritePlaces.any {
                it.id != editingId && it.name.trim().equals(name, ignoreCase = true)
            } -> {
                mutableUiState.value = state.copy(
                    favoritePlaceMessage = "Esiste già un luogo preferito con questo nome.",
                )
                return
            }
        }
        try {
            val edited = state.favoritePlaces.firstOrNull { it.id == editingId && it.location == coordinate }
            val places = favoritePlaceRepository.save(
                edited?.copy(name = name) ?: FavoritePlace(
                    id = editingId ?: UUID.randomUUID().toString(),
                    name = name,
                    location = coordinate,
                    providerLocation = providerLocations.find(coordinate),
                    originUnverified = providerLocations.isOriginUnknown(coordinate),
                ),
            )
            mutableUiState.value = state.copy(
                favoritePlaces = places,
                favoritePlaceNameInput = "",
                editingFavoritePlaceId = null,
                favoriteDraftCoordinate = state.favoriteCandidate(state.favoritePlaceTarget),
                favoritePlaceMessage = null,
            )
        } catch (_: IllegalArgumentException) {
            mutableUiState.value = state.copy(
                favoritePlaceMessage = "Non è possibile salvare altri luoghi preferiti.",
            )
        } catch (_: IllegalStateException) {
            mutableUiState.value = state.copy(
                favoritePlaceMessage = "Impossibile salvare il luogo preferito sul dispositivo.",
            )
        }
    }

    fun editFavoritePlace(placeId: String) {
        val state = mutableUiState.value
        if (state.isBusy || (state.stage != PlannerStage.FAVORITE_PLACES &&
                state.stage != PlannerStage.OPTIONS)) return
        val place = state.favoritePlaces.firstOrNull { it.id == placeId } ?: return
        mutableUiState.value = state.copy(
            favoritePlaceNameInput = place.name,
            editingFavoritePlaceId = place.id,
            // A place without a coordinate takes the one that is selected now, for example by a search.
            favoriteDraftCoordinate = place.location ?: state.favoriteCandidate(state.favoritePlaceTarget),
            favoritePlaceMessage = null,
        )
    }

    fun cancelFavoritePlaceEdit() {
        val state = mutableUiState.value
        if (state.isBusy || (state.stage != PlannerStage.FAVORITE_PLACES &&
                state.stage != PlannerStage.OPTIONS)) return
        mutableUiState.value = state.copy(
            favoritePlaceNameInput = "",
            editingFavoritePlaceId = null,
            favoriteDraftCoordinate = state.favoriteCandidate(state.favoritePlaceTarget),
            favoritePlaceMessage = null,
        )
    }

    fun deleteFavoritePlace(placeId: String) {
        val state = mutableUiState.value
        if (state.isBusy || (state.stage != PlannerStage.FAVORITE_PLACES &&
                state.stage != PlannerStage.OPTIONS)) return
        try {
            mutableUiState.value = state.copy(
                favoritePlaces = favoritePlaceRepository.delete(placeId),
                favoritePlaceNameInput = if (state.editingFavoritePlaceId == placeId) {
                    ""
                } else {
                    state.favoritePlaceNameInput
                },
                editingFavoritePlaceId = state.editingFavoritePlaceId.takeUnless {
                    it == placeId
                },
                favoriteDraftCoordinate = if (state.editingFavoritePlaceId == placeId) {
                    state.favoriteCandidate(state.favoritePlaceTarget)
                } else {
                    state.favoriteDraftCoordinate
                },
                favoritePlaceMessage = null,
            )
        } catch (_: IllegalStateException) {
            mutableUiState.value = state.copy(
                favoritePlaceMessage = "Impossibile eliminare il luogo preferito.",
            )
        }
    }

    fun selectFavoritePlace(placeId: String) {
        val state = mutableUiState.value
        if (state.stage != PlannerStage.FAVORITE_PLACES || state.isBusy) return
        val place = state.favoritePlaces.firstOrNull { it.id == placeId }
            ?.withoutExpiredLocation(clock.millis()) ?: return
        val location = place.location
        when {
            place.originUnverified -> mutableUiState.value = state.copy(favoriteOriginQuestion = place)
            location != null -> useFavoritePlace(place, location)
            place.providerLocation != null -> renewFavoritePlace(place, place.providerLocation.placeId)
            else -> mutableUiState.value = state.copy(favoritePlaceMessage = FAVORITE_WITHOUT_LOCATION)
        }
    }

    /** The user knows whether an older favorite came from a search, whose coordinate cannot be kept. */
    fun answerFavoriteOrigin(fromSearch: Boolean) {
        val state = mutableUiState.value
        val place = state.favoriteOriginQuestion ?: return
        val answered = place.copy(
            location = place.location.takeUnless { fromSearch },
            originUnverified = false,
        )
        try {
            mutableUiState.value = state.copy(
                favoritePlaces = favoritePlaceRepository.save(answered),
                favoriteOriginQuestion = null,
            )
        } catch (_: IllegalStateException) {
            mutableUiState.value = state.copy(
                favoriteOriginQuestion = null,
                favoritePlaceMessage = "Impossibile salvare il luogo preferito sul dispositivo.",
            )
            return
        }
        selectFavoritePlace(place.id)
    }

    fun dismissFavoriteOrigin() {
        mutableUiState.value = mutableUiState.value.copy(favoriteOriginQuestion = null)
    }

    /** The coordinate has expired: read it again from the place ID that Google lets the app keep. */
    private fun renewFavoritePlace(place: FavoritePlace, googlePlaceId: String) {
        mutableUiState.value = mutableUiState.value.copy(
            operation = PlannerOperation.PLACE_RESOLUTION, favoritePlaceMessage = null)
        destinationSearchJob?.cancel()
        destinationSearchJob = viewModelScope.launch {
            val message = try {
                val located = routingRepository.locatePlace(googlePlaceId)
                if (located == null) FAVORITE_WITHOUT_LOCATION
                else {
                    val renewed = place.copy(
                        location = located.second,
                        providerLocation = ProviderLocation(located.first, clock.millis()),
                    )
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null, favoritePlaces = favoritePlaceRepository.save(renewed))
                    if (mutableUiState.value.stage == PlannerStage.FAVORITE_PLACES) {
                        useFavoritePlace(renewed, located.second)
                    }
                    return@launch
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                if (error.failure == RoutePreviewFailure.NETWORK) {
                    "Serve la connessione per aggiornare la posizione di questo luogo."
                } else error.failure.placeSearchMessage()
            } catch (_: Exception) {
                "Impossibile aggiornare la posizione di questo luogo."
            }
            mutableUiState.value = mutableUiState.value.copy(operation = null, favoritePlaceMessage = message)
        }
    }

    private fun useFavoritePlace(place: FavoritePlace, location: Coordinate) {
        val state = mutableUiState.value
        place.providerLocation?.let { providerLocations.remember(location, it) }
        when (state.favoritePlaceTarget) {
            RouteEndpoint.ORIGIN -> mutableUiState.value = state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                originLatitudeInput = location.latitude.toCoordinateInput(),
                originLongitudeInput = location.longitude.toCoordinateInput(),
                originDisplayName = place.name,
                originAttributions = emptyList(),
                originLocationMethod = RouteLocationMethod.FAVORITES,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                favoritePlaceNameInput = "",
                editingFavoritePlaceId = null,
                favoriteDraftCoordinate = null,
                message = null,
            )
            RouteEndpoint.DESTINATION -> mutableUiState.value = state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                destinationLatitudeInput = location.latitude.toCoordinateInput(),
                destinationLongitudeInput = location.longitude.toCoordinateInput(),
                destinationDisplayName = place.name,
                destinationAttributions = emptyList(),
                destinationLocationMethod = RouteLocationMethod.FAVORITES,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                favoritePlaceNameInput = "",
                editingFavoritePlaceId = null,
                favoriteDraftCoordinate = null,
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> previewIntermediateCoordinate(
                coordinate = location,
                method = RouteLocationMethod.FAVORITES,
                privateDisplayName = place.name,
            )
        }
    }

    fun updateFollowLocation(location: NavigationLocation) {
        val state = mutableUiState.value
        mutableUiState.value = state.copy(
            followLocation = location,
            message = if (state.stage == PlannerStage.FOLLOW && state.message.isGpsMessage()) {
                null
            } else {
                state.message
            },
        )
    }

    fun followLocationUnavailable() {
        val state = mutableUiState.value
        if (state.stage == PlannerStage.FOLLOW) {
            mutableUiState.value = state.copy(
                followLocation = null,
                message = "Segnale GPS non disponibile. Verifica localizzazione e permessi.",
            )
        }
    }

    fun selectCoordinateInput(endpoint: RouteEndpoint) {
        if (mutableUiState.value.isBusy) return
        mutableUiState.value = when (endpoint) {
            RouteEndpoint.ORIGIN -> mutableUiState.value.copy(
                originLocationMethod = RouteLocationMethod.COORDINATES,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                originAttributions = emptyList(),
                routeInputsDirty = true,
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> mutableUiState.value.copy(
                intermediateStopLocationMethod = RouteLocationMethod.COORDINATES,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                intermediateStopAttributions = emptyList(),
                routeInputsDirty = true,
                message = null,
            )
            RouteEndpoint.DESTINATION -> mutableUiState.value.copy(
                destinationLocationMethod = RouteLocationMethod.COORDINATES,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                destinationAttributions = emptyList(),
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun openMapPointPicker(endpoint: RouteEndpoint) {
        val state = mutableUiState.value
        if (state.isBusy) return
        if (endpoint == RouteEndpoint.INTERMEDIATE_STOP) {
            destinationSearchJob?.cancel()
            destinationSearchJob = null
            pendingIntermediateResolution = null
            pendingIntermediateDraft = null
        }
        val existing = when (endpoint) {
            RouteEndpoint.ORIGIN -> state.originCoordinateOrNull()
            RouteEndpoint.INTERMEDIATE_STOP -> state.editingIntermediateStopId?.let { id ->
                state.plannedIntermediateStops.firstOrNull { it.id == id }?.location
            }
            RouteEndpoint.DESTINATION -> state.destinationCoordinateOrNull()
        }
        mutableUiState.value = state.copy(
            stage = PlannerStage.MAP_POINT_PICKER,
            mapPickerTarget = endpoint,
            mapPickerCoordinate = existing ?: state.followLocation?.coordinate ?: state.activeOrigin,
            pendingIntermediateStopCoordinate = if (endpoint == RouteEndpoint.INTERMEDIATE_STOP) {
                null
            } else {
                state.pendingIntermediateStopCoordinate
            },
            pendingIntermediateStopsRoute = if (endpoint == RouteEndpoint.INTERMEDIATE_STOP) {
                null
            } else {
                state.pendingIntermediateStopsRoute
            },
            message = null,
        )
    }

    fun updateMapPickerCoordinate(coordinate: Coordinate) {
        if (mutableUiState.value.stage != PlannerStage.MAP_POINT_PICKER) return
        mutableUiState.value = mutableUiState.value.copy(
            mapPickerCoordinate = coordinate,
            message = null,
        )
    }

    fun confirmMapPointPicker() {
        val state = mutableUiState.value
        val target = state.mapPickerTarget ?: return
        val coordinate = state.mapPickerCoordinate ?: return
        when (target) {
            RouteEndpoint.ORIGIN -> mutableUiState.value = state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                originLatitudeInput = coordinate.latitude.toCoordinateInput(),
                originLongitudeInput = coordinate.longitude.toCoordinateInput(),
                originDisplayName = "Punto selezionato sulla mappa",
                originAttributions = emptyList(),
                originLocationMethod = RouteLocationMethod.COORDINATES,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                mapPickerTarget = null,
                message = null,
            )
            RouteEndpoint.DESTINATION -> mutableUiState.value = state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                destinationLatitudeInput = coordinate.latitude.toCoordinateInput(),
                destinationLongitudeInput = coordinate.longitude.toCoordinateInput(),
                destinationDisplayName = "Punto selezionato sulla mappa",
                destinationAttributions = emptyList(),
                destinationLocationMethod = RouteLocationMethod.COORDINATES,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                mapPickerTarget = null,
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> {
                eventLogger(
                    "intermediate map selection confirmed: " +
                        "committed_stops=${state.plannedIntermediateStops.size}",
                )
                previewIntermediateCoordinate(
                    coordinate = coordinate,
                    method = RouteLocationMethod.COORDINATES,
                    privateDisplayName = coordinate.toStopCoordinateLabel(),
                    allowTimeLimitOverride = true,
                )
            }
        }
    }

    fun openPlaceSearch(endpoint: RouteEndpoint) {
        if (!requirePlaceSearchServer(allowOffline = true)) return
        if (!mutableUiState.value.isBusy) {
            val state = mutableUiState.value
            eventLogger(
                "place_search opened: target=${endpoint.name.lowercase()} " +
                    "route_available=${state.baseRoute != null} " +
                    "committed_stops=${state.plannedIntermediateStops.size}",
            )
            pendingIntermediateResolution = null
            mutableUiState.value = state.copy(
                stage = PlannerStage.DESTINATION_SEARCH,
                placeSearchTarget = endpoint,
                placeSearchIntent = when (endpoint) {
                    RouteEndpoint.ORIGIN -> DestinationSearchIntent.ORIGIN_SEARCH
                    RouteEndpoint.INTERMEDIATE_STOP -> {
                        DestinationSearchIntent.ADD_STOP_ALONG_ROUTE
                    }
                    RouteEndpoint.DESTINATION -> DestinationSearchIntent.DESTINATION_SEARCH
                },
                originCurrentLocationStatus = if (endpoint == RouteEndpoint.ORIGIN) {
                    CurrentLocationAcquisitionStatus.IDLE
                } else {
                    state.originCurrentLocationStatus
                },
                destinationCurrentLocationStatus = if (endpoint == RouteEndpoint.DESTINATION) {
                    CurrentLocationAcquisitionStatus.IDLE
                } else {
                    state.destinationCurrentLocationStatus
                },
                intermediateStopCurrentLocationStatus =
                    if (endpoint == RouteEndpoint.INTERMEDIATE_STOP) {
                        CurrentLocationAcquisitionStatus.IDLE
                    } else {
                        state.intermediateStopCurrentLocationStatus
                    },
                placeSearchQuery = "",
                placeSearchResults = emptyList(),
                destinationSuggestions = emptyList(),
                destinationSearchSessionId = UUID.randomUUID().toString(),
                destinationSearchRevision = 0,
                alongRouteSearchResults = null,
                pendingResolvedDestination = null,
                pendingDestinationSuggestion = null,
                pendingIntermediateStopRoute = null,
                placeSearchSource = PlaceSearchSource.LIVE,
                placeSearchCachedAtEpochMillis = null,
                message = null,
            )
        }
    }

    fun openDestinationSearch() = openPlaceSearch(RouteEndpoint.DESTINATION)

    fun acceptVoiceQuery(spoken: String) {
        if (!requirePlaceSearchServer(allowOffline = true)) return
        val previous = mutableUiState.value
        if (previous.stage != PlannerStage.DESTINATION_SEARCH ||
            (previous.isBusy && previous.operation != PlannerOperation.PLACE_SEARCH)) return
        val query = ItalianVoiceQuery.normalize(spoken)
        val favorites = FavoriteVoiceResolver.resolve(spoken, favoritePlaceRepository.load())
        if (query.isBlank() && favorites.candidates.isEmpty() && !favorites.explicitFavoriteRequest) return
        destinationSearchJob?.cancel()
        mutableUiState.value = previous.copy(operation = null,
            destinationSearchRevision = previous.destinationSearchRevision + 1)
        val state = mutableUiState.value
        if (favorites.candidates.isNotEmpty() || favorites.explicitFavoriteRequest) {
            destinationSearchJob?.cancel()
            openFavoritePlaces(state.placeSearchTarget)
            val choices = favorites.selected?.let(::listOf) ?: favorites.candidates
            mutableUiState.value = mutableUiState.value.copy(
                favoritePlaces = choices.ifEmpty { mutableUiState.value.favoritePlaces },
                message = if (choices.isEmpty()) {
                    "Non ho riconosciuto il nome del preferito. Sceglilo dall’elenco dei luoghi salvati."
                } else {
                    "Conferma quale preferito usare."
                },
            )
            return
        }
        val requestedFuel = ItalianVoiceQuery.requestedFuel(query)
        if (requestedFuel != null) {
            destinationSearchJob?.cancel()
            mutableUiState.value = state.copy(operation = null, destinationSuggestions = emptyList(),
                destinationSearchRevision = state.destinationSearchRevision + 1)
            if (requestedFuel !in state.effectiveFuels.stopFuels) {
                mutableUiState.value = mutableUiState.value.copy(
                    message = state.effectiveFuels.stopFuels.joinToString(" e ") { it.abbreviation }
                        .let { "Carburante in uso: $it. Puoi cambiarlo in Impostazioni." },
                )
            } else if (state.routeTravelMode == RouteTravelMode.DRIVING && state.baseRoute != null && !state.routeInputsDirty) {
                cngSelectionReturnsToStops = state.placeSearchTarget == RouteEndpoint.INTERMEDIATE_STOP
                openAddStop(requestedFuel)
            } else {
                mutableUiState.value = mutableUiState.value.copy(
                    message = "Per aggiungere una sosta carburante, imposta prima un percorso in auto e scegli Aggiungi tappe.")
            }
            return
        }
        updatePlaceSearchQuery(query, refresh = true)
    }

    fun updatePlaceSearchQuery(value: String) = updatePlaceSearchQuery(value, refresh = false)

    private fun updatePlaceSearchQuery(value: String, refresh: Boolean) {
        if (!requirePlaceSearchServer(allowOffline = true)) return
        if (value.length <= 200 && (refresh || value != mutableUiState.value.placeSearchQuery)) {
            val nextRevision = mutableUiState.value.destinationSearchRevision + 1
            mutableUiState.value = mutableUiState.value.copy(
                placeSearchQuery = value,
                destinationSearchRevision = nextRevision,
                destinationSuggestions = emptyList(),
                pendingResolvedDestination = null,
                pendingDestinationSuggestion = null,
                pendingIntermediateStopRoute = null,
                alongRouteSearchResults = null,
                message = null,
            )
            scheduleDestinationSuggestions(immediate = false)
        }
    }

    fun searchDestinations() {
        if (!requirePlaceSearchServer(allowOffline = true)) return
        val state = mutableUiState.value
        if (state.isBusy) return
        mutableUiState.value = state.copy(
            destinationSearchRevision = state.destinationSearchRevision + 1,
            destinationSuggestions = emptyList(),
            alongRouteSearchResults = null,
            pendingDestinationSuggestion = null,
            pendingResolvedDestination = null,
            message = null,
        )
        scheduleDestinationSuggestions(immediate = true, fullSearch = true)
    }

    fun loadMoreAlongRouteResults() {
        if (!requirePlaceSearchServer()) return
        val state = mutableUiState.value
        val search = state.alongRouteSearchResults ?: return
        val cursor = search.nextPageCursor ?: return
        val context = state.alongRouteContext() ?: return
        if (
            state.isBusy || context.routeId != search.routeId ||
            context.routeRevision != search.routeRevision
        ) return
        destinationSearchJob = viewModelScope.launch {
            mutableUiState.value = state.copy(operation = PlannerOperation.PLACE_SEARCH)
            try {
                val page = routingRepository.searchAlongRoute(
                    AlongRouteSearchRequest(
                        query = state.placeSearchQuery.trim(),
                        sessionId = search.sessionId,
                        revision = search.revision,
                        route = context,
                        pageCursor = cursor,
                        fullSearch = search.mode == "global_specific",
                    ),
                )
                val latest = mutableUiState.value
                if (
                    !onlinePlaceSearch.value ||
                    latest.destinationSearchSessionId != page.sessionId ||
                    latest.destinationSearchRevision != page.revision ||
                    latest.alongRouteContext()?.routeId != page.routeId
                ) return@launch
                val combined = (latest.destinationSuggestions + page.results)
                    .distinctBy(DestinationSuggestion::id)
                mutableUiState.value = latest.copy(
                    operation = null,
                    destinationSuggestions = combined,
                    alongRouteSearchResults = page.copy(results = combined),
                    message = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.placeSearchMessage(),
                )
            }
        }
    }

    private fun scheduleDestinationSuggestions(
        immediate: Boolean,
        fullSearch: Boolean = false,
    ) {
        destinationSearchJob?.cancel()
        if (!requirePlaceSearchServer(allowOffline = true)) return
        val snapshot = mutableUiState.value
        val query = snapshot.placeSearchQuery.trim()
        if (query.count { !it.isWhitespace() } < BuildConfig.DESTINATION_SEARCH_MIN_CHARS) {
            mutableUiState.value = snapshot.copy(
                operation = null,
                destinationSuggestions = emptyList(),
                message = if (query.isEmpty()) {
                    null
                } else {
                    "Digita almeno ${BuildConfig.DESTINATION_SEARCH_MIN_CHARS} caratteri."
                },
            )
            return
        }
        val sessionId = snapshot.destinationSearchSessionId ?: return
        val revision = snapshot.destinationSearchRevision
        destinationSearchJob = viewModelScope.launch {
            if (!immediate) delay(BuildConfig.DESTINATION_SEARCH_DEBOUNCE_MS)
            if (!requirePlaceSearchServer(allowOffline = true)) return@launch
            val current = mutableUiState.value
            if (
                current.destinationSearchSessionId != sessionId ||
                current.destinationSearchRevision != revision ||
                current.placeSearchQuery.trim() != query
            ) return@launch
            mutableUiState.value = current.copy(
                operation = PlannerOperation.PLACE_SEARCH,
                destinationSuggestions = emptyList(),
                message = null,
            )
            try {
                val alongRoute = current.placeSearchIntent ==
                    DestinationSearchIntent.ADD_STOP_ALONG_ROUTE
                if (!onlinePlaceSearch.value) {
                    showOfflinePlaceResults(current, query, sessionId, revision, alongRoute)
                    return@launch
                }
                val routeContext = if (alongRoute) current.alongRouteContext() else null
                if (alongRoute && routeContext == null) {
                    mutableUiState.value = current.copy(
                        operation = null,
                        message = "Calcola prima un percorso.",
                    )
                    return@launch
                }
                val alongResults = if (alongRoute) {
                    eventLogger(
                        "along_route dispatch: revision=$revision " +
                            "route_revision=${routeContext?.routeRevision ?: -1} " +
                            "legs=${routeContext?.legs?.size ?: 0} " +
                            "waypoints=${routeContext?.remainingWaypoints?.size ?: 0} " +
                            "full_search=$fullSearch",
                    )
                    routingRepository.searchAlongRoute(
                        AlongRouteSearchRequest(
                            query = query,
                            sessionId = sessionId,
                            revision = revision,
                            route = routeContext,
                            fullSearch = fullSearch,
                        ),
                    )
                } else {
                    null
                }
                val ordinaryResults = if (!alongRoute) {
                    val searchOrigin = placeSearchOrigin(current)
                    routingRepository.suggestDestinations(
                        DestinationSuggestRequest(
                            query = query,
                            sessionId = sessionId,
                            revision = revision,
                            intent = current.placeSearchIntent,
                            // Autocomplete remains relevance-oriented even with an origin/bias and
                            // can omit the closest category results. A settled query and an explicit
                            // submit therefore share the same localized Text Search contract.
                            operation = org.compass.cng.domain.model
                                .DestinationSearchOperation.TEXT_SEARCH,
                            context = DestinationSearchContext(
                                location = searchOrigin,
                                biasRadiusMeters = searchOrigin?.let { 25_000.0 },
                            ),
                        ),
                    )
                } else null
                val resultSessionId = alongResults?.sessionId ?: ordinaryResults!!.sessionId
                val resultRevision = alongResults?.revision ?: ordinaryResults!!.revision
                val resultItems = alongResults?.results ?: ordinaryResults!!.results
                val latest = mutableUiState.value
                if (
                    !onlinePlaceSearch.value ||
                    latest.destinationSearchSessionId != resultSessionId ||
                    latest.destinationSearchRevision != resultRevision ||
                    (alongResults != null && latest.alongRouteContext()?.let {
                        it.routeId != alongResults.routeId ||
                            it.routeRevision != alongResults.routeRevision
                    } != false)
                ) return@launch
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    destinationSuggestions = resultItems,
                    alongRouteSearchResults = alongResults,
                    message = if (resultItems.isEmpty()) {
                        if (alongRoute) "Nessun risultato trovato lungo questo percorso."
                        else "Nessun luogo trovato."
                    } else null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                eventLogger(
                    "place_search failed: target=${current.placeSearchTarget.name.lowercase()} " +
                        "revision=$revision failure=${error.failure.name.lowercase()}",
                )
                if (error.failure == RoutePreviewFailure.AUTHENTICATION) {
                    openServerConnectionForFailure(
                        message = error.failure.placeSearchMessage(),
                        returnStage = PlannerStage.CONFIGURE_ROUTE,
                    )
                } else {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = error.failure.placeSearchMessage(),
                    )
                }
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = "Ricerca destinazione non disponibile.",
                )
            }
        }
    }

    private fun recentSearchGps(state: RoutePlannerUiState): Coordinate? = state.followLocation
        ?.takeIf { FollowLocationPolicy.canBiasSearch(it, clock.millis()) }
        ?.coordinate

    private fun placeSearchOrigin(state: RoutePlannerUiState): Coordinate? = when (state.placeSearchTarget) {
        RouteEndpoint.ORIGIN -> recentSearchGps(state)
        RouteEndpoint.DESTINATION -> state.originCoordinateOrNull()
            .takeIf { state.originLocationMethod != null }
            ?: recentSearchGps(state)
        RouteEndpoint.INTERMEDIATE_STOP -> null
    }

    /** Server unreachable: search only installed streets/localities; along-route needs the server. */
    private suspend fun showOfflinePlaceResults(
        current: RoutePlannerUiState,
        query: String,
        sessionId: String,
        revision: Int,
        alongRoute: Boolean,
    ) {
        if (alongRoute) {
            mutableUiState.value = mutableUiState.value.copy(
                operation = null,
                message = OFFLINE_ALONG_ROUTE_SEARCH_MESSAGE,
            )
            return
        }
        val matches = offlinePlaceSearch(query, placeSearchOrigin(current) ?: recentSearchGps(current))
        val latest = mutableUiState.value
        if (
            latest.destinationSearchSessionId != sessionId ||
            latest.destinationSearchRevision != revision
        ) return
        eventLogger("place_search offline: revision=$revision results=${matches.size}")
        val results = matches.mapIndexed { rank, match -> match.toDestinationSuggestion(rank) }
        mutableUiState.value = latest.copy(
            operation = null,
            destinationSuggestions = results,
            alongRouteSearchResults = null,
            message = if (results.isEmpty()) OFFLINE_PLACE_SEARCH_EMPTY_MESSAGE else null,
        )
    }

    /** Offline results already carry their coordinate: no provider resolution is needed. */
    private fun selectOfflineSuggestion(snapshot: RoutePlannerUiState, suggestion: DestinationSuggestion) {
        val location = suggestion.location ?: return
        val sessionId = snapshot.destinationSearchSessionId ?: return
        destinationSearchJob?.cancel()
        val address = listOfNotNull(suggestion.title, suggestion.subtitle).joinToString(", ")
        val resolved = ResolvedDestination(
            sessionId = sessionId,
            revision = snapshot.destinationSearchRevision,
            selection = ResolvedDestinationSelection(
                provider = OFFLINE_PLACE_PROVIDER,
                providerRef = suggestion.providerRef,
                formattedAddress = address,
                addressComponents = emptyList(),
                normalizedAddress = NormalizedAddress(
                    street = suggestion.title.takeIf { suggestion.kind == DestinationKind.ADDRESS },
                    streetNumber = null,
                    locality = suggestion.subtitle,
                    province = null,
                    region = null,
                    postalCode = null,
                    country = "IT",
                ),
                location = location,
                kind = suggestion.kind,
                attribution = listOf(OFFLINE_PLACE_ATTRIBUTION),
                fieldSources = emptyMap(),
            ),
            navigationTarget = NavigationTarget(location, providerRef = null, mapLabel = suggestion.title),
        )
        mutableUiState.value = snapshot.copy(pendingDestinationSuggestion = suggestion, message = null)
        acceptResolvedDestination(resolved)
    }

    fun selectDestinationSuggestion(suggestion: DestinationSuggestion) {
        val offlineSuggestion = suggestion.provider == OFFLINE_PLACE_PROVIDER
        if (!requirePlaceSearchServer(allowOffline = offlineSuggestion)) return
        val snapshot = mutableUiState.value
        if (snapshot.operation != null || suggestion !in snapshot.destinationSuggestions) return
        if (offlineSuggestion) {
            selectOfflineSuggestion(snapshot, suggestion)
            return
        }
        val sessionId = snapshot.destinationSearchSessionId ?: return
        val revision = snapshot.destinationSearchRevision
        destinationSearchJob?.cancel()
        destinationSearchJob = viewModelScope.launch {
            mutableUiState.value = snapshot.copy(
                operation = PlannerOperation.PLACE_RESOLUTION,
                pendingDestinationSuggestion = suggestion,
                message = null,
            )
            try {
                val alongRouteSearch = snapshot.alongRouteSearchResults
                val resolved = if (
                    snapshot.placeSearchIntent == DestinationSearchIntent.ADD_STOP_ALONG_ROUTE
                ) {
                    if (alongRouteSearch == null) return@launch
                    val currentRoute = snapshot.alongRouteContext()?.takeIf {
                        it.routeId == alongRouteSearch.routeId &&
                            it.routeRevision == alongRouteSearch.routeRevision
                    } ?: return@launch
                    routingRepository.resolveAlongRoute(
                        alongRouteSearch,
                        suggestion,
                        currentRoute,
                    )
                } else {
                    routingRepository.resolveDestination(sessionId, revision, suggestion)
                }
                val latest = mutableUiState.value
                if (
                    !onlinePlaceSearch.value ||
                    latest.destinationSearchSessionId != resolved.sessionId ||
                    latest.destinationSearchRevision != resolved.revision ||
                    latest.pendingDestinationSuggestion?.id != suggestion.id ||
                    (alongRouteSearch != null && latest.alongRouteContext()?.let {
                        it.routeId != alongRouteSearch.routeId ||
                            it.routeRevision != alongRouteSearch.routeRevision
                    } != false)
                ) return@launch
                if (resolved.selection.formattedAddress == null && !suggestion.needsPlaceCard) {
                    mutableUiState.value = latest.copy(
                        operation = null,
                        pendingResolvedDestination = resolved,
                        message = "Indirizzo completo non disponibile. Conferma l'uso delle sole coordinate.",
                    )
                } else {
                    acceptResolvedDestination(resolved)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.placeSearchMessage(),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = "Impossibile risolvere la destinazione selezionata.",
                )
            }
        }
    }

    fun confirmCoordinateOnlyDestination() {
        if (!requirePlaceSearchServer()) return
        mutableUiState.value.pendingResolvedDestination?.let(::acceptResolvedDestination)
    }

    private fun acceptResolvedDestination(resolved: ResolvedDestination) {
        if (resolved.selection.provider != OFFLINE_PLACE_PROVIDER) {
            providerLocations.remember(
                resolved.navigationTarget.location,
                ProviderLocation(resolved.selection.providerRef, clock.millis()),
            )
        }
        if (mutableUiState.value.placeSearchTarget == RouteEndpoint.INTERMEDIATE_STOP) {
            previewIntermediateStop(resolved)
        } else {
            applyResolvedDestination(resolved)
        }
    }

    private fun previewIntermediateStop(resolved: ResolvedDestination) {
        val coordinate = resolved.navigationTarget.location
        val selectedSuggestion = mutableUiState.value.pendingDestinationSuggestion
        // The label reaches the map and the saved route, where names and addresses from Google are not allowed.
        val displayName = if (resolved.selection.provider == OFFLINE_PLACE_PROVIDER) {
            selectedSuggestion?.title?.takeIf(String::isNotBlank)
                ?: resolved.selection.formattedAddress
                ?: coordinate.toStopCoordinateLabel()
        } else {
            "Tappa intermedia"
        }
        previewIntermediateCoordinate(
            coordinate = coordinate,
            method = RouteLocationMethod.SEARCH,
            privateDisplayName = displayName,
            resolved = resolved,
            insertionIndex = selectedSuggestion?.insertionLegIndex,
            allowTimeLimitOverride = selectedSuggestion?.searchIntent in
                setOf("specific", "ambiguous") &&
                selectedSuggestion?.withinTimeBudget != true,
        )
    }

    private fun previewIntermediateCoordinate(
        coordinate: Coordinate,
        method: RouteLocationMethod,
        privateDisplayName: String,
        resolved: ResolvedDestination? = null,
        insertionIndex: Int? = null,
        allowTimeLimitOverride: Boolean = false,
    ) {
        val state = mutableUiState.value
        val directRoute = state.baseRoute ?: return
        if (
            state.editingIntermediateStopId == null &&
            state.plannedIntermediateStops.size >= RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS
        ) {
            mutableUiState.value = state.copy(
                operation = null,
                message = "Puoi inserire al massimo " +
                    "${RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS} tappe.",
            )
            return
        }
        val maximumAddedMinutes = state.intermediateStopMaximumAddedMinutesInput.parseDecimal()
        if (maximumAddedMinutes == null || maximumAddedMinutes < 0.0) {
            mutableUiState.value = state.copy(
                operation = null,
                message = "Inserisci un tempo aggiuntivo massimo valido per la tappa.",
            )
            return
        }
        val draft = PlannedIntermediateStop(
            id = state.editingIntermediateStopId ?: UUID.randomUUID().toString(),
            location = coordinate,
            locationMethod = method,
            privateDisplayName = privateDisplayName,
        )
        val proposedStops = state.plannedIntermediateStops.toMutableList().also { stops ->
            val editingIndex = stops.indexOfFirst { it.id == state.editingIntermediateStopId }
            if (editingIndex >= 0) {
                stops[editingIndex] = draft
            } else {
                stops.add(insertionIndex?.coerceIn(0, stops.size) ?: stops.size, draft)
            }
        }
        destinationSearchJob = viewModelScope.launch {
            mutableUiState.value = state.copy(
                operation = PlannerOperation.INTERMEDIATE_STOP_ROUTE,
                pendingResolvedDestination = null,
                pendingDestinationSuggestion = null,
                pendingIntermediateStopCoordinate = coordinate,
                pendingIntermediateInsertionIndex = insertionIndex,
                intermediateStopNameInput = "",
                message = null,
            )
            try {
                val candidateRoute = routingRepository.routeWithIntermediateStops(
                    origin = directRoute.origin,
                    intermediateStops = proposedStops.map(PlannedIntermediateStop::location),
                    destination = directRoute.destination,
                    allowHighways = state.highwaysEnabled,
                    travelMode = state.routeTravelMode,
                )
                val extraDurationSeconds =
                    (candidateRoute.durationSeconds - directRoute.durationSeconds).coerceAtLeast(0.0)
                if (extraDurationSeconds > maximumAddedMinutes * 60.0 && !allowTimeLimitOverride) {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = intermediateStopAddedTimeMessage(
                            extraDurationSeconds = extraDurationSeconds,
                            maximumAddedMinutes = maximumAddedMinutes,
                        ),
                    )
                    return@launch
                }
                pendingIntermediateResolution = resolved
                pendingIntermediateDraft = draft
                mutableUiState.value = mutableUiState.value.copy(
                    stage = PlannerStage.INTERMEDIATE_STOP_PREVIEW,
                    operation = null,
                    pendingIntermediateStopsRoute = candidateRoute,
                    pendingIntermediateStopCoordinate = coordinate,
                    destinationSuggestions = emptyList(),
                    message = if (
                        extraDurationSeconds > maximumAddedMinutes * 60.0 &&
                        !allowTimeLimitOverride
                    ) {
                        "La tappa supera il limite temporale impostato. " +
                            "Conferma l'anteprima per accettarla comunque."
                    } else null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.baseRouteMessage(),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.baseRouteMessage(),
                )
            }
        }
    }

    fun updateIntermediateStopName(value: String) {
        if (value.length <= MAX_FAVORITE_PLACE_NAME_LENGTH && value.none { it == '\n' || it == '\r' }) {
            mutableUiState.value = mutableUiState.value.copy(intermediateStopNameInput = value)
        }
    }

    fun chooseIntermediateStop() {
        val state = mutableUiState.value
        val ownName = state.intermediateStopNameInput.trim()
        val draft = pendingIntermediateDraft?.let {
            if (ownName.isEmpty()) it else it.copy(privateDisplayName = ownName)
        } ?: return
        val route = state.pendingIntermediateStopsRoute ?: return
        if (state.stage != PlannerStage.INTERMEDIATE_STOP_PREVIEW || state.isBusy) return
        val stops = state.plannedIntermediateStops.toMutableList().also { current ->
            val editingIndex = current.indexOfFirst { it.id == state.editingIntermediateStopId }
            if (editingIndex >= 0) {
                current[editingIndex] = draft
            } else {
                current.add(
                    state.pendingIntermediateInsertionIndex?.coerceIn(0, current.size)
                        ?: current.size,
                    draft,
                )
            }
        }
        pendingIntermediateResolution = null
        pendingIntermediateDraft = null
        mutableUiState.value = state.copy(
            stage = PlannerStage.INTERMEDIATE_STOPS,
            intermediateStopEnabled = true,
            plannedIntermediateStops = stops,
            intermediateStopsRoute = route,
            editingIntermediateStopId = null,
            pendingIntermediateStopsRoute = null,
            pendingIntermediateStopCoordinate = null,
            pendingIntermediateInsertionIndex = null,
            mapPickerTarget = null,
            routeInputsDirty = false,
            destinationSearchSessionId = null,
            destinationSuggestions = emptyList(),
            message = null,
        ).withMapSafeSearchLabels()
    }

    private fun applyResolvedDestination(resolved: ResolvedDestination) {
        val state = mutableUiState.value
        val coordinate = resolved.navigationTarget.location
        // With Places UI Kit the app never receives the place's name, so it keeps the user's own words.
        val selectionLabel = resolved.selection.formattedAddress
            ?: state.placeSearchQuery.trim().takeIf { state.pendingDestinationSuggestion?.needsPlaceCard == true }
            ?: "${coordinate.latitude.toCoordinateInput()}, ${coordinate.longitude.toCoordinateInput()}"
        mutableUiState.value = when (state.placeSearchTarget) {
            RouteEndpoint.ORIGIN -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                operation = null,
                originLatitudeInput = coordinate.latitude.toCoordinateInput(),
                originLongitudeInput = coordinate.longitude.toCoordinateInput(),
                originDisplayName = selectionLabel,
                originAttributions = resolved.selection.attribution,
                originLocationMethod = RouteLocationMethod.SEARCH,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                destinationSuggestions = emptyList(),
                pendingResolvedDestination = null,
                pendingDestinationSuggestion = null,
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                operation = null,
                intermediateStopLatitudeInput = coordinate.latitude.toCoordinateInput(),
                intermediateStopLongitudeInput = coordinate.longitude.toCoordinateInput(),
                intermediateStopDisplayName = selectionLabel,
                intermediateStopAttributions = resolved.selection.attribution,
                intermediateStopLocationMethod = RouteLocationMethod.SEARCH,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                destinationSuggestions = emptyList(),
                pendingResolvedDestination = null,
                pendingDestinationSuggestion = null,
                message = null,
            )
            RouteEndpoint.DESTINATION -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                operation = null,
                destinationLatitudeInput = coordinate.latitude.toCoordinateInput(),
                destinationLongitudeInput = coordinate.longitude.toCoordinateInput(),
                destinationDisplayName = selectionLabel,
                destinationAttributions = resolved.selection.attribution,
                destinationLocationMethod = RouteLocationMethod.SEARCH,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                destinationSuggestions = emptyList(),
                pendingResolvedDestination = null,
                pendingDestinationSuggestion = null,
                message = null,
            )
        }
    }

    fun selectDestination(result: PlaceSearchResult) {
        val state = mutableUiState.value
        val draftOrigin = parseCoordinate(
            latitudeInput = state.originLatitudeInput,
            longitudeInput = state.originLongitudeInput,
            label = "partenza",
        ).coordinate ?: state.activeOrigin
        loadBaseRoute(
            origin = draftOrigin,
            destination = result.location,
            originDisplayName = state.originDisplayName,
            destinationDisplayName = result.displayName,
        )
    }

    fun selectPlace(result: PlaceSearchResult) {
        val state = mutableUiState.value
        mutableUiState.value = when (state.placeSearchTarget) {
            RouteEndpoint.ORIGIN -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                originLatitudeInput = result.location.latitude.toCoordinateInput(),
                originLongitudeInput = result.location.longitude.toCoordinateInput(),
                originDisplayName = result.displayName,
                originAttributions = emptyList(),
                originLocationMethod = RouteLocationMethod.SEARCH,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                placeSearchResults = emptyList(),
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                intermediateStopLatitudeInput = result.location.latitude.toCoordinateInput(),
                intermediateStopLongitudeInput = result.location.longitude.toCoordinateInput(),
                intermediateStopDisplayName = result.displayName,
                intermediateStopAttributions = emptyList(),
                intermediateStopLocationMethod = RouteLocationMethod.SEARCH,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                placeSearchResults = emptyList(),
                message = null,
            )
            RouteEndpoint.DESTINATION -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                destinationLatitudeInput = result.location.latitude.toCoordinateInput(),
                destinationLongitudeInput = result.location.longitude.toCoordinateInput(),
                destinationDisplayName = result.displayName,
                destinationAttributions = emptyList(),
                destinationLocationMethod = RouteLocationMethod.SEARCH,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                placeSearchResults = emptyList(),
                message = null,
            )
        }
    }

    fun currentLocationRequested(endpoint: RouteEndpoint = RouteEndpoint.ORIGIN) {
        val state = mutableUiState.value
        mutableUiState.value = when (endpoint) {
            RouteEndpoint.ORIGIN -> state.copy(
                currentLocationTarget = endpoint,
                originLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.ACQUIRING,
                routeInputsDirty = true,
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> state.copy(
                currentLocationTarget = endpoint,
                intermediateStopLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.ACQUIRING,
                routeInputsDirty = true,
                message = null,
            )
            RouteEndpoint.DESTINATION -> state.copy(
                currentLocationTarget = endpoint,
                destinationLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.ACQUIRING,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun useCurrentLocation(coordinate: Coordinate) {
        requestJob?.cancel()
        val state = mutableUiState.value
        if (state.currentLocationTarget == RouteEndpoint.INTERMEDIATE_STOP) {
            mutableUiState.value = state.copy(
                currentLocationTarget = null,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.SUCCESS,
                operation = null,
            )
            previewIntermediateCoordinate(
                coordinate = coordinate,
                method = RouteLocationMethod.CURRENT_LOCATION,
                privateDisplayName = "Posizione attuale",
            )
            return
        }
        mutableUiState.value = when (state.currentLocationTarget ?: RouteEndpoint.ORIGIN) {
            RouteEndpoint.ORIGIN -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                operation = null,
                originLatitudeInput = coordinate.latitude.toCoordinateInput(),
                originLongitudeInput = coordinate.longitude.toCoordinateInput(),
                originDisplayName = "Posizione attuale",
                originAttributions = emptyList(),
                originLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.SUCCESS,
                routeInputsDirty = true,
                currentLocationTarget = null,
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> error("handled before endpoint mapping")
            RouteEndpoint.DESTINATION -> state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                operation = null,
                destinationLatitudeInput = coordinate.latitude.toCoordinateInput(),
                destinationLongitudeInput = coordinate.longitude.toCoordinateInput(),
                destinationDisplayName = "Posizione attuale",
                destinationAttributions = emptyList(),
                destinationLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.SUCCESS,
                routeInputsDirty = true,
                currentLocationTarget = null,
                message = null,
            )
        }
    }

    fun useCurrentLocationAsOrigin(coordinate: Coordinate) {
        currentLocationRequested(RouteEndpoint.ORIGIN)
        useCurrentLocation(coordinate)
    }

    fun currentLocationUnavailable() {
        val state = mutableUiState.value
        mutableUiState.value = when (state.currentLocationTarget) {
            RouteEndpoint.ORIGIN -> state.copy(
                originLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.FAILURE,
                currentLocationTarget = null,
                message = null,
            )
            RouteEndpoint.INTERMEDIATE_STOP -> state.copy(
                intermediateStopLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.FAILURE,
                currentLocationTarget = null,
                message = null,
            )
            RouteEndpoint.DESTINATION -> state.copy(
                destinationLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.FAILURE,
                currentLocationTarget = null,
                message = null,
            )
            null -> state.copy(
                message = "Impossibile ottenere la posizione attuale. Verifica GPS e permessi.",
            )
        }
    }

    fun updateOriginLatitude(value: String) {
        if (value.isCoordinateInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                originLatitudeInput = value,
                originDisplayName = "Coordinate personalizzate",
                originLocationMethod = RouteLocationMethod.COORDINATES,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun updateOriginLongitude(value: String) {
        if (value.isCoordinateInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                originLongitudeInput = value,
                originDisplayName = "Coordinate personalizzate",
                originLocationMethod = RouteLocationMethod.COORDINATES,
                originCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun updateDestinationLatitude(value: String) {
        if (value.isCoordinateInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                destinationLatitudeInput = value,
                destinationDisplayName = "Coordinate personalizzate",
                destinationLocationMethod = RouteLocationMethod.COORDINATES,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun updateDestinationLongitude(value: String) {
        if (value.isCoordinateInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                destinationLongitudeInput = value,
                destinationDisplayName = "Coordinate personalizzate",
                destinationLocationMethod = RouteLocationMethod.COORDINATES,
                destinationCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun updateIntermediateStopLatitude(value: String) {
        if (value.isCoordinateInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                intermediateStopLatitudeInput = value,
                intermediateStopDisplayName = "Coordinate personalizzate",
                intermediateStopLocationMethod = RouteLocationMethod.COORDINATES,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun updateIntermediateStopLongitude(value: String) {
        if (value.isCoordinateInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                intermediateStopLongitudeInput = value,
                intermediateStopDisplayName = "Coordinate personalizzate",
                intermediateStopLocationMethod = RouteLocationMethod.COORDINATES,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun updateIntermediateStopMaximumAddedMinutes(value: String) {
        if (value.length <= 8 && value.all { it.isDigit() || it == ',' || it == '.' }) {
            mutableUiState.value = mutableUiState.value.copy(
                intermediateStopMaximumAddedMinutesInput = value,
                routeInputsDirty = true,
                message = null,
            )
        }
    }

    fun addIntermediateStop() {
        val state = mutableUiState.value
        val route = state.baseRoute ?: return
        if (state.isBusy) return
        pendingIntermediateResolution = null
        pendingIntermediateDraft = null
        eventLogger(
            "intermediate_editor opened: committed_stops=${state.plannedIntermediateStops.size} " +
                "enabled_before=${state.intermediateStopEnabled}",
        )
        mutableUiState.value = state.copy(
            stage = PlannerStage.INTERMEDIATE_STOPS,
            intermediateStopsMode = IntermediateStopsMode.ROUTE,
            // Opening the editor does not create a stop. This flag represents only
            // committed itinerary content and must remain false for an empty draft.
            intermediateStopEnabled = state.plannedIntermediateStops.isNotEmpty(),
            intermediateStopMaximumAddedMinutesInput = state
                .intermediateStopMaximumAddedMinutesInput.ifBlank {
                    (route.durationSeconds / 60.0 / DEFAULT_INTERMEDIATE_STOP_TIME_DIVISOR)
                        .toOneDecimalInput()
                },
            editingIntermediateStopId = null,
            pendingIntermediateInsertionIndex = null,
            message = null,
        )
    }

    fun openIntermediateStopsFromNavigation() {
        val navigation = navigationSession.state.value
        val activeRoute = navigation.route ?: return
        val currentOrigin = navigation.rawLocation?.coordinate
            ?: navigation.snappedLocation
            ?: activeRoute.origin
        val futureStops = navigation.futurePlannerStops()
        val state = mutableUiState.value
        requestJob?.cancel()
        navigationSession.pauseForRouteEditing()
        mutableUiState.value = state.copy(
            stage = PlannerStage.INTERMEDIATE_STOPS,
            operation = PlannerOperation.INTERMEDIATE_STOP_ROUTE,
            activeOrigin = currentOrigin,
            activeDestination = activeRoute.destination,
            originLatitudeInput = currentOrigin.latitude.toCoordinateInput(),
            originLongitudeInput = currentOrigin.longitude.toCoordinateInput(),
            destinationLatitudeInput = activeRoute.destination.latitude.toCoordinateInput(),
            destinationLongitudeInput = activeRoute.destination.longitude.toCoordinateInput(),
            originDisplayName = "Posizione attuale",
            originAttributions = emptyList(),
            originLocationMethod = RouteLocationMethod.CURRENT_LOCATION,
            destinationLocationMethod = state.destinationLocationMethod
                ?: RouteLocationMethod.COORDINATES,
            routeInputsDirty = false,
            plannedIntermediateStops = futureStops,
            intermediateStopEnabled = futureStops.isNotEmpty(),
            intermediateStopsMode = IntermediateStopsMode.ROUTE,
            editingIntermediateStopId = null,
            pendingIntermediateStopRoute = null,
            pendingIntermediateStopsRoute = null,
            pendingIntermediateStopCoordinate = null,
            pendingIntermediateInsertionIndex = null,
            predictiveInputStops = null,
            predictiveInputRoute = null,
            rankedStations = null,
            predictiveSuggestion = null,
            pendingStation = null,
            selectedRoute = null,
            selectedItineraryRoute = null,
            summaryEditing = false,
            message = null,
        )
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            try {
                val directRoute = routingRepository.previewRoute(
                    origin = currentOrigin,
                    destination = activeRoute.destination,
                    allowHighways = state.highwaysEnabled,
                    travelMode = activeRoute.travelMode,
                )
                val viaRoute = if (futureStops.isEmpty()) {
                    null
                } else {
                    routingRepository.routeWithIntermediateStops(
                        origin = currentOrigin,
                        intermediateStops = futureStops.map(PlannedIntermediateStop::location),
                        destination = activeRoute.destination,
                        allowHighways = state.highwaysEnabled,
                        travelMode = activeRoute.travelMode,
                    )
                }
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    baseRoute = directRoute,
                    intermediateStopsRoute = viaRoute,
                    intermediateStopMaximumAddedMinutesInput = mutableUiState.value
                        .intermediateStopMaximumAddedMinutesInput.ifBlank {
                            (
                                directRoute.durationSeconds / 60.0 /
                                    DEFAULT_INTERMEDIATE_STOP_TIME_DIVISOR
                                ).toOneDecimalInput()
                        },
                    message = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = "Impossibile preparare il percorso dalla posizione attuale.",
                )
            }
        }
    }

    fun addIntermediateStopForCngPlan() {
        val state = mutableUiState.value
        val route = state.baseRoute ?: return
        if (state.isBusy) return
        pendingIntermediateResolution = null
        pendingIntermediateDraft = null
        mutableUiState.value = state.copy(
            stage = PlannerStage.INTERMEDIATE_STOPS,
            intermediateStopsMode = IntermediateStopsMode.CNG_PLAN,
            intermediateStopEnabled = state.plannedIntermediateStops.isNotEmpty(),
            intermediateStopMaximumAddedMinutesInput = state
                .intermediateStopMaximumAddedMinutesInput.ifBlank {
                    (route.durationSeconds / 60.0 / DEFAULT_INTERMEDIATE_STOP_TIME_DIVISOR)
                        .toOneDecimalInput()
                },
            editingIntermediateStopId = null,
            pendingIntermediateInsertionIndex = null,
            message = null,
        )
    }

    fun beginAddingIntermediateStop() {
        val state = mutableUiState.value
        if (state.stage != PlannerStage.INTERMEDIATE_STOPS || state.isBusy) return
        pendingIntermediateResolution = null
        pendingIntermediateDraft = null
        mutableUiState.value = state.copy(
            editingIntermediateStopId = null,
            pendingIntermediateStopsRoute = null,
            pendingIntermediateStopCoordinate = null,
            pendingIntermediateInsertionIndex = null,
            message = null,
        )
    }

    fun cancelIntermediateStopEdit() = beginAddingIntermediateStop()

    fun addCngIntermediateStop(fuel: FuelType = mutableUiState.value.effectiveFuelType) {
        if (fuel !in mutableUiState.value.effectiveFuels.stopFuels) return
        if (!requireFuelServer(fuel, allowOffline = true)) return
        val state = mutableUiState.value
        if (
            state.stage != PlannerStage.INTERMEDIATE_STOPS ||
            state.intermediateStopsMode != IntermediateStopsMode.ROUTE ||
            state.routeTravelMode != RouteTravelMode.DRIVING ||
            state.baseRoute == null || state.isBusy
        ) return
        if (
            state.editingIntermediateStopId == null &&
            state.plannedIntermediateStops.size >= RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS
        ) {
            mutableUiState.value = state.copy(
                message = "Puoi inserire al massimo " +
                    "${RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS} tappe.",
            )
            return
        }
        cngSelectionReturnsToStops = true
        mutableUiState.value = state.copy(
            stage = PlannerStage.CONFIGURE_CNG,
            workflowMode = CngWorkflowMode.MANUAL,
            manualStopFuel = fuel,
            message = null,
        )
    }

    fun editIntermediateStop(id: String) {
        val state = mutableUiState.value
        if (state.isBusy || state.plannedIntermediateStops.none { it.id == id }) return
        mutableUiState.value = state.copy(
            stage = PlannerStage.INTERMEDIATE_STOPS,
            editingIntermediateStopId = id,
            message = null,
        )
    }

    fun moveIntermediateStop(fromIndex: Int, toIndex: Int) {
        val state = mutableUiState.value
        if (
            fromIndex !in state.plannedIntermediateStops.indices ||
            toIndex !in state.plannedIntermediateStops.indices || fromIndex == toIndex
        ) return
        val reordered = state.plannedIntermediateStops.toMutableList()
        val moved = reordered.removeAt(fromIndex)
        reordered.add(toIndex, moved)
        mutableUiState.value = state.copy(
            plannedIntermediateStops = reordered,
            message = null,
        )
        recalculateReorderedStops(reordered)
    }

    private fun recalculateReorderedStops(stops: List<PlannedIntermediateStop>) {
        val directRoute = mutableUiState.value.baseRoute ?: return
        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            mutableUiState.value = mutableUiState.value.copy(
                operation = PlannerOperation.INTERMEDIATE_STOP_ROUTE,
                message = null,
            )
            try {
                val route = routingRepository.routeWithIntermediateStops(
                    origin = directRoute.origin,
                    intermediateStops = stops.map(PlannedIntermediateStop::location),
                    destination = directRoute.destination,
                    allowHighways = mutableUiState.value.highwaysEnabled,
                    travelMode = directRoute.travelMode,
                )
                if (mutableUiState.value.plannedIntermediateStops.map { it.id } != stops.map { it.id }) {
                    return@launch
                }
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    intermediateStopsRoute = route,
                    message = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.baseRouteMessage(),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.baseRouteMessage(),
                )
            }
        }
    }

    fun deleteIntermediateStop(id: String) {
        val state = mutableUiState.value
        if (state.isBusy) return
        val remaining = state.plannedIntermediateStops.filterNot { it.id == id }
        if (state.stage == PlannerStage.NAVIGATION_PREVIEW) {
            recalculateIntermediateStopsAfterEdit(remaining)
            return
        }
        mutableUiState.value = state.copy(
            plannedIntermediateStops = remaining,
            intermediateStopsRoute = if (remaining.isEmpty()) null else state.intermediateStopsRoute,
            editingIntermediateStopId = null,
            intermediateStopEnabled = remaining.isNotEmpty(),
            message = null,
        )
        if (remaining.isNotEmpty()) recalculateReorderedStops(remaining)
    }

    private fun recalculateIntermediateStopsAfterEdit(
        remaining: List<PlannedIntermediateStop>,
    ) {
        val state = mutableUiState.value
        val directRoute = state.baseRoute ?: return
        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            mutableUiState.value = state.copy(
                operation = PlannerOperation.INTERMEDIATE_STOP_ROUTE,
                message = null,
            )
            try {
                if (remaining.isEmpty()) {
                    val refreshedDirectRoute = routingRepository.previewRoute(
                        directRoute.origin,
                        directRoute.destination,
                        allowHighways = state.highwaysEnabled,
                        travelMode = directRoute.travelMode,
                    )
                    previewNavigation(refreshedDirectRoute.toNavigationRoute())
                    mutableUiState.value = mutableUiState.value.copy(
                        stage = PlannerStage.NAVIGATION_PREVIEW,
                        operation = null,
                        plannedIntermediateStops = emptyList(),
                        baseRoute = refreshedDirectRoute,
                        intermediateStopsRoute = null,
                        intermediateStopEnabled = false,
                        message = null,
                    )
                    showHighwayConfirmationIfNeeded(refreshedDirectRoute)
                } else {
                    val route = routingRepository.routeWithIntermediateStops(
                        origin = directRoute.origin,
                        intermediateStops = remaining.map(PlannedIntermediateStop::location),
                        destination = directRoute.destination,
                        allowHighways = state.highwaysEnabled,
                        travelMode = directRoute.travelMode,
                    )
                    previewNavigation(route.toNavigationRoute(remaining.toNavigationStops()))
                    mutableUiState.value = mutableUiState.value.copy(
                        stage = PlannerStage.NAVIGATION_PREVIEW,
                        operation = null,
                        plannedIntermediateStops = remaining,
                        intermediateStopsRoute = route,
                        intermediateStopEnabled = true,
                        message = null,
                    )
                    showHighwayConfirmationIfNeeded(route.asRoutePreview())
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.baseRouteMessage(),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.baseRouteMessage(),
                )
            }
        }
    }

    fun calculateIntermediateStopsRoute() {
        val state = mutableUiState.value
        if (state.intermediateStopsMode == IntermediateStopsMode.CNG_PLAN && !requireCngServer()) return
        val directRoute = state.baseRoute ?: return
        if (state.isBusy) return
        val routeStops = if (state.intermediateStopsMode == IntermediateStopsMode.CNG_PLAN) {
            state.plannedIntermediateStops.filter { it.staysWhenPlanning(state.effectiveFuelType) }
        } else {
            state.plannedIntermediateStops
        }
        if (routeStops.isEmpty()) {
            if (state.intermediateStopsMode == IntermediateStopsMode.CNG_PLAN) {
                mutableUiState.value = state.copy(
                    stage = PlannerStage.CONFIGURE_PREDICTIVE,
                    plannedIntermediateStops = emptyList(),
                    intermediateStopsRoute = null,
                    intermediateStopEnabled = false,
                    message = null,
                )
                evaluatePredictiveRange()
                return
            }
            previewNavigation(directRoute.toNavigationRoute())
            mutableUiState.value = state.withMapSafeSearchLabels().copy(
                stage = PlannerStage.NAVIGATION_PREVIEW,
                intermediateStopsRoute = null,
                intermediateStopEnabled = false,
                message = null,
            )
            showHighwayConfirmationIfNeeded(directRoute)
            return
        }
        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            mutableUiState.value = state.copy(
                operation = PlannerOperation.INTERMEDIATE_STOP_ROUTE,
                message = null,
            )
            try {
                val route = routingRepository.routeWithIntermediateStops(
                    origin = directRoute.origin,
                    intermediateStops = routeStops.map {
                        it.location
                    },
                    destination = directRoute.destination,
                    allowHighways = state.highwaysEnabled,
                    travelMode = directRoute.travelMode,
                )
                if (state.intermediateStopsMode == IntermediateStopsMode.CNG_PLAN) {
                    mutableUiState.value = mutableUiState.value.copy(
                        stage = PlannerStage.CONFIGURE_PREDICTIVE,
                        operation = null,
                        plannedIntermediateStops = routeStops,
                        intermediateStopsRoute = route,
                        intermediateStopEnabled = true,
                        message = null,
                    )
                    requestJob = null
                    evaluatePredictiveRange()
                    return@launch
                }
                previewNavigation(
                    route.toNavigationRoute(state.plannedIntermediateStops.toNavigationStops()),
                )
                mutableUiState.value = mutableUiState.value.withMapSafeSearchLabels().copy(
                    stage = PlannerStage.NAVIGATION_PREVIEW,
                    operation = null,
                    intermediateStopsRoute = route,
                    message = null,
                )
                showHighwayConfirmationIfNeeded(route.asRoutePreview())
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.baseRouteMessage(),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.baseRouteMessage(),
                )
            }
        }
    }

    fun removeIntermediateStop() {
        val state = mutableUiState.value
        if (state.isBusy) return
        pendingIntermediateResolution = null
        mutableUiState.value = state.copy(
            intermediateStopEnabled = false,
            intermediateStopLatitudeInput = "",
            intermediateStopLongitudeInput = "",
            intermediateStopDisplayName = "Non selezionata",
            intermediateStopAttributions = emptyList(),
            intermediateStopLocationMethod = null,
            intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
            intermediateStopMaximumAddedMinutesInput = "",
            intermediateStopRoute = null,
            pendingIntermediateStopRoute = null,
            plannedIntermediateStops = emptyList(),
            intermediateStopsRoute = null,
            editingIntermediateStopId = null,
            routeInputsDirty = true,
            message = null,
        )
    }

    fun applyRouteInputs() {
        val state = mutableUiState.value
        if (
            state.originLatitudeInput.isBlank() ||
            state.originLongitudeInput.isBlank() ||
            state.destinationLatitudeInput.isBlank() ||
            state.destinationLongitudeInput.isBlank()
        ) {
            mutableUiState.value = state.copy(message = null)
            return
        }
        val parsedOrigin = parseCoordinate(
            latitudeInput = state.originLatitudeInput,
            longitudeInput = state.originLongitudeInput,
            label = "partenza",
        )
        val parsedDestination = parseCoordinate(
            latitudeInput = state.destinationLatitudeInput,
            longitudeInput = state.destinationLongitudeInput,
            label = "destinazione",
        )
        val validationMessage = parsedOrigin.message ?: parsedDestination.message
        if (validationMessage != null) {
            mutableUiState.value = state.copy(message = validationMessage)
            return
        }
        val origin = requireNotNull(parsedOrigin.coordinate)
        val destination = requireNotNull(parsedDestination.coordinate)
        if (origin == destination) {
            mutableUiState.value = state.copy(
                message = "Partenza e destinazione devono essere coordinate diverse.",
            )
            return
        }

        loadBaseRoute(
            origin = origin,
            destination = destination,
            originDisplayName = state.originDisplayName,
            destinationDisplayName = state.destinationDisplayName,
            intermediateStop = null,
            successStage = PlannerStage.PREVIEW,
        )
    }

    fun openAddStop(fuel: FuelType = mutableUiState.value.effectiveFuelType) {
        if (fuel !in mutableUiState.value.effectiveFuels.stopFuels) return
        if (!requireFuelServer(fuel, allowOffline = true)) return
        if (
            mutableUiState.value.baseRoute != null &&
            !mutableUiState.value.routeInputsDirty &&
            !mutableUiState.value.isBusy
        ) {
            mutableUiState.value = mutableUiState.value.withMapSafeSearchLabels().copy(
                stage = PlannerStage.CONFIGURE_CNG,
                workflowMode = CngWorkflowMode.MANUAL,
                manualStopFuel = fuel,
                message = null,
            )
        }
    }

    fun openTripOptions() {
        val state = mutableUiState.value
        if (state.baseRoute == null || state.routeInputsDirty || state.isBusy) return
        mutableUiState.value = state.withMapSafeSearchLabels().copy(
            stage = PlannerStage.PREVIEW,
            message = null,
        )
    }

    fun openPredictiveRange() {
        if (!requireFuelServer(mutableUiState.value.effectiveFuelType)) return
        if (mutableUiState.value.routeTravelMode != RouteTravelMode.DRIVING) return
        if (
            mutableUiState.value.baseRoute != null &&
            !mutableUiState.value.routeInputsDirty &&
            !mutableUiState.value.isBusy
        ) {
            mutableUiState.value = mutableUiState.value.withMapSafeSearchLabels().copy(
                stage = PlannerStage.CONFIGURE_PREDICTIVE,
                workflowMode = CngWorkflowMode.PREDICTIVE,
                message = null,
            )
        }
    }

    fun openVehicleProfiles() {
        if (!mutableUiState.value.isBusy) {
            mutableUiState.value = mutableUiState.value.copy(
                stage = PlannerStage.VEHICLE_PROFILES,
                editingVehicleProfileId = null,
                vehicleProfileNameInput = "",
                vehicleProfileReserveFuel = FuelType.GASOLINE,
                vehicleProfileCngRangeInput = "",
                vehicleProfileCngReserveInput = "",
                vehicleProfileGasolineRangeInput = "",
                vehicleProfileGasolineReserveInput = "",
                message = null,
            )
        }
    }

    fun openServerConnection() {
        requestJob?.cancel()
        serverConnection.open()
    }

    fun updateServerBaseUrl(value: String) = serverConnection.updateBaseUrl(value)

    fun updateServerUsername(value: String) = serverConnection.updateUsername(value)

    fun updateServerPassword(value: String) = serverConnection.updatePassword(value)

    fun updateServerAllowInsecureHttp(value: Boolean) =
        serverConnection.updateAllowInsecureHttp(value)

    fun saveServerConnection() = serverConnection.save()

    fun editVehicleProfile(profile: VehicleProfile?) {
        mutableUiState.value = mutableUiState.value.copy(
            editingVehicleProfileId = profile?.id,
            vehicleProfileNameInput = profile?.name.orEmpty(),
            vehicleProfileFuel = profile?.fuelType,
            vehicleProfileReserveFuel = (profile?.fuels ?: mutableUiState.value.effectiveFuels).liquid,
            vehicleProfileCngRangeInput = profile?.effectiveCngRangeKm?.toInput().orEmpty(),
            vehicleProfileCngReserveInput = profile?.cngReserveKm?.toInput() ?: "0",
            vehicleProfileGasolineRangeInput = (
                profile?.effectiveGasolineRangeKm?.toInput().orEmpty()
            ),
            vehicleProfileGasolineReserveInput = profile?.gasolineReserveKm?.toInput() ?: "0",
            message = null,
        )
    }

    fun updateVehicleProfileName(value: String) {
        if (value.length <= 60) {
            mutableUiState.value = mutableUiState.value.copy(
                vehicleProfileNameInput = value,
                message = null,
            )
        }
    }

    fun updateVehicleProfileCngRange(value: String) = updateProfileDecimal(value) {
        copy(vehicleProfileCngRangeInput = value, message = null)
    }

    fun updateVehicleProfileCngReserve(value: String) = updateProfileDecimal(value) {
        copy(vehicleProfileCngReserveInput = value, message = null)
    }

    fun updateVehicleProfileGasolineRange(value: String) = updateProfileDecimal(value) {
        copy(vehicleProfileGasolineRangeInput = value, message = null)
    }

    fun updateVehicleProfileGasolineReserve(value: String) = updateProfileDecimal(value) {
        copy(vehicleProfileGasolineReserveInput = value, message = null)
    }

    fun updateVehicleProfileReserveFuel(fuelType: FuelType) {
        if (fuelType.isGas) return
        val primary = mutableUiState.value.vehicleProfileFuel
        mutableUiState.value = mutableUiState.value.copy(
            // Without gas the liquid fuel is also the primary one.
            vehicleProfileFuel = if (primary?.isGas == false) fuelType else primary,
            vehicleProfileReserveFuel = fuelType,
            message = null,
        )
    }

    /** Adding or removing the gas tank moves the liquid range, so that it keeps its own fuel. */
    fun updateVehicleProfileFuel(fuelType: FuelType) {
        val state = mutableUiState.value
        val previous = state.vehicleProfileFuel
        val next = state.copy(vehicleProfileFuel = fuelType, message = null)
        mutableUiState.value = when {
            fuelType.isGas && previous?.isGas == false -> next.copy(
                vehicleProfileReserveFuel = previous,
                vehicleProfileGasolineRangeInput = state.vehicleProfileCngRangeInput,
                vehicleProfileGasolineReserveInput = state.vehicleProfileCngReserveInput,
                vehicleProfileCngRangeInput = "",
                vehicleProfileCngReserveInput = "0",
            )
            fuelType.isGas -> next
            previous?.isGas == false -> next.copy(vehicleProfileReserveFuel = fuelType)
            else -> next.copy(
                vehicleProfileReserveFuel = fuelType,
                vehicleProfileCngRangeInput = state.vehicleProfileGasolineRangeInput,
                vehicleProfileCngReserveInput = state.vehicleProfileGasolineReserveInput,
                vehicleProfileGasolineRangeInput = "",
                vehicleProfileGasolineReserveInput = "0",
            )
        }
    }

    private var commitFuelChange: (() -> Unit)? = null

    private fun tripUnderway(): Boolean = navigationSession.state.value.let { nav ->
        nav.route != null && nav.phase !in setOf(
            NavigationPhase.IDLE, NavigationPhase.ARRIVED, NavigationPhase.ROUTE_PREVIEW,
        )
    }

    private fun deferActiveFuelChange(
        target: FuelPair, vehicle: VehicleProfile?, commit: () -> Unit,
    ): Boolean {
        val nav = navigationSession.state.value
        val route = nav.route ?: return false
        if (route.fuelType == target.primary || !tripUnderway() || nav.futurePlannerStops().all { it.survivesFuelChange(route.fuelType, target) }
        ) return false
        val state = mutableUiState.value
        commitFuelChange = commit
        mutableUiState.value = state.copy(
            pendingActiveFuelChange = ActiveFuelChange(
                target, vehicle?.effectiveCngRangeKm, vehicle?.cngReserveKm ?: 0.0,
            ),
            message = null,
        )
        return true
    }

    fun cancelActiveFuelChange() {
        commitFuelChange = null
        mutableUiState.value = mutableUiState.value.copy(pendingActiveFuelChange = null)
    }

    fun confirmActiveFuelChange(fullRangeInput: String, remainingInput: String) {
        val state = mutableUiState.value
        val change = state.pendingActiveFuelChange ?: return
        val commit = commitFuelChange ?: return
        val nav = navigationSession.state.value
        val previous = nav.route ?: return cancelActiveFuelChange()
        val full = change.fullRangeKm ?: fullRangeInput.parseDecimal()
        val remaining = remainingInput.parseDecimal()
        if (full == null || remaining == null || full !in 0.01..2_000.0 ||
            remaining <= change.reserveKm || remaining > full
        ) {
            mutableUiState.value = state.copy(message = "Verifica autonomia piena, autonomia residua e riserva.")
            return
        }
        requestJob?.cancel()
        mutableUiState.value = state.copy(operation = PlannerOperation.CNG_CANDIDATES, message = null)
        requestJob = viewModelScope.launch(
            RoutingFuel(change.fuelType) + RoutingObjective(previous.objective),
        ) {
            try {
                val origin = nav.rawLocation?.coordinate ?: nav.snappedLocation ?: previous.origin
                val personal = nav.futurePlannerStops().filter { it.survivesFuelChange(previous.fuelType, change.fuels) }
                val detour = previous.fuelPlan?.maximumDetourMinutes
                    ?: state.maximumDetourMinutesInput.parseDecimal() ?: 15.0
                val suggestion = routingRepository.predictiveCngStationsAlongItinerary(
                    origin, previous.destination, personal.map { it.location },
                    full, remaining, change.reserveKm, detour, OffsetDateTime.now(clock),
                    allowHighways = previous.allowsHighways,
                )
                require(suggestion.state in setOf(PredictiveSuggestionState.NOT_NEEDED, PredictiveSuggestionState.SUGGESTED))
                val newStops = suggestion.itinerary?.stops.orEmpty().groupBy { it.insertionLegIndex }
                require(newStops.keys.all { it in 0..personal.size })
                val ordered = buildList {
                    for (index in 0..personal.size) {
                        newStops[index].orEmpty().forEach { planned ->
                            val station = planned.station.copy(
                                expectedArrivalAt = planned.arrivalAt,
                                dwellTimeSeconds = planned.dwellTimeSeconds,
                                fuelType = change.fuelType,
                            ).withNavigationDetailsFrom(planned)
                            add(PlannedIntermediateStop(
                                "fuel-${station.mimitStationId}", station.location, RouteLocationMethod.SEARCH,
                                privateDisplayName = station.name ?: change.fuelType.abbreviation,
                                cngStop = station,
                            ))
                        }
                        personal.getOrNull(index)?.let { add(it) }
                    }
                }
                val result = if (ordered.isEmpty()) {
                    val direct = routingRepository.previewRoute(origin, previous.destination,
                        allowHighways = previous.allowsHighways)
                    require(direct.distanceMeters / 1000 <= remaining - change.reserveKm)
                    direct.toNavigationRoute()
                } else {
                    val mixed = routingRepository.routeWithIntermediateStops(origin,
                        ordered.map { it.location }, previous.destination, allowHighways = previous.allowsHighways)
                    require(mixed.preservesCngReserve(ordered, remaining, full, change.reserveKm, change.fuelType))
                    mixed.toNavigationRoute(ordered.toNavigationStops())
                }
                val latest = navigationSession.state.value
                require(latest.route == previous && latest.futurePlannerStops() == nav.futurePlannerStops())
                commit()
                require(mutableUiState.value.effectiveFuelType == change.fuelType)
                navigationSession.replaceRoute(
                    result.withPrimaryFuel(change.fuelType).copy(fuelPlan = NavigationFuelPlan(
                        full, remaining, change.reserveKm, detour,
                    )),
                    clock.millis(), latest.rawLocation,
                )
                cancelActiveFuelChange()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    message = "Cambio carburante non riuscito. Il viaggio in corso resta disponibile.",
                )
            } finally {
                mutableUiState.value = mutableUiState.value.copy(operation = null)
            }
        }
    }

    fun updateManualFuels(fuels: FuelPair) {
        if (mutableUiState.value.vehicleProfiles.selectedProfile != null) return
        if (!deferActiveFuelChange(fuels, null) { persistManualFuels(fuels) }) persistManualFuels(fuels)
    }

    private fun persistManualFuels(fuels: FuelPair) {
        val state = mutableUiState.value
        if (state.vehicleProfiles.selectedProfile != null) return
        val saved = runCatching {
            appPreferencesRepository.save(
                appPreferencesRepository.load().copy(
                    manualFuelPreference = fuels.primary,
                    manualReserveFuelPreference = fuels.liquid,
                ),
            )
        }.getOrElse {
            mutableUiState.value = state.copy(message = "Impossibile salvare il carburante.")
            return
        }
        applyFuelPreferences(state.copy(
            manualFuelPreference = saved.manualFuelPreference,
            manualReserveFuelPreference = saved.manualReserveFuelPreference,
        ))
    }

    private fun applyFuelPreferences(state: RoutePlannerUiState) {
        val previous = mutableUiState.value.effectiveFuels
        val fuels = state.effectiveFuels
        if (fuels == previous) {
            mutableUiState.value = state
            return
        }
        val primaryChanged = fuels.primary != previous.primary
        val keptStops = state.plannedIntermediateStops.filter {
            it.survivesFuelChange(previous.primary, fuels)
        }
        // A new liquid fuel beside the same gas leaves a trip underway and gas-only results alone.
        if (!primaryChanged && (tripUnderway() || !state.dependsOnReserveFuel(keptStops.size))) {
            mutableUiState.value = state.copy(estimatedRemainingGasolineRangeKmInput = "")
            return
        }
        if (state.pendingActiveFuelChange == null) requestJob?.cancel()
        val selected = state.vehicleProfiles.selectedProfile
        val usingCng = state.effectiveFuelType == FuelType.CNG
        mutableUiState.value = state.copy(
            effectiveRangeKmInput = if (!primaryChanged) state.effectiveRangeKmInput else
                selected?.effectiveCngRangeKm?.toInput()
                    ?: RoutePlannerUiState.DEFAULT_EFFECTIVE_RANGE_KM.takeIf { usingCng }.orEmpty(),
            reserveRangeKmInput = if (!primaryChanged) state.reserveRangeKmInput else
                selected?.cngReserveKm?.toInput()
                    ?: if (usingCng) RoutePlannerUiState.DEFAULT_RESERVE_RANGE_KM else "0",
            effectiveGasolineRangeKmInput = selected?.effectiveGasolineRangeKm?.toInput().orEmpty(),
            gasolineReserveRangeKmInput = selected?.gasolineReserveKm?.toInput().orEmpty(),
            estimatedRemainingRangeKmInput = if (primaryChanged) "" else state.estimatedRemainingRangeKmInput,
            estimatedRemainingGasolineRangeKmInput = "",
            operation = null,
            rankedStations = null,
            nearbyFuelSearch = null,
            predictiveSuggestion = null,
            pendingStation = null,
            selectedRoute = null,
            selectedItineraryRoute = null,
            manualStopFuel = null,
            plannedIntermediateStops = keptStops,
            intermediateStopsRoute = state.intermediateStopsRoute.takeIf {
                keptStops.size == state.plannedIntermediateStops.size
            },
            stage = if (state.stage in setOf(PlannerStage.CNG_CANDIDATES, PlannerStage.PREDICTIVE_STATUS,
                    PlannerStage.PREDICTIVE_ITINERARY)) PlannerStage.PREVIEW else state.stage,
        )
    }

    fun saveVehicleProfile(select: Boolean = false): Boolean {
        val state = mutableUiState.value
        val name = state.vehicleProfileNameInput.trim()
        val cngRange = state.vehicleProfileCngRangeInput.parseDecimal()
        val cngReserve = state.vehicleProfileCngReserveInput.parseDecimal()
        // A gasoline-only or diesel-only vehicle has one tank and no reserve fuel.
        val hasReserveFuel = state.vehicleProfileFuel?.isGas != false
        val gasolineRange = if (hasReserveFuel) state.vehicleProfileGasolineRangeInput.parseDecimal() else 0.0
        val gasolineReserve = if (hasReserveFuel) state.vehicleProfileGasolineReserveInput.parseDecimal() else 0.0
        val error = when {
            name.isEmpty() -> "Inserisci un nome per il mezzo."
            state.vehicleProfileFuel == null -> "Scegli il gas del veicolo oppure Nessuno."
            cngRange == null || cngRange <= 0 || cngRange > 2_000 ->
                "Inserisci un'autonomia ${state.vehicleProfileFuel.abbreviation} piena tra 0 e 2.000 km."
            cngReserve == null || cngReserve < 0 || cngReserve >= cngRange ->
                "La riserva ${state.vehicleProfileFuel.abbreviation} deve essere inferiore all'autonomia piena."
            gasolineRange == null || gasolineRange !in 0.0..2_000.0 ->
                "Inserisci un'autonomia ${state.vehicleProfileReserveFuel.abbreviation} piena tra 0 e 2.000 km."
            gasolineReserve == null ||
                (gasolineReserve != 0.0 && gasolineReserve !in 0.0..<gasolineRange) ->
                "La riserva ${state.vehicleProfileReserveFuel.abbreviation} deve essere inferiore all'autonomia piena."
            else -> null
        }
        if (error != null) {
            mutableUiState.value = state.copy(message = error)
            return false
        }
        return try {
            val profile = VehicleProfile(
                id = state.editingVehicleProfileId ?: UUID.randomUUID().toString(),
                name = name,
                effectiveCngRangeKm = requireNotNull(cngRange),
                cngReserveKm = requireNotNull(cngReserve),
                effectiveGasolineRangeKm = requireNotNull(gasolineRange),
                gasolineReserveKm = requireNotNull(gasolineReserve),
                fuelType = requireNotNull(state.vehicleProfileFuel),
                reserveFuelType = state.vehicleProfileReserveFuel.takeIf { hasReserveFuel } ?: FuelType.GASOLINE,
            )
            val save = {
                val saved = vehicleProfileRepository.save(profile)
                val profiles = if (select) vehicleProfileRepository.select(profile.id) else saved
                val current = mutableUiState.value
                val changed = if (current.vehicleProfiles.selectedProfileId != profiles.selectedProfileId)
                    current.withVehicleProfiles(profiles) else current.copy(vehicleProfiles = profiles)
                applyFuelPreferences(changed.copy(
                    editingVehicleProfileId = null,
                    vehicleProfileNameInput = "",
                    vehicleProfileFuel = null,
                    vehicleProfileReserveFuel = FuelType.GASOLINE,
                    vehicleProfileCngRangeInput = "",
                    vehicleProfileCngReserveInput = "",
                    vehicleProfileGasolineRangeInput = "",
                    vehicleProfileGasolineReserveInput = "",
                    // The updated list and selected state provide the success feedback. `message`
                    // is reserved for failures because the shared renderer uses the error palette.
                    message = null,
                ))
            }
            if ((select || state.vehicleProfiles.selectedProfileId == profile.id) &&
                deferActiveFuelChange(profile.fuels, profile, save)
            ) return false
            save()
            true
        } catch (_: Exception) {
            mutableUiState.value = state.copy(message = "Impossibile salvare il profilo del mezzo.")
            false
        }
    }

    fun selectVehicleProfile(profileId: String) {
        val profile = mutableUiState.value.vehicleProfiles.profiles.firstOrNull { it.id == profileId } ?: return
        if (!deferActiveFuelChange(profile.fuels, profile) { persistVehicleSelection(profileId) }) {
            persistVehicleSelection(profileId)
        }
    }

    private fun persistVehicleSelection(profileId: String) {
        try {
            applyFuelPreferences(
                mutableUiState.value.withVehicleProfiles(vehicleProfileRepository.select(profileId))
                    .copy(message = null),
            )
        } catch (_: Exception) {
            mutableUiState.value = mutableUiState.value.copy(message = "Profilo mezzo non valido.")
        }
    }

    fun clearVehicleProfileSelection() {
        val target = mutableUiState.value.manualFuels
        if (!deferActiveFuelChange(target, null) { persistClearedVehicleSelection() }) {
            persistClearedVehicleSelection()
        }
    }

    private fun persistClearedVehicleSelection() {
        try {
            applyFuelPreferences(
                mutableUiState.value.withVehicleProfiles(vehicleProfileRepository.clearSelection())
                    .copy(message = null),
            )
        } catch (_: Exception) {
            mutableUiState.value = mutableUiState.value.copy(
                message = "Impossibile usare valori personalizzati.",
            )
        }
    }

    fun deleteVehicleProfile(profileId: String) {
        val state = mutableUiState.value
        if (state.vehicleProfiles.selectedProfileId == profileId &&
            deferActiveFuelChange(state.manualFuels, null) { persistVehicleDeletion(profileId) }
        ) return
        persistVehicleDeletion(profileId)
    }

    private fun persistVehicleDeletion(profileId: String) {
        try {
            applyFuelPreferences(
                mutableUiState.value.withVehicleProfiles(vehicleProfileRepository.delete(profileId))
                    .copy(message = null),
            )
        } catch (_: Exception) {
            mutableUiState.value = mutableUiState.value.copy(
                message = "Impossibile eliminare il profilo del mezzo.",
            )
        }
    }

    private fun updateProfileDecimal(
        value: String,
        transform: RoutePlannerUiState.() -> RoutePlannerUiState,
    ) {
        if (value.isDecimalInput()) mutableUiState.value = mutableUiState.value.transform()
    }

    fun updateEffectiveRange(value: String) {
        if (value.isDecimalInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                effectiveRangeKmInput = value,
                message = null,
            )
        }
    }

    fun updateMaximumDetour(value: String) {
        if (value.isDecimalInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                maximumDetourMinutesInput = value,
                message = null,
            )
        }
    }

    fun updateEstimatedRemainingRange(value: String) {
        if (value.isDecimalInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                estimatedRemainingRangeKmInput = value,
                message = null,
            )
        }
    }

    fun updateReserveRange(value: String) {
        if (value.isDecimalInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                reserveRangeKmInput = value,
                message = null,
            )
        }
    }

    fun updateEstimatedRemainingGasolineRange(value: String) {
        if (value.isDecimalInput()) {
            mutableUiState.value = mutableUiState.value.copy(
                estimatedRemainingGasolineRangeKmInput = value,
                message = null,
            )
        }
    }

    fun searchCngStations() {
        val stopFuel = mutableUiState.value.activeStopFuel
        if (!requireFuelServer(stopFuel, allowOffline = true)) return
        val state = mutableUiState.value
        if (state.routeTravelMode != RouteTravelMode.DRIVING) return
        // The known range belongs to the primary fuel: it never limits a stop for another one.
        val rangeInput = state.effectiveRangeKmInput.takeIf { stopFuel == state.effectiveFuelType }.orEmpty()
        val rangeOptional = !stopFuel.isGas && rangeInput.isBlank()
        val rangeKm = rangeInput.parseDecimal()
        val detourMinutes = state.maximumDetourMinutesInput.parseDecimal()
        val validationMessage = when {
            !rangeOptional && (rangeKm == null || rangeKm <= 0 || rangeKm > 2_000) -> {
                "Inserisci un'autonomia effettiva maggiore di 0 e fino a 2.000 km."
            }
            detourMinutes == null || detourMinutes < 0 || detourMinutes > 240 -> {
                "Inserisci un tempo massimo di deviazione tra 0 e 240 minuti."
            }
            else -> null
        }
        if (validationMessage != null) {
            mutableUiState.value = state.copy(message = validationMessage)
            return
        }

        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(stopFuel)) {
            val route = requireNotNull(state.baseRoute)
            mutableUiState.value = state.copy(
                operation = PlannerOperation.CNG_CANDIDATES,
                message = null,
                pendingStation = null,
                selectedRoute = null,
                selectedItineraryRoute = null,
                predictiveSuggestion = null,
                workflowMode = CngWorkflowMode.MANUAL,
            )
            try {
                val ranked = routingRepository.rankedCngStationsAlongItinerary(
                    origin = route.origin,
                    destination = route.destination,
                    effectiveCngRangeKm = rangeKm,
                    maximumDetourMinutes = requireNotNull(detourMinutes),
                    departureAt = OffsetDateTime.now(clock),
                    intermediateStops = state.plannedIntermediateStops.map { it.location },
                    allowHighways = state.highwaysEnabled,
                )
                mutableUiState.value = mutableUiState.value.copy(
                    stage = PlannerStage.CNG_CANDIDATES,
                    operation = null,
                    baseRoute = if (state.plannedIntermediateStops.isEmpty()) {
                        ranked.baseRoute
                    } else {
                        state.baseRoute
                    },
                    rankedStations = ranked,
                    message = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                if (error.failure.requiresServerConfiguration()) {
                    openServerConnectionForFailure(
                        message = error.failure.candidateMessage(),
                        returnStage = PlannerStage.CONFIGURE_CNG,
                    )
                } else {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = error.failure.candidateMessage(),
                    )
                }
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.candidateMessage(),
                )
            }
        }
    }

    fun evaluatePredictiveRange() = evaluatePredictiveRange(includeGasolineFallback = false)

    fun evaluatePredictiveRangeWithGasolineFallback() {
        evaluatePredictiveRange(includeGasolineFallback = true)
    }

    fun dismissGasolineFallbackPrompt() {
        mutableUiState.value = mutableUiState.value.copy(
            gasolineFallbackPromptVisible = false,
            stage = PlannerStage.CONFIGURE_PREDICTIVE,
        )
    }

    /** Explains why the reserve fuel cannot be planned at all, or null when it can. */
    private fun RoutePlannerUiState.reserveFuelNotice(): String? =
        "Il server non pianifica ancora viaggi con riserva a gasolio: aggiorna il backend alla versione 0.9.0."
            .takeIf { reserveFuelType == FuelType.DIESEL && !mixedFuelSupported }

    private fun evaluatePredictiveRange(includeGasolineFallback: Boolean) {
        if (!requireFuelServer(mutableUiState.value.effectiveFuelType)) return
        val state = mutableUiState.value
        if (state.reserveFuelType != null && state.mixedFuelSupported) {
            evaluateGasRange(state, includeGasolineFallback)
            return
        }
        if (includeGasolineFallback) state.reserveFuelNotice()?.let { notice ->
            mutableUiState.value = state.copy(message = notice)
            return
        }
        val effectiveRangeKm = state.effectiveRangeKmInput.parseDecimal()
        val remainingRangeKm = state.estimatedRemainingRangeKmInput.parseDecimal()
        val reserveRangeKm = state.reserveRangeKmInput.parseDecimal()
        val detourMinutes = state.maximumDetourMinutesInput.parseDecimal()
        val gasolineInputPresent = includeGasolineFallback && state.effectiveFuelType.isGas
        val remainingGasolineRangeKm = state.estimatedRemainingGasolineRangeKmInput.parseDecimal()
        val effectiveGasolineRangeKm = state.effectiveGasolineRangeKmInput.parseDecimal()
        val gasolineReserveRangeKm = state.gasolineReserveRangeKmInput.parseDecimal()
        val validationMessage = when {
            effectiveRangeKm == null || effectiveRangeKm <= 0 || effectiveRangeKm > 2_000 -> {
                "Inserisci un'autonomia effettiva maggiore di 0 e fino a 2.000 km."
            }
            remainingRangeKm == null || remainingRangeKm <= 0 -> {
                "Inserisci l'autonomia ${state.effectiveFuelType.abbreviation} residua stimata, maggiore di 0 km."
            }
            remainingRangeKm > effectiveRangeKm -> {
                "L'autonomia residua non può superare l'autonomia effettiva."
            }
            reserveRangeKm == null || reserveRangeKm < 0 -> {
                "Inserisci una riserva ${state.effectiveFuelType.abbreviation} non negativa."
            }
            reserveRangeKm >= remainingRangeKm -> {
                "La riserva deve essere inferiore all'autonomia residua."
            }
            gasolineInputPresent && state.vehicleProfiles.selectedProfile == null -> {
                "Seleziona un profilo mezzo per usare il fallback benzina."
            }
            gasolineInputPresent && (
                remainingGasolineRangeKm == null || remainingGasolineRangeKm <= 0
            ) -> "Inserisci l'autonomia benzina residua stimata, maggiore di 0 km."
            gasolineInputPresent && (
                effectiveGasolineRangeKm == null ||
                    requireNotNull(remainingGasolineRangeKm) > effectiveGasolineRangeKm
            ) -> "L'autonomia benzina residua supera il massimo del profilo selezionato."
            gasolineInputPresent && (
                gasolineReserveRangeKm == null ||
                    gasolineReserveRangeKm >= requireNotNull(remainingGasolineRangeKm)
            ) -> "La riserva benzina deve essere inferiore all'autonomia residua."
            detourMinutes == null || detourMinutes < 0 || detourMinutes > 240 -> {
                "Inserisci un tempo massimo di deviazione tra 0 e 240 minuti."
            }
            else -> null
        }
        if (validationMessage != null) {
            mutableUiState.value = state.copy(message = validationMessage)
            return
        }

        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            val route = requireNotNull(state.baseRoute)
            // Stops for another fuel are the user's own waypoints: the plan must keep them.
            val planningStops = state.plannedIntermediateStops.filter {
                it.staysWhenPlanning(state.effectiveFuelType)
            }
            mutableUiState.value = state.copy(
                operation = PlannerOperation.PREDICTIVE_CANDIDATES,
                workflowMode = CngWorkflowMode.PREDICTIVE,
                message = null,
                rankedStations = null,
                predictiveSuggestion = null,
                gasolineFallbackPromptVisible = false,
                pendingStation = null,
                selectedRoute = null,
                selectedItineraryRoute = null,
                predictiveInputStops = planningStops,
                predictiveInputRoute = state.intermediateStopsRoute.takeIf {
                    planningStops.size == state.plannedIntermediateStops.size
                },
            )
            try {
                val suggestion = routingRepository.predictiveCngStationsAlongItinerary(
                    origin = route.origin,
                    destination = route.destination,
                    effectiveCngRangeKm = requireNotNull(effectiveRangeKm),
                    estimatedRemainingCngRangeKm = requireNotNull(remainingRangeKm),
                    reserveCngRangeKm = requireNotNull(reserveRangeKm),
                    maximumDetourMinutes = requireNotNull(detourMinutes),
                    departureAt = OffsetDateTime.now(clock),
                    excludedMimitStationIds = emptySet(),
                    estimatedRemainingGasolineRangeKm = if (gasolineInputPresent) {
                        remainingGasolineRangeKm
                    } else {
                        null
                    },
                    reserveGasolineRangeKm = if (gasolineInputPresent) {
                        gasolineReserveRangeKm
                    } else {
                        null
                    },
                    allowHighways = state.highwaysEnabled,
                    intermediateStops = planningStops.map { it.location },
                )
                mutableUiState.value = mutableUiState.value.copy(
                    stage = if (suggestion.state == PredictiveSuggestionState.SUGGESTED) {
                        PlannerStage.PREDICTIVE_ITINERARY
                    } else {
                        PlannerStage.PREDICTIVE_STATUS
                    },
                    operation = null,
                    baseRoute = if (planningStops.isEmpty()) {
                        suggestion.baseRoute
                    } else {
                        state.baseRoute
                    },
                    rankedStations = null,
                    predictiveSuggestion = suggestion,
                    gasolineFallbackPromptVisible = !includeGasolineFallback && state.effectiveFuelType.isGas &&
                        suggestion.state in setOf(
                            PredictiveSuggestionState.NO_REACHABLE_STATION,
                            PredictiveSuggestionState.NO_ELIGIBLE_STATION,
                            PredictiveSuggestionState.NO_COMPLETE_ITINERARY,
                        ) && state.reserveFuelNotice() == null,
                    message = state.reserveFuelNotice(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                if (error.failure.requiresServerConfiguration()) {
                    openServerConnectionForFailure(
                        message = error.failure.predictiveMessage(),
                        returnStage = PlannerStage.CONFIGURE_PREDICTIVE,
                    )
                } else {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = error.failure.predictiveMessage(),
                    )
                }
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.predictiveMessage(),
                )
            }
        }
    }

    /**
     * Plans a CNG or LPG trip. Gas alone comes first; when it is not enough, the driver is asked for
     * the reserve fuel left in this trip and [withReserveFuel] plans on both tanks.
     */
    private fun evaluateGasRange(state: RoutePlannerUiState, withReserveFuel: Boolean) {
        val fuel = state.effectiveFuelType
        val reserveFuel = requireNotNull(state.reserveFuelType)
        val input = when (val result = state.gasTripInput(withReserveFuel)) {
            is GasTripInput.Invalid -> {
                mutableUiState.value = state.copy(message = result.message)
                return
            }
            is GasTripInput.Valid -> result
        }
        if (!withReserveFuel && !input.hasUsableGas) {
            // No gas-only plan can start without usable gas: ask for the other tank at once.
            mutableUiState.value = state.copy(
                stage = PlannerStage.CONFIGURE_PREDICTIVE,
                gasolineFallbackPromptVisible = true,
                message = null,
            )
            return
        }
        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(fuel)) {
            val route = requireNotNull(state.baseRoute)
            val planningStops = state.plannedIntermediateStops.filter { it.staysWhenPlanning(fuel) }
            mutableUiState.value = state.copy(
                operation = PlannerOperation.PREDICTIVE_CANDIDATES,
                workflowMode = CngWorkflowMode.PREDICTIVE,
                message = null,
                rankedStations = null,
                predictiveSuggestion = null,
                acceptedFuelTanks = null,
                gasolineFallbackPromptVisible = false,
                pendingStation = null,
                selectedRoute = null,
                selectedItineraryRoute = null,
                predictiveInputStops = planningStops,
                predictiveInputRoute = state.intermediateStopsRoute.takeIf {
                    planningStops.size == state.plannedIntermediateStops.size
                },
            )
            try {
                val stops = planningStops.map { it.location }
                val departureAt = OffsetDateTime.now(clock)
                val suggestion = if (withReserveFuel) {
                    routingRepository.planWithReserveFuel(
                        origin = route.origin,
                        destination = route.destination,
                        intermediateStops = stops,
                        effectiveCngRangeKm = input.fullRangeKm,
                        estimatedRemainingCngRangeKm = input.remainingRangeKm,
                        reserveCngRangeKm = input.reserveRangeKm,
                        reserveFuel = requireNotNull(input.reserveFuel).copy(
                            refuelStopIndexes = planningStops.indices.filter {
                                input.reserveFuel.fullRangeKm != null &&
                                    planningStops[it].fuelType(fuel) == reserveFuel
                            }.toSet(),
                        ),
                        maximumDetourMinutes = input.maximumDetourMinutes,
                        departureAt = departureAt,
                        allowHighways = state.highwaysEnabled,
                    )
                } else {
                    routingRepository.predictiveCngStationsAlongItinerary(
                        origin = route.origin,
                        destination = route.destination,
                        intermediateStops = stops,
                        effectiveCngRangeKm = input.fullRangeKm,
                        estimatedRemainingCngRangeKm = input.remainingRangeKm,
                        reserveCngRangeKm = input.reserveRangeKm,
                        maximumDetourMinutes = input.maximumDetourMinutes,
                        departureAt = departureAt,
                        allowHighways = state.highwaysEnabled,
                    )
                }
                val hasProposal = suggestion.state == PredictiveSuggestionState.SUGGESTED ||
                    suggestion.state == PredictiveSuggestionState.MIXED_FUEL
                mutableUiState.value = mutableUiState.value.copy(
                    stage = if (hasProposal) PlannerStage.PREDICTIVE_ITINERARY else PlannerStage.PREDICTIVE_STATUS,
                    operation = null,
                    baseRoute = if (planningStops.isEmpty()) suggestion.baseRoute else state.baseRoute,
                    predictiveSuggestion = suggestion,
                    gasolineFallbackPromptVisible = !withReserveFuel && !hasProposal &&
                        suggestion.state != PredictiveSuggestionState.NOT_NEEDED,
                    message = null,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                if (error.failure.requiresServerConfiguration()) {
                    openServerConnectionForFailure(
                        message = error.failure.predictiveMessage(),
                        returnStage = PlannerStage.CONFIGURE_PREDICTIVE,
                    )
                } else {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = error.failure.predictiveMessage(),
                    )
                }
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.predictiveMessage(),
                )
            }
        }
    }

    /** Routes the accepted two-fuel proposal and checks both reserves on the real road legs. */
    fun acceptMixedFuelPlan() {
        val state = mutableUiState.value
        val suggestion = state.predictiveSuggestion ?: return
        val proposal = suggestion.mixedFuelPlan ?: return
        if (state.stage != PlannerStage.PREDICTIVE_ITINERARY || state.isBusy) return
        if (!requireFuelServer(state.effectiveFuelType)) return
        val fuel = state.effectiveFuelType
        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(fuel)) {
            mutableUiState.value = state.copy(operation = PlannerOperation.SELECTED_ROUTE, message = null)
            try {
                val base = requireNotNull(state.baseRoute)
                val stops = state.predictiveInputStops.orEmpty()
                    .map { it.copy(cngStop = it.cngStop?.copy(chosenByDriver = true)) }
                    .mergePlannedFuelStops(suggestion.plannedFuelStops(fuel)) { stop ->
                        val product = requireNotNull(stop.fuelType)
                        PlannedIntermediateStop(
                            id = "fuel-plan-${product.apiValue}-${stop.mimitStationId}",
                            location = stop.location,
                            locationMethod = RouteLocationMethod.SEARCH,
                            privateDisplayName = stop.name
                                ?: "Distributore ${product.abbreviation} ${stop.mimitStationId}",
                            cngStop = stop,
                            addedByFuelPlan = true,
                        )
                    }
                if (stops.size > RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS) {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = "Il piano richiede più di " +
                            "${RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS} tappe. " +
                            "Riduci le tappe manuali e ricalcola.",
                    )
                    return@launch
                }
                val tanks = suggestion.navigationFuelTanks(proposal)
                val stopsRoute = if (stops.isEmpty()) null else routingRepository.routeWithIntermediateStops(
                    origin = base.origin,
                    intermediateStops = stops.map(PlannedIntermediateStop::location),
                    destination = base.destination,
                    allowHighways = state.highwaysEnabled,
                )
                val directRoute = if (stopsRoute != null) null else routingRepository.previewRoute(
                    base.origin, base.destination, allowHighways = state.highwaysEnabled,
                )
                val navigation = stopsRoute?.toNavigationRoute(stops.toNavigationStops())
                    ?: requireNotNull(directRoute).toNavigationRoute()
                previewNavigation(navigation, tanks)
                mutableUiState.value = mutableUiState.value.copy(
                    stage = PlannerStage.NAVIGATION_PREVIEW,
                    operation = null,
                    acceptedFuelTanks = tanks,
                    baseRoute = directRoute ?: base,
                    plannedIntermediateStops = stops,
                    intermediateStopsRoute = stopsRoute,
                    intermediateStopEnabled = stops.isNotEmpty(),
                    selectedRoute = null,
                    message = null,
                ).withMapSafeSearchLabels()
                showHighwayConfirmationIfNeeded(currentCalculatedRoutePreview())
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.selectedItineraryRouteMessage(),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.selectedItineraryRouteMessage(),
                )
            }
        }
    }

    /** Refuses the two-fuel proposal and keeps the trip as it was before it. */
    fun discardMixedFuelPlan() {
        val state = mutableUiState.value
        if (state.isBusy || state.predictiveSuggestion?.mixedFuelPlan == null) return
        mutableUiState.value = state.withoutMixedPlanStops().copy(
            stage = PlannerStage.PREVIEW,
            predictiveSuggestion = null,
            acceptedFuelTanks = null,
            predictiveInputStops = null,
            predictiveInputRoute = null,
            workflowMode = null,
            message = null,
        )
    }

    /** Removes the stops added by an accepted two-fuel plan, leaving those of the driver. */
    private fun RoutePlannerUiState.withoutMixedPlanStops(): RoutePlannerUiState {
        if (activeFuelTanks == null) return this
        val stops = predictiveInputStops.orEmpty()
        return copy(
            acceptedFuelTanks = null,
            plannedIntermediateStops = stops,
            intermediateStopsRoute = predictiveInputRoute,
            intermediateStopEnabled = stops.isNotEmpty(),
        )
    }

    fun selectStation(station: RankedCngStation) {
        val stopFuel = mutableUiState.value.activeStopFuel
        if (!requireFuelServer(stopFuel, allowOffline = true)) return
        val state = mutableUiState.value
        if (state.stage != PlannerStage.CNG_CANDIDATES || state.isBusy) return
        if (state.rankedStations?.candidates?.contains(station) != true) return

        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(stopFuel)) {
            val routeBase = requireNotNull(state.baseRoute)
            mutableUiState.value = state.copy(
                operation = PlannerOperation.SELECTED_ROUTE,
                pendingStation = station,
                message = null,
            )
            try {
                val route = routingRepository.routeWithCngStop(
                    origin = routeBase.origin,
                    destination = routeBase.destination,
                    mimitStationId = station.mimitStationId,
                    allowHighways = state.highwaysEnabled,
                )
                require(route.selectedStop.mimitStationId == station.mimitStationId) {
                    "selected station does not match route response"
                }
                val navigationReadyRoute = route.copy(
                    selectedStop = route.selectedStop.withNavigationDetailsFrom(station).copy(fuelType = stopFuel),
                )
                if (cngSelectionReturnsToStops) {
                    val cngStop = navigationReadyRoute.selectedStop
                    val plannedStop = PlannedIntermediateStop(
                        id = state.editingIntermediateStopId ?: UUID.randomUUID().toString(),
                        location = cngStop.location,
                        locationMethod = RouteLocationMethod.SEARCH,
                        privateDisplayName = cngStop.name
                            ?: listOfNotNull(cngStop.municipality, cngStop.province)
                                .joinToString(", ")
                                .ifBlank { "Distributore ${stopFuel.abbreviation} ${cngStop.mimitStationId}" },
                        cngStop = cngStop,
                    )
                    val stops = state.plannedIntermediateStops.toMutableList().also { current ->
                        val editingIndex = current.indexOfFirst {
                            it.id == state.editingIntermediateStopId
                        }
                        if (editingIndex >= 0) current[editingIndex] = plannedStop
                        else current += plannedStop
                    }
                    val mixedRoute = routingRepository.routeWithIntermediateStops(
                        origin = routeBase.origin,
                        intermediateStops = stops.map(PlannedIntermediateStop::location),
                        destination = routeBase.destination,
                        allowHighways = state.highwaysEnabled,
                    )
                    cngSelectionReturnsToStops = false
                    mutableUiState.value = mutableUiState.value.copy(
                        stage = PlannerStage.INTERMEDIATE_STOPS,
                        operation = null,
                        pendingStation = null,
                        plannedIntermediateStops = stops,
                        intermediateStopsRoute = mixedRoute,
                        intermediateStopEnabled = true,
                        editingIntermediateStopId = null,
                        message = null,
                    ).withMapSafeSearchLabels()
                    return@launch
                }
                previewNavigation(navigationReadyRoute.toNavigationRoute())
                mutableUiState.value = mutableUiState.value.copy(
                    stage = PlannerStage.NAVIGATION_PREVIEW,
                    operation = null,
                    pendingStation = null,
                    selectedRoute = navigationReadyRoute,
                    message = null,
                ).withMapSafeSearchLabels()
                showHighwayConfirmationIfNeeded(navigationReadyRoute.asRoutePreview())
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                if (error.failure.requiresServerConfiguration()) {
                    mutableUiState.value = mutableUiState.value.copy(pendingStation = null)
                    openServerConnectionForFailure(
                        message = error.failure.selectedRouteMessage(),
                        returnStage = PlannerStage.CNG_CANDIDATES,
                    )
                } else {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        pendingStation = null,
                        message = error.failure.selectedRouteMessage(),
                    )
                }
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    pendingStation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.selectedRouteMessage(),
                )
            }
        }
    }

    fun acceptPredictiveItinerary() {
        if (!requireFuelServer(mutableUiState.value.effectiveFuelType)) return
        val state = mutableUiState.value
        val suggestion = state.predictiveSuggestion
        val itinerary = suggestion?.itinerary
        if (
            state.stage != PlannerStage.PREDICTIVE_ITINERARY ||
            state.isBusy ||
            suggestion?.state != PredictiveSuggestionState.SUGGESTED ||
            itinerary == null
        ) {
            return
        }

        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            val routeBase = requireNotNull(state.baseRoute)
            mutableUiState.value = state.copy(
                operation = PlannerOperation.SELECTED_ROUTE,
                message = null,
            )
            try {
                val existingStops = state.predictiveInputStops
                    ?: state.plannedIntermediateStops.filter { it.staysWhenPlanning(state.effectiveFuelType) }
                if (existingStops.isNotEmpty()) {
                    if (itinerary.stops.any { it.insertionLegIndex > existingStops.size }) {
                        throw IllegalArgumentException("invalid predictive insertion leg")
                    }
                    val automaticByLeg = itinerary.stops.groupBy {
                        it.insertionLegIndex
                    }
                    val automaticStopsById = itinerary.stops.associate { planned ->
                        val selected = planned.station.copy(
                            expectedArrivalAt = planned.arrivalAt,
                            dwellTimeSeconds = planned.dwellTimeSeconds,
                            fuelType = state.effectiveFuelType,
                        ).withNavigationDetailsFrom(planned)
                        planned.station.mimitStationId to PlannedIntermediateStop(
                            id = "cng-plan-${selected.mimitStationId}",
                            location = selected.location,
                            locationMethod = RouteLocationMethod.SEARCH,
                            privateDisplayName = selected.name
                                ?: "Distributore ${state.effectiveFuelType.abbreviation} ${selected.mimitStationId}",
                            cngStop = selected,
                        )
                    }
                    val mergedStops = buildList {
                        for (legIndex in 0..existingStops.size) {
                            automaticByLeg[legIndex].orEmpty().forEach { planned ->
                                add(requireNotNull(automaticStopsById[planned.station.mimitStationId]))
                            }
                            if (legIndex < existingStops.size) add(existingStops[legIndex])
                        }
                    }.distinctBy { stop ->
                        stop.cngStop?.let { "${it.mimitStationId}:${it.fuelType}" } ?: stop.id
                    }
                    if (mergedStops.size > RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS) {
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            message = "Il piano richiede più di " +
                                "${RoutePlannerUiState.MAX_PLANNED_INTERMEDIATE_STOPS} tappe. " +
                                "Riduci le tappe manuali e ricalcola.",
                        )
                        return@launch
                    }
                    val mixedRoute = routingRepository.routeWithIntermediateStops(
                        origin = routeBase.origin,
                        intermediateStops = mergedStops.map(PlannedIntermediateStop::location),
                        destination = routeBase.destination,
                        allowHighways = state.highwaysEnabled,
                    )
                    if (
                        !mixedRoute.preservesCngReserve(
                            stops = mergedStops,
                            initialRangeKm = suggestion.rangeBasis.estimatedRemainingCngRangeKm,
                            fullRangeKm = suggestion.rangeBasis.effectiveCngRangeKm,
                            reserveKm = suggestion.rangeBasis.reserveCngRangeKm,
                            primaryFuel = state.effectiveFuelType,
                        )
                    ) {
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            message =  "Il percorso con le tappe non conserva la riserva impostata. " +
                                "Modifica le tappe o ricalcola il piano.",
                        )
                        return@launch
                    }
                    previewNavigation(
                        mixedRoute.toNavigationRoute(mergedStops.toNavigationStops()),
                    )
                    mutableUiState.value = mutableUiState.value.copy(
                        plannedIntermediateStops = mergedStops,
                        intermediateStopsRoute = mixedRoute,
                        intermediateStopEnabled = true,
                    )
                } else {
                    val route = routingRepository.routeWithCngItinerary(
                        origin = routeBase.origin,
                        destination = routeBase.destination,
                        mimitStationIds = itinerary.stops.map { it.station.mimitStationId },
                        effectiveCngRangeKm = suggestion.rangeBasis.effectiveCngRangeKm,
                        estimatedRemainingCngRangeKm = (
                            suggestion.rangeBasis.estimatedRemainingCngRangeKm
                        ),
                        reserveCngRangeKm = suggestion.rangeBasis.reserveCngRangeKm,
                        allowHighways = state.highwaysEnabled,
                    )
                    val detailsByStationId = itinerary.stops.associateBy {
                        it.station.mimitStationId
                    }
                    val navigationReadyRoute = route.copy(
                        selectedStops = route.selectedStops.map { selectedStop ->
                            detailsByStationId[selectedStop.mimitStationId]?.let { plannedStop ->
                                selectedStop.withNavigationDetailsFrom(plannedStop)
                            } ?: selectedStop
                        },
                    )
                    previewNavigation(
                        navigationReadyRoute.toNavigationRoute(
                            maximumDetourMinutes = suggestion.maximumDetourMinutes,
                        ),
                    )
                    mutableUiState.value = mutableUiState.value.copy(
                        selectedItineraryRoute = navigationReadyRoute,
                    )
                }
                mutableUiState.value = mutableUiState.value.copy(
                    stage = PlannerStage.NAVIGATION_PREVIEW,
                    operation = null,
                    selectedRoute = null,
                    message = null,
                ).withMapSafeSearchLabels()
                showHighwayConfirmationIfNeeded(currentCalculatedRoutePreview())
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                if (error.failure.requiresServerConfiguration()) {
                    openServerConnectionForFailure(
                        message = error.failure.selectedItineraryRouteMessage(),
                        returnStage = PlannerStage.PREDICTIVE_ITINERARY,
                    )
                } else {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = error.failure.selectedItineraryRouteMessage(),
                    )
                }
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.selectedItineraryRouteMessage(),
                )
            }
        }
    }

    /**
     * Whether Back on the current screen leaves trip creation and returns to the route-free map.
     * The screen routes this case through the activity's stop handler so follow updates resume.
     */
    fun backLeavesTrip(): Boolean {
        val state = mutableUiState.value
        return state.stage == PlannerStage.CONFIGURE_ROUTE && !state.isBusy &&
            !(routeConfigurationReturnsToPreview && state.baseRoute != null)
    }

    fun navigateBack() {
        consumeDirectNavigationRequest()
        if (backLeavesTrip()) {
            stopNavigation()
            return
        }
        val busyState = mutableUiState.value
        if (busyState.isBusy) {
            val canCancelInPlace = busyState.stage == PlannerStage.MAP_POINT_PICKER &&
                busyState.operation == PlannerOperation.INTERMEDIATE_STOP_ROUTE
            val canCancelSearch = busyState.stage == PlannerStage.DESTINATION_SEARCH
            if (!canCancelInPlace && !canCancelSearch) return
            destinationSearchJob?.cancel()
            destinationSearchJob = null
            pendingIntermediateResolution = null
            pendingIntermediateDraft = null
            mutableUiState.value = busyState.copy(
                operation = null,
                pendingIntermediateStopsRoute = null,
                pendingIntermediateStopCoordinate = null,
                pendingIntermediateInsertionIndex = null,
                pendingResolvedDestination = null,
                pendingDestinationSuggestion = null,
                message = null,
            )
        }
        if (mutableUiState.value.stage == PlannerStage.DESTINATION_SEARCH) {
            destinationSearchJob?.cancel()
            destinationSearchJob = null
        }
        if (mutableUiState.value.stage == PlannerStage.INTERMEDIATE_STOP_PREVIEW) {
            pendingIntermediateResolution = null
            pendingIntermediateDraft = null
        }
        mutableUiState.value = when (mutableUiState.value.stage) {
            PlannerStage.FOLLOW -> mutableUiState.value
            PlannerStage.PREVIEW -> {
                routeConfigurationReturnsToPreview = false
                mutableUiState.value.copy(
                    stage = PlannerStage.CONFIGURE_ROUTE,
                    message = null,
                )
            }
            PlannerStage.CONFIGURE_ROUTE -> {
                routeConfigurationReturnsToPreview = false
                mutableUiState.value.copy(
                    stage = PlannerStage.PREVIEW,
                    message = null,
                )
            }
            PlannerStage.FAVORITE_PLACES -> mutableUiState.value.copy(
                stage = if (mutableUiState.value.favoritePlaceTarget == RouteEndpoint.INTERMEDIATE_STOP) {
                    PlannerStage.INTERMEDIATE_STOPS
                } else {
                    PlannerStage.CONFIGURE_ROUTE
                },
                favoritePlaceNameInput = "",
                editingFavoritePlaceId = null,
                favoriteDraftCoordinate = null,
                favoritePlaceMessage = null,
                message = null,
            )
            PlannerStage.DESTINATION_SEARCH -> mutableUiState.value.copy(
                stage = if (
                    mutableUiState.value.placeSearchTarget == RouteEndpoint.INTERMEDIATE_STOP
                ) {
                    PlannerStage.INTERMEDIATE_STOPS
                } else {
                    PlannerStage.CONFIGURE_ROUTE
                },
                destinationSearchSessionId = null,
                destinationSearchRevision = mutableUiState.value.destinationSearchRevision + 1,
                destinationSuggestions = emptyList(),
                alongRouteSearchResults = null,
                pendingDestinationSuggestion = null,
                pendingResolvedDestination = null,
                message = null,
            )
            PlannerStage.MAP_POINT_PICKER -> mutableUiState.value.copy(
                stage = if (
                    mutableUiState.value.mapPickerTarget == RouteEndpoint.INTERMEDIATE_STOP
                ) {
                    PlannerStage.INTERMEDIATE_STOPS
                } else {
                    PlannerStage.CONFIGURE_ROUTE
                },
                mapPickerTarget = null,
                mapPickerCoordinate = null,
                message = null,
            )
            PlannerStage.INTERMEDIATE_STOP_PREVIEW -> mutableUiState.value.copy(
                stage = PlannerStage.INTERMEDIATE_STOPS,
                pendingIntermediateStopRoute = null,
                pendingIntermediateStopsRoute = null,
                pendingIntermediateStopCoordinate = null,
                pendingIntermediateInsertionIndex = null,
                message = null,
            )
            PlannerStage.INTERMEDIATE_STOPS -> {
                pendingIntermediateResolution = null
                pendingIntermediateDraft = null
                val hasCommittedStops = mutableUiState.value.plannedIntermediateStops.isNotEmpty()
                mutableUiState.value.copy(
                    stage = if (
                        mutableUiState.value.intermediateStopsMode == IntermediateStopsMode.CNG_PLAN
                    ) {
                        PlannerStage.CONFIGURE_PREDICTIVE
                    } else {
                        PlannerStage.PREVIEW
                    },
                    intermediateStopEnabled = hasCommittedStops,
                    intermediateStopLatitudeInput = if (hasCommittedStops) {
                        mutableUiState.value.intermediateStopLatitudeInput
                    } else {
                        ""
                    },
                    intermediateStopLongitudeInput = if (hasCommittedStops) {
                        mutableUiState.value.intermediateStopLongitudeInput
                    } else {
                        ""
                    },
                    intermediateStopDisplayName = if (hasCommittedStops) {
                        mutableUiState.value.intermediateStopDisplayName
                    } else {
                        "Non selezionata"
                    },
                    intermediateStopAttributions = if (hasCommittedStops) {
                        mutableUiState.value.intermediateStopAttributions
                    } else {
                        emptyList()
                    },
                    intermediateStopLocationMethod = if (hasCommittedStops) {
                        mutableUiState.value.intermediateStopLocationMethod
                    } else {
                        null
                    },
                    intermediateStopCurrentLocationStatus = if (hasCommittedStops) {
                        mutableUiState.value.intermediateStopCurrentLocationStatus
                    } else {
                        CurrentLocationAcquisitionStatus.IDLE
                    },
                    intermediateStopRoute = if (hasCommittedStops) {
                        mutableUiState.value.intermediateStopRoute
                    } else {
                        null
                    },
                    pendingIntermediateStopRoute = null,
                    pendingIntermediateStopsRoute = null,
                    pendingIntermediateStopCoordinate = null,
                    destinationSearchSessionId = null,
                    destinationSuggestions = emptyList(),
                    alongRouteSearchResults = null,
                    pendingResolvedDestination = null,
                    pendingDestinationSuggestion = null,
                    mapPickerTarget = null,
                    mapPickerCoordinate = null,
                    editingIntermediateStopId = null,
                    message = null,
                )
            }
            PlannerStage.CONFIGURE_CNG -> mutableUiState.value.copy(
                stage = if (cngSelectionReturnsToStops) {
                    cngSelectionReturnsToStops = false
                    PlannerStage.INTERMEDIATE_STOPS
                } else {
                    PlannerStage.PREVIEW
                },
                message = null,
            )
            PlannerStage.CONFIGURE_PREDICTIVE -> mutableUiState.value.copy(
                stage = PlannerStage.PREVIEW,
                message = null,
            )
            PlannerStage.VEHICLE_PROFILES -> mutableUiState.value.copy(
                stage = PlannerStage.PREVIEW,
                message = null,
            )
            PlannerStage.SERVER_CONNECTION -> mutableUiState.value.copy(
                stage = serverConnection.returnStage,
                message = null,
            )
            PlannerStage.OPTIONS -> {
                val settings = mutableUiState.value
                val restored = if (optionsReturnStage == PlannerStage.SERVER_CONNECTION) settings
                else serverConnection.withSavedConnection(settings)
                restored.copy(stage = optionsReturnStage, message = null)
            }
            PlannerStage.CNG_CANDIDATES -> mutableUiState.value.copy(
                stage = PlannerStage.CONFIGURE_CNG,
                message = null,
            )
            PlannerStage.PREDICTIVE_ITINERARY -> mutableUiState.value.copy(
                stage = PlannerStage.CONFIGURE_PREDICTIVE,
                message = null,
            )
            PlannerStage.PREDICTIVE_STATUS -> mutableUiState.value.copy(
                stage = PlannerStage.CONFIGURE_PREDICTIVE,
                message = null,
            )
            PlannerStage.NAVIGATION_PREVIEW -> {
                navigationSession.clear()
                when {
                    mutableUiState.value.selectedItineraryRoute != null -> {
                        mutableUiState.value.copy(
                            stage = PlannerStage.PREDICTIVE_ITINERARY,
                            selectedItineraryRoute = null,
                            message = null,
                        )
                    }
                    mutableUiState.value.selectedRoute != null -> {
                        mutableUiState.value.copy(
                            stage = PlannerStage.CNG_CANDIDATES,
                            selectedRoute = null,
                            message = null,
                        )
                    }
                    mutableUiState.value.predictiveSuggestion?.state ==
                        PredictiveSuggestionState.SUGGESTED -> {
                        // Back from a gas plan: its stops leave the trip again.
                        val inputStops = mutableUiState.value.predictiveInputStops
                            ?: mutableUiState.value.plannedIntermediateStops
                        mutableUiState.value.copy(
                            stage = PlannerStage.PREDICTIVE_ITINERARY,
                            plannedIntermediateStops = inputStops,
                            intermediateStopsRoute = mutableUiState.value.predictiveInputRoute,
                            intermediateStopEnabled = inputStops.isNotEmpty(),
                            message = null,
                        )
                    }
                    mutableUiState.value.activeFuelTanks != null ->
                        mutableUiState.value.withoutMixedPlanStops().copy(
                            stage = PlannerStage.PREDICTIVE_ITINERARY,
                            message = null,
                        )
                    else -> mutableUiState.value.copy(
                        stage = PlannerStage.PREVIEW,
                        message = null,
                    )
                }
            }
        }
    }

    fun requestDirectNavigation() {
        openNavigationPreview()
        val state = mutableUiState.value
        if (state.stage == PlannerStage.NAVIGATION_PREVIEW &&
            state.plannedIntermediateStops.isEmpty() &&
            state.selectedRoute == null && state.selectedItineraryRoute == null &&
            state.intermediateStopRoute == null && state.intermediateStopsRoute == null
        ) mutableUiState.value = state.copy(directNavigationRequested = true)
    }

    fun consumeDirectNavigationRequest() {
        mutableUiState.value = mutableUiState.value.copy(directNavigationRequested = false)
    }

    fun requestSaveParking() {
        val now = System.currentTimeMillis()
        val location = listOfNotNull(navigationState.value.rawLocation, mutableUiState.value.followLocation)
            .filter { FollowLocationPolicy.canSaveParking(it, now) }
            .maxByOrNull { it.receivedAtEpochMillis ?: it.timestampEpochMillis }
        if (location == null) {
            mutableUiState.value = mutableUiState.value.copy(
                parkingNotice = "Posizione GPS non disponibile o poco precisa. Riprova tra poco.",
            )
            return
        }
        try {
            if (favoritePlaceRepository.load().any { it.isParking }) {
                mutableUiState.value = mutableUiState.value.copy(pendingParking = location.coordinate)
            } else persistParking(location.coordinate)
        } catch (_: Exception) {
            mutableUiState.value = mutableUiState.value.copy(parkingNotice = "Impossibile salvare il parcheggio.")
        }
    }

    private fun persistParking(coordinate: Coordinate) {
        val places = favoritePlaceRepository.save(FavoritePlace(PARKING_PLACE_ID, "Parcheggio", coordinate))
        mutableUiState.value = mutableUiState.value.copy(
            favoritePlaces = places, pendingParking = null,
            parkingNotice = "Parcheggio salvato. Lo trovi nelle posizioni preferite.",
        )
    }

    fun confirmReplaceParking() {
        val coordinate = mutableUiState.value.pendingParking ?: return
        try { persistParking(coordinate) } catch (_: Exception) {
            mutableUiState.value = mutableUiState.value.copy(
                pendingParking = null, parkingNotice = "Impossibile salvare il parcheggio.",
            )
        }
    }

    fun dismissParkingDialog() {
        mutableUiState.value = mutableUiState.value.copy(pendingParking = null, parkingNotice = null)
    }

    fun openNavigationPreview() {
        if (
            mutableUiState.value.isBusy ||
            mutableUiState.value.stage == PlannerStage.CONFIGURE_ROUTE &&
            mutableUiState.value.routeInputsDirty
        ) return
        val predictive = mutableUiState.value.predictiveSuggestion
        val route = mutableUiState.value.selectedItineraryRoute?.toNavigationRoute(
            maximumDetourMinutes = predictive?.maximumDetourMinutes,
        )
            ?: mutableUiState.value.selectedRoute?.toNavigationRoute()
            ?: mutableUiState.value.intermediateStopsRoute?.toNavigationRoute(
                mutableUiState.value.plannedIntermediateStops.toNavigationStops(),
            )
            ?: mutableUiState.value.intermediateStopRoute?.toNavigationRoute()
            ?: mutableUiState.value.baseRoute?.toNavigationRoute()
            ?: return
        try {
            previewNavigation(route)
        } catch (error: RoutePreviewException) {
            mutableUiState.value = mutableUiState.value.copy(
                message = error.failure.selectedItineraryRouteMessage(),
            )
            return
        }
        mutableUiState.value = mutableUiState.value.withMapSafeSearchLabels().copy(
            stage = PlannerStage.NAVIGATION_PREVIEW,
            message = null,
        )
        showHighwayConfirmationIfNeeded(currentCalculatedRoutePreview())
    }

    fun openGasolineFallbackNavigation() {
        val state = mutableUiState.value
        val fallback = state.predictiveSuggestion?.gasolineFallback
        if (
            state.stage != PlannerStage.PREDICTIVE_STATUS ||
            state.isBusy ||
            fallback == null
        ) return
        val route = state.baseRoute?.toNavigationRoute(gasolineFallback = fallback) ?: return
        previewNavigation(route, fuelTanks = null)
        mutableUiState.value = state.withMapSafeSearchLabels().copy(
            stage = PlannerStage.NAVIGATION_PREVIEW,
            message = null,
        )
    }

    /** On an accepted two-fuel trip every new route must still keep both reserves. */
    private fun previewNavigation(
        route: NavigationRoute,
        fuelTanks: NavigationFuelPlan? = mutableUiState.value.activeFuelTanks,
    ) {
        val fuelled = route.withPrimaryFuel(mutableUiState.value.effectiveFuelType)
        navigationSession.preview(
            if (fuelTanks == null) fuelled else fuelled.withFuelTanks(fuelTanks)
                ?: throw RoutePreviewException(RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE),
        )
    }

    fun startNavigation() {
        if (
            mutableUiState.value.stage != PlannerStage.NAVIGATION_PREVIEW ||
            mutableUiState.value.highwayConfirmationPromptVisible
        ) return
        val voiceDefault = runCatching {
            appPreferencesRepository.load().voiceGuidanceDefault
        }.getOrElse {
            mutableUiState.value = mutableUiState.value.copy(
                message = "Impossibile leggere la preferenza delle indicazioni vocali.",
            )
            return
        }
        navigationSession.setVoiceGuidanceEnabled(voiceDefault)
        mutableUiState.value = mutableUiState.value.copy(
            voiceGuidanceDefault = voiceDefault,
        )
        eventLogger("navigation voice default applied: enabled=$voiceDefault")
        navigationSession.start()
        mutableUiState.value = mutableUiState.value.copy(message = null)
    }

    fun completeArrival() {
        stopNavigation()
        mutableUiState.value = mutableUiState.value.copy(destinationReachedNotice = true)
    }

    fun dismissArrivalNotice() {
        mutableUiState.value = mutableUiState.value.copy(destinationReachedNotice = false)
    }

    fun stopNavigation() {
        consumeDirectNavigationRequest()
        requestJob?.cancel()
        destinationSearchJob?.cancel()
        destinationSearchJob = null
        routeConfigurationReturnsToPreview = false
        navigationSession.clear()
        pendingIntermediateResolution = null
        mutableUiState.value = mutableUiState.value.copy(
            stage = PlannerStage.FOLLOW,
            operation = null,
            baseRoute = null,
            intermediateStopRoute = null,
            pendingIntermediateStopRoute = null,
            plannedIntermediateStops = emptyList(),
            intermediateStopsRoute = null,
            pendingIntermediateStopsRoute = null,
            pendingIntermediateStopCoordinate = null,
            editingIntermediateStopId = null,
            mapPickerTarget = null,
            mapPickerCoordinate = null,
            rankedStations = null,
            predictiveSuggestion = null,
            workflowMode = null,
            pendingStation = null,
            selectedRoute = null,
            selectedItineraryRoute = null,
            message = null,
        )
    }

    fun navigationPermissionDenied(
        locationGranted: Boolean,
        notificationsGranted: Boolean,
    ) {
        mutableUiState.value = mutableUiState.value.copy(
            message = when {
                !locationGranted && !notificationsGranted -> {
                    "Posizione e notifiche sono necessarie per la navigazione in background."
                }
                !locationGranted -> "La posizione è necessaria per iniziare la navigazione."
                else -> {
                    "Autorizza le notifiche per mantenere visibile la navigazione in background."
                }
            },
        )
    }

    fun removeCngStop() {
        if (mutableUiState.value.isBusy) return
        mutableUiState.value = mutableUiState.value.withoutMixedPlanStops().copy(
            stage = PlannerStage.PREVIEW,
            rankedStations = null,
            predictiveSuggestion = null,
            workflowMode = null,
            pendingStation = null,
            selectedRoute = null,
            selectedItineraryRoute = null,
            message = null,
        )
    }

    fun editCngPlan() {
        if (!requireCngServer()) return
        val state = mutableUiState.value
        if (state.isBusy) return
        navigationSession.clear()
        mutableUiState.value = state.withoutMixedPlanStops().copy(
            stage = when (state.workflowMode) {
                CngWorkflowMode.MANUAL -> if (state.rankedStations != null) {
                    PlannerStage.CNG_CANDIDATES
                } else {
                    PlannerStage.CONFIGURE_CNG
                }
                CngWorkflowMode.PREDICTIVE -> PlannerStage.CONFIGURE_PREDICTIVE
                null -> PlannerStage.PREVIEW
            },
            message = null,
        )
    }

    /** The planned stop behind a fuel stop of the previewed route, when the user placed it. */
    private fun manualStopFor(stop: NavigationFuelStop): PlannedIntermediateStop? {
        val state = mutableUiState.value
        val route = navigationSession.state.value.route ?: return null
        if (state.predictiveSuggestion != null && route.fuelOf(stop) == route.fuelType) return null
        return state.plannedIntermediateStops.getOrNull(stop.sequence - 1)
            ?.takeIf { it.cngStop?.mimitStationId == stop.mimitStationId }
    }

    fun editFuelStopFromSummary(stop: NavigationFuelStop) {
        manualStopFor(stop)?.let { editIntermediateStop(it.id) } ?: editCngPlan()
    }

    fun deleteCngStopFromSummary(stop: NavigationFuelStop) {
        val state = mutableUiState.value
        val directRoute = state.baseRoute ?: return
        if (state.isBusy) return
        manualStopFor(stop)?.let { planned ->
            deleteIntermediateStop(planned.id)
            return
        }
        val previewed = navigationSession.state.value.route
        if (state.activeFuelTanks != null ||
            previewed?.hasOtherFuelStops == true && previewed.fuelStops.size > 1
        ) {
            mutableUiState.value = state.copy(
                message = "Riapri il piano carburante per eliminare questa sosta in sicurezza.",
            )
            return
        }
        val remainingIds = previewed?.fuelStops
            ?.filterNot { it.sequence == stop.sequence }
            ?.map { it.mimitStationId }
            .orEmpty()
        if (remainingIds.isEmpty()) {
            previewNavigation(directRoute.toNavigationRoute())
            mutableUiState.value = state.copy(
                stage = PlannerStage.NAVIGATION_PREVIEW,
                rankedStations = null,
                predictiveSuggestion = null,
                workflowMode = null,
                pendingStation = null,
                selectedRoute = null,
                selectedItineraryRoute = null,
                message = null,
            )
            showHighwayConfirmationIfNeeded(directRoute)
            return
        }
        if (!requireCngServer()) return
        val suggestion = state.predictiveSuggestion
        if (suggestion == null) {
            mutableUiState.value = state.copy(
                message = "Riapri il piano carburante per eliminare questa sosta in sicurezza.",
            )
            return
        }
        requestJob?.cancel()
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            mutableUiState.value = state.copy(
                operation = PlannerOperation.SELECTED_ROUTE,
                message = null,
            )
            try {
                val route = routingRepository.routeWithCngItinerary(
                    origin = directRoute.origin,
                    destination = directRoute.destination,
                    mimitStationIds = remainingIds,
                    effectiveCngRangeKm = suggestion.rangeBasis.effectiveCngRangeKm,
                    estimatedRemainingCngRangeKm =
                        suggestion.rangeBasis.estimatedRemainingCngRangeKm,
                    reserveCngRangeKm = suggestion.rangeBasis.reserveCngRangeKm,
                    allowHighways = state.highwaysEnabled,
                )
                previewNavigation(
                    route.toNavigationRoute(
                        maximumDetourMinutes = suggestion.maximumDetourMinutes,
                    ),
                )
                mutableUiState.value = mutableUiState.value.copy(
                    stage = PlannerStage.NAVIGATION_PREVIEW,
                    operation = null,
                    selectedItineraryRoute = route,
                    message = null,
                )
                showHighwayConfirmationIfNeeded(route.asRoutePreview())
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = error.failure.selectedItineraryRouteMessage(),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.selectedItineraryRouteMessage(),
                )
            }
        }
    }

    private fun loadBaseRoute(
        origin: Coordinate = mutableUiState.value.activeOrigin,
        destination: Coordinate = mutableUiState.value.activeDestination,
        originDisplayName: String = mutableUiState.value.originDisplayName,
        destinationDisplayName: String = mutableUiState.value.destinationDisplayName,
        intermediateStop: Coordinate? = null,
        successStage: PlannerStage = PlannerStage.PREVIEW,
    ) {
        requestJob?.cancel()
        navigationSession.clear()
        val travelMode = mutableUiState.value.routeTravelMode
        val maximumIntermediateAddedMinutes = mutableUiState.value
            .intermediateStopMaximumAddedMinutesInput.parseDecimal()
        eventLogger(
            "base_route recalculation: clearing_committed_stops=" +
                "${mutableUiState.value.plannedIntermediateStops.size} " +
                "legacy_stop_requested=${intermediateStop != null}",
        )
        requestJob = viewModelScope.launch(routingContext(mutableUiState.value.effectiveFuelType)) {
            mutableUiState.value = mutableUiState.value.copy(
                stage = successStage,
                operation = PlannerOperation.BASE_ROUTE,
                highwayConfirmationPromptVisible = false,
                highwayUseConfirmed = false,
                activeOrigin = origin,
                activeDestination = destination,
                originLatitudeInput = origin.latitude.toCoordinateInput(),
                originLongitudeInput = origin.longitude.toCoordinateInput(),
                destinationLatitudeInput = destination.latitude.toCoordinateInput(),
                destinationLongitudeInput = destination.longitude.toCoordinateInput(),
                originDisplayName = originDisplayName,
                destinationDisplayName = destinationDisplayName,
                originLocationMethod = mutableUiState.value.originLocationMethod,
                destinationLocationMethod = mutableUiState.value.destinationLocationMethod,
                placeSearchQuery = "",
                placeSearchResults = emptyList(),
                baseRoute = null,
                intermediateStopEnabled = false,
                intermediateStopRoute = null,
                plannedIntermediateStops = emptyList(),
                intermediateStopsRoute = null,
                pendingIntermediateStopsRoute = null,
                pendingIntermediateStopRoute = null,
                pendingIntermediateStopCoordinate = null,
                intermediateStopLatitudeInput = "",
                intermediateStopLongitudeInput = "",
                intermediateStopDisplayName = "Non selezionata",
                intermediateStopAttributions = emptyList(),
                intermediateStopLocationMethod = null,
                intermediateStopCurrentLocationStatus = CurrentLocationAcquisitionStatus.IDLE,
                editingIntermediateStopId = null,
                rankedStations = null,
                predictiveSuggestion = null,
                workflowMode = null,
                pendingStation = null,
                selectedRoute = null,
                selectedItineraryRoute = null,
                routeInputsDirty = true,
                message = null,
            )
            try {
                val directRoute = routingRepository.previewRoute(
                    origin,
                    destination,
                    allowHighways = mutableUiState.value.highwaysEnabled,
                    travelMode = travelMode,
                )
                val viaRoute = intermediateStop?.let { stop ->
                    val maximumAddedMinutes = maximumIntermediateAddedMinutes
                    if (maximumAddedMinutes == null || maximumAddedMinutes < 0.0) {
                        mutableUiState.value = mutableUiState.value.copy(
                            operation = null,
                            baseRoute = directRoute,
                            message = "Inserisci un tempo aggiuntivo massimo valido per la tappa.",
                        )
                        return@launch
                    }
                    routingRepository.routeWithIntermediateStop(
                        origin,
                        stop,
                        destination,
                        allowHighways = mutableUiState.value.highwaysEnabled,
                        travelMode = travelMode,
                    ).also {
                        val extraDurationSeconds =
                            (it.durationSeconds - directRoute.durationSeconds).coerceAtLeast(0.0)
                        if (extraDurationSeconds > maximumAddedMinutes * 60.0) {
                            mutableUiState.value = mutableUiState.value.copy(
                                operation = null,
                                baseRoute = directRoute,
                                message = intermediateStopAddedTimeMessage(
                                    extraDurationSeconds = extraDurationSeconds,
                                    maximumAddedMinutes = maximumAddedMinutes,
                                ),
                            )
                            return@launch
                        }
                    }
                }
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    baseRoute = viaRoute?.asRoutePreview() ?: directRoute,
                    intermediateStopRoute = viaRoute,
                    routeInputsDirty = false,
                    message = ROUTE_OBJECTIVE_UNSUPPORTED_MESSAGE.takeIf {
                        directRoute.objective != routingObjective(travelMode)
                    },
                )
                showHighwayConfirmationIfNeeded(viaRoute?.asRoutePreview() ?: directRoute)
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                if (error.failure.requiresServerConfiguration()) {
                    openServerConnectionForFailure(
                        message = error.failure.baseRouteMessage(),
                        returnStage = successStage,
                    )
                } else {
                    mutableUiState.value = mutableUiState.value.copy(
                        operation = null,
                        message = if (error.cause is OfflineRouteTimeout)
                            OFFLINE_TIMEOUT_MESSAGE else error.failure.baseRouteMessage(),
                    )
                }
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    operation = null,
                    message = RoutePreviewFailure.INVALID_RESPONSE.baseRouteMessage(),
                )
            }
        }
    }

    private fun openServerConnectionForFailure(message: String, returnStage: PlannerStage) =
        serverConnection.openForFailure(message, returnStage)

    class Factory(
        private val routingRepository: RoutingRepository,
        private val navigationSession: NavigationSession,
        private val vehicleProfileRepository: VehicleProfileRepository,
        private val favoritePlaceRepository: FavoritePlaceRepository =
            InMemoryFavoritePlaceRepository(),
        private val serverConnectionRepository: ServerConnectionRepository,
        private val appPreferencesRepository: AppPreferencesRepository =
            InMemoryAppPreferencesRepository(),
        private val backendSystemInfoRepository: BackendSystemInfoRepository =
            InMemoryBackendSystemInfoRepository(),
        private val eventLogger: (String) -> Unit = {},
        private val backendAvailability: BackendAvailability =
            BackendAvailability(),
        private val offlineRoutingStatus: StateFlow<OfflineRoutingStatus> =
            MutableStateFlow(OfflineRoutingStatus()),
        private val offlinePlaceSearch: suspend (String, Coordinate?) -> List<OfflinePlaceMatch> =
            { _, _ -> emptyList() },
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(RoutePlannerViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return RoutePlannerViewModel(
                routingRepository = routingRepository,
                navigationSession = navigationSession,
                vehicleProfileRepository = vehicleProfileRepository,
                favoritePlaceRepository = favoritePlaceRepository,
                serverConnectionRepository = serverConnectionRepository,
                appPreferencesRepository = appPreferencesRepository,
                backendSystemInfoRepository = backendSystemInfoRepository,
                startInFollowMode = true,
                backendAvailability = backendAvailability,
                offlineRoutingStatus = offlineRoutingStatus,
                offlinePlaceSearch = offlinePlaceSearch,
                eventLogger = eventLogger,
            ) as T
        }
    }

    companion object {
        val INITIAL_ROUTE_ORIGIN: Coordinate = RoutePlannerUiState.DEFAULT_MAP_CENTER
        val INITIAL_ROUTE_DESTINATION: Coordinate = RoutePlannerUiState.DEFAULT_ROUTE_DESTINATION
    }
}

