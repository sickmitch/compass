package org.compass.cng.ui.route

import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.fuel.RoutingFuel

import org.compass.cng.BuildConfig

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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.favorite.PARKING_PLACE_ID
import org.compass.cng.domain.favorite.FavoritePlaceRepository
import org.compass.cng.domain.favorite.InMemoryFavoritePlaceRepository
import org.compass.cng.domain.favorite.MAX_FAVORITE_PLACE_NAME_LENGTH
import org.compass.cng.domain.model.NearbyFuelStation
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.geometry.Polyline6Encoder
import org.compass.cng.domain.model.AlongRouteContext
import org.compass.cng.domain.model.AlongRouteLeg
import org.compass.cng.domain.model.AlongRouteSearchRequest
import org.compass.cng.domain.model.AlongRouteSearchResults
import org.compass.cng.domain.model.DestinationSearchIntent
import org.compass.cng.domain.model.DestinationSearchContext
import org.compass.cng.domain.model.DestinationSuggestRequest
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.domain.model.ResolvedDestination
import org.compass.cng.domain.model.PlaceSearchResult
import org.compass.cng.domain.model.PlaceSearchSource
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RankedCngStation
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.RouteWithIntermediateStop
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.model.withNavigationDetailsFrom
import org.compass.cng.domain.server.InMemoryServerConnectionRepository
import org.compass.cng.domain.server.ServerConnection
import org.compass.cng.domain.server.ServerConnectionRepository
import org.compass.cng.domain.preferences.AppPreferencesRepository
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.domain.preferences.InMemoryAppPreferencesRepository
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.domain.system.BackendSystemInfoRepository
import org.compass.cng.domain.system.InMemoryBackendSystemInfoRepository
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.navigation.NavigationSession
import org.compass.cng.navigation.NavigationLocation
import org.compass.cng.navigation.NavigationState
import org.compass.cng.navigation.NavigationFuelStopLifecycle
import org.compass.cng.navigation.NavigationIntermediateStopLifecycle
import org.compass.cng.navigation.NavigationOrderedStop
import org.compass.cng.navigation.FollowLocationPolicy
import org.compass.cng.navigation.toNavigationRoute
import org.compass.cng.domain.vehicle.InMemoryVehicleProfileRepository
import org.compass.cng.domain.vehicle.VehicleProfile
import org.compass.cng.domain.vehicle.VehicleProfileRepository
import org.compass.cng.domain.vehicle.VehicleProfiles

enum class PlannerStage {
    FOLLOW,
    CONFIGURE_ROUTE,
    FAVORITE_PLACES,
    DESTINATION_SEARCH,
    MAP_POINT_PICKER,
    INTERMEDIATE_STOP_PREVIEW,
    INTERMEDIATE_STOPS,
    PREVIEW,
    CONFIGURE_CNG,
    CONFIGURE_PREDICTIVE,
    VEHICLE_PROFILES,
    SERVER_CONNECTION,
    OPTIONS,
    CNG_CANDIDATES,
    PREDICTIVE_ITINERARY,
    PREDICTIVE_STATUS,
    NAVIGATION_PREVIEW,
}

internal const val PLACE_SEARCH_OFFLINE_MESSAGE =
    "Ricerca non disponibile offline. Usa i preferiti, la posizione attuale o la selezione sulla mappa."

enum class RouteEndpoint {
    ORIGIN,
    INTERMEDIATE_STOP,
    DESTINATION,
}

enum class RouteLocationMethod {
    CURRENT_LOCATION,
    FAVORITES,
    SEARCH,
    COORDINATES,
}

enum class CurrentLocationAcquisitionStatus {
    IDLE,
    ACQUIRING,
    SUCCESS,
    FAILURE,
}

enum class PlannerOperation {
    BASE_ROUTE,
    HIGHWAY_RECALCULATION,
    PLACE_SEARCH,
    PLACE_RESOLUTION,
    INTERMEDIATE_STOP_ROUTE,
    CNG_CANDIDATES,
    PREDICTIVE_CANDIDATES,
    SELECTED_ROUTE,
}

enum class CngWorkflowMode {
    MANUAL,
    PREDICTIVE,
}

enum class IntermediateStopsMode {
    ROUTE,
    CNG_PLAN,
}

data class PlannedIntermediateStop(
    val id: String,
    val location: Coordinate,
    val locationMethod: RouteLocationMethod,
    val privateDisplayName: String,
    val cngStop: SelectedCngStop? = null,
) {
    val mapLabel: String get() = cngStop?.name ?: privateDisplayName
    val isCng: Boolean get() = cngStop != null
}

data class NearbyFuelSearch(
    val stations: List<NearbyFuelStation> = emptyList(),
    val loading: Boolean = true,
    val message: String? = null,
)

data class ActiveFuelChange(val fuelType: FuelType, val fullRangeKm: Double?, val reserveKm: Double)

data class RoutePlannerUiState(
    val stage: PlannerStage = PlannerStage.FOLLOW,
    val operation: PlannerOperation? = null,
    val activeOrigin: Coordinate = DEFAULT_MAP_CENTER,
    val activeDestination: Coordinate = DEFAULT_ROUTE_DESTINATION,
    val routeTravelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    val originLatitudeInput: String = "",
    val originLongitudeInput: String = "",
    val destinationLatitudeInput: String = "",
    val destinationLongitudeInput: String = "",
    val intermediateStopEnabled: Boolean = false,
    val intermediateStopLatitudeInput: String = "",
    val intermediateStopLongitudeInput: String = "",
    val intermediateStopDisplayName: String = "Non selezionata",
    val intermediateStopAttributions: List<String> = emptyList(),
    val intermediateStopLocationMethod: RouteLocationMethod? = null,
    val intermediateStopCurrentLocationStatus: CurrentLocationAcquisitionStatus =
        CurrentLocationAcquisitionStatus.IDLE,
    val intermediateStopMaximumAddedMinutesInput: String = "",
    val originDisplayName: String = "Non selezionata",
    val destinationDisplayName: String = "Non selezionata",
    val originAttributions: List<String> = emptyList(),
    val destinationAttributions: List<String> = emptyList(),
    val originLocationMethod: RouteLocationMethod? = null,
    val destinationLocationMethod: RouteLocationMethod? = null,
    val originCurrentLocationStatus: CurrentLocationAcquisitionStatus =
        CurrentLocationAcquisitionStatus.IDLE,
    val destinationCurrentLocationStatus: CurrentLocationAcquisitionStatus =
        CurrentLocationAcquisitionStatus.IDLE,
    val favoritePlaces: List<FavoritePlace> = emptyList(),
    val pendingParking: Coordinate? = null,
    val parkingNotice: String? = null,
    val destinationReachedNotice: Boolean = false,
    val directNavigationRequested: Boolean = false,
    val favoritePlaceTarget: RouteEndpoint = RouteEndpoint.DESTINATION,
    val favoritePlaceNameInput: String = "",
    val editingFavoritePlaceId: String? = null,
    val favoriteDraftCoordinate: Coordinate? = null,
    val routeInputsDirty: Boolean = true,
    val placeSearchTarget: RouteEndpoint = RouteEndpoint.DESTINATION,
    val placeSearchIntent: DestinationSearchIntent = DestinationSearchIntent.DESTINATION_SEARCH,
    val currentLocationTarget: RouteEndpoint? = null,
    val followLocation: NavigationLocation? = null,
    val placeSearchQuery: String = "",
    val placeSearchResults: List<PlaceSearchResult> = emptyList(),
    val destinationSuggestions: List<DestinationSuggestion> = emptyList(),
    val destinationSearchSessionId: String? = null,
    val destinationSearchRevision: Int = 0,
    val alongRouteSearchResults: AlongRouteSearchResults? = null,
    val pendingResolvedDestination: ResolvedDestination? = null,
    val pendingDestinationSuggestion: DestinationSuggestion? = null,
    val pendingIntermediateStopRoute: RouteWithIntermediateStop? = null,
    val pendingIntermediateStopsRoute: RouteWithIntermediateStops? = null,
    val pendingIntermediateStopCoordinate: Coordinate? = null,
    val pendingIntermediateInsertionIndex: Int? = null,
    val placeSearchSource: PlaceSearchSource = PlaceSearchSource.LIVE,
    val placeSearchCachedAtEpochMillis: Long? = null,
    val baseRoute: RoutePreview? = null,
    val intermediateStopRoute: RouteWithIntermediateStop? = null,
    val plannedIntermediateStops: List<PlannedIntermediateStop> = emptyList(),
    val intermediateStopsRoute: RouteWithIntermediateStops? = null,
    val predictiveInputStops: List<PlannedIntermediateStop>? = null,
    val predictiveInputRoute: RouteWithIntermediateStops? = null,
    val intermediateStopsMode: IntermediateStopsMode = IntermediateStopsMode.ROUTE,
    val editingIntermediateStopId: String? = null,
    val mapPickerTarget: RouteEndpoint? = null,
    val mapPickerCoordinate: Coordinate? = null,
    val summaryEditing: Boolean = false,
    val effectiveRangeKmInput: String = DEFAULT_EFFECTIVE_RANGE_KM,
    val estimatedRemainingRangeKmInput: String = "",
    val reserveRangeKmInput: String = DEFAULT_RESERVE_RANGE_KM,
    val estimatedRemainingGasolineRangeKmInput: String = "",
    val effectiveGasolineRangeKmInput: String = "",
    val gasolineReserveRangeKmInput: String = "",
    val maximumDetourMinutesInput: String = DEFAULT_MAXIMUM_DETOUR_MINUTES,
    val workflowMode: CngWorkflowMode? = null,
    val rankedStations: RankedCngStations? = null,
    val predictiveSuggestion: PredictiveCngSuggestion? = null,
    val pendingStation: RankedCngStation? = null,
    val selectedRoute: RouteWithCngStop? = null,
    val selectedItineraryRoute: RouteWithCngItinerary? = null,
    val gasolineFallbackPromptVisible: Boolean = false,
    val message: String? = null,
    val vehicleProfiles: VehicleProfiles = VehicleProfiles(),
    val manualFuelPreference: FuelType? = FuelType.CNG,
    val vehicleProfileFuel: FuelType? = null,
    val pendingActiveFuelChange: ActiveFuelChange? = null,
    val nearbyFuelSearch: NearbyFuelSearch? = null,
    val editingVehicleProfileId: String? = null,
    val vehicleProfileNameInput: String = "",
    val vehicleProfileCngRangeInput: String = "",
    val vehicleProfileCngReserveInput: String = "",
    val vehicleProfileGasolineRangeInput: String = "",
    val vehicleProfileGasolineReserveInput: String = "",
    val serverBaseUrlInput: String = "",
    val serverUsernameInput: String = "",
    val serverPasswordInput: String = "",
    val serverAllowInsecureHttp: Boolean = false,
    val appTheme: AppThemePreference = AppThemePreference.SYSTEM,
    val voiceGuidanceDefault: Boolean = true,
    val highwaysEnabled: Boolean = true,
    val highwayConfirmationPromptVisible: Boolean = false,
    val highwayUseConfirmed: Boolean = false,
    val backendSystemInfo: BackendSystemInfo? = null,
    val backendSystemInfoLoading: Boolean = false,
    val backendSystemInfoError: String? = null,
    val favoritePlaceMessage: String? = null,
    val serverConnectionMessage: String? = null,
) {
    val effectiveFuelType: FuelType
        get() = vehicleProfiles.selectedProfile?.fuelType ?: manualFuelPreference ?: FuelType.CNG

    val isBusy: Boolean get() = operation != null

    companion object {
        val DEFAULT_MAP_CENTER = Coordinate(latitude = 42.5, longitude = 12.5)
        val DEFAULT_ROUTE_DESTINATION = Coordinate(latitude = 44.5057, longitude = 11.3424)
        const val DEFAULT_EFFECTIVE_RANGE_KM = "300"
        const val DEFAULT_RESERVE_RANGE_KM = "30"
        const val DEFAULT_MAXIMUM_DETOUR_MINUTES = "10"
        const val MAX_PLANNED_INTERMEDIATE_STOPS = 8
    }
}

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
    private val backendAvailability: org.compass.cng.offline.BackendAvailability =
        org.compass.cng.offline.BackendAvailability(),
    private val offlineRoutingStatus: kotlinx.coroutines.flow.StateFlow<org.compass.cng.offline.OfflineRoutingStatus> =
        kotlinx.coroutines.flow.MutableStateFlow(org.compass.cng.offline.OfflineRoutingStatus()),
) : ViewModel() {
    val cngAvailable = backendAvailability.available
    val offlinePackageStatus = offlineRoutingStatus
    val placeSearchAvailable = backendAvailability.available
    val navigationState = navigationSession.state
    val arrivalNotice = navigationSession.arrivalNotice
    private val restoredNavigation = navigationSession.state.value.let { restored ->
        if (
            startInFollowMode &&
            restored.route != null &&
            restored.phase == org.compass.cng.navigation.NavigationPhase.ROUTE_PREVIEW &&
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
            restoredNavigation.phase != org.compass.cng.navigation.NavigationPhase.ROUTE_PREVIEW
    private val initialVehicleProfiles = vehicleProfileRepository.load()
    private val initialServerConnection = serverConnectionRepository.load()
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
                manualFuelPreference = initialAppPreferences.manualFuelPreference,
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
    private var systemInfoJob: Job? = null
    private var pendingIntermediateResolution: ResolvedDestination? = null
    private var pendingIntermediateDraft: PlannedIntermediateStop? = null
    private var cngSelectionReturnsToStops: Boolean = false
    private var serverReturnStage: PlannerStage = PlannerStage.FOLLOW
    private var optionsReturnStage: PlannerStage = PlannerStage.FOLLOW

    private fun requirePlaceSearchServer(): Boolean {
        if (placeSearchAvailable.value) return true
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

    init {
        viewModelScope.launch {
            cngAvailable.collect { available ->
                val state = mutableUiState.value
                val searchingPlaces = state.operation in setOf(
                    PlannerOperation.PLACE_SEARCH, PlannerOperation.PLACE_RESOLUTION,
                ) || (state.stage == PlannerStage.DESTINATION_SEARCH && state.operation == null)
                if (!available && searchingPlaces) {
                    destinationSearchJob?.cancel()
                    destinationSearchJob = null
                    mutableUiState.value = state.copy(
                        operation = null,
                        destinationSearchRevision = state.destinationSearchRevision + 1,
                        destinationSuggestions = emptyList(),
                        alongRouteSearchResults = null,
                        pendingDestinationSuggestion = null,
                        pendingResolvedDestination = null,
                        message = PLACE_SEARCH_OFFLINE_MESSAGE,
                    )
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
                val canUseLocalFuelGraph = manualFuelOperation && offlineRoutingStatus.value.ready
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

    fun searchNearbyFuel(query: String = "") {
        val state = mutableUiState.value
        val origin = state.followLocation?.coordinate ?: return
        if (state.stage != PlannerStage.FOLLOW) return
        requestJob?.cancel()
        mutableUiState.value = state.copy(nearbyFuelSearch = NearbyFuelSearch())
        requestJob = viewModelScope.launch(RoutingFuel(state.effectiveFuelType)) {
            try {
                val stations = routingRepository.nearbyFuelStations(origin, query.take(100))
                mutableUiState.value = mutableUiState.value.copy(
                    nearbyFuelSearch = NearbyFuelSearch(stations, loading = false),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutePreviewException) {
                mutableUiState.value = mutableUiState.value.copy(
                    nearbyFuelSearch = NearbyFuelSearch(loading = false, message = error.failure.candidateMessage()),
                )
            } catch (_: Exception) {
                mutableUiState.value = mutableUiState.value.copy(
                    nearbyFuelSearch = NearbyFuelSearch(loading = false, message = "Ricerca distributori non disponibile."),
                )
            }
        }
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
        mutableUiState.value = mutableUiState.value.copy(
            destinationLatitudeInput = station.location.latitude.toCoordinateInput(),
            destinationLongitudeInput = station.location.longitude.toCoordinateInput(),
            destinationDisplayName = station.name ?: "Distributore ${state.effectiveFuelType.abbreviation}",
            destinationLocationMethod = RouteLocationMethod.SEARCH, destinationAttributions = emptyList(),
            routeInputsDirty = true,
        )
    }

    fun openRouteConfiguration() {
        if (!mutableUiState.value.isBusy) {
            val state = mutableUiState.value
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
        else state.withServerConnection(serverConnectionRepository.load())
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
        if (state.selectedRoute != null && !requireCngServer(allowOffline = true)) return
        requestJob?.cancel()
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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

    fun refreshBackendSystemInfo() {
        systemInfoJob?.cancel()
        val state = mutableUiState.value
        systemInfoJob = viewModelScope.launch {
            mutableUiState.value = state.copy(
                backendSystemInfoLoading = true,
                backendSystemInfoError = null,
            )
            runCatching { backendSystemInfoRepository.load() }
                .onSuccess { info ->
                    mutableUiState.value = mutableUiState.value.copy(
                        backendSystemInfo = info,
                        backendSystemInfoLoading = false,
                        backendSystemInfoError = null,
                    )
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    mutableUiState.value = mutableUiState.value.copy(
                        backendSystemInfoLoading = false,
                        backendSystemInfoError = "Informazioni backend non disponibili.",
                    )
                }
        }
    }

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
            val places = favoritePlaceRepository.save(
                FavoritePlace(
                    id = editingId ?: UUID.randomUUID().toString(),
                    name = name,
                    location = coordinate,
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
            favoriteDraftCoordinate = place.location,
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
        val place = state.favoritePlaces.firstOrNull { it.id == placeId } ?: return
        when (state.favoritePlaceTarget) {
            RouteEndpoint.ORIGIN -> mutableUiState.value = state.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                originLatitudeInput = place.location.latitude.toCoordinateInput(),
                originLongitudeInput = place.location.longitude.toCoordinateInput(),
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
                destinationLatitudeInput = place.location.latitude.toCoordinateInput(),
                destinationLongitudeInput = place.location.longitude.toCoordinateInput(),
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
                coordinate = place.location,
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
        if (!requirePlaceSearchServer()) return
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
        if (!requirePlaceSearchServer()) return
        val previous = mutableUiState.value
        if (previous.stage != PlannerStage.DESTINATION_SEARCH ||
            (previous.isBusy && previous.operation != PlannerOperation.PLACE_SEARCH)) return
        val query = org.compass.cng.voice.ItalianVoiceQuery.normalize(spoken)
        val favorites = org.compass.cng.voice.FavoriteVoiceResolver.resolve(spoken, favoritePlaceRepository.load())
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
        val requestedFuel = org.compass.cng.voice.ItalianVoiceQuery.requestedFuel(query)
        if (requestedFuel != null) {
            destinationSearchJob?.cancel()
            mutableUiState.value = state.copy(operation = null, destinationSuggestions = emptyList(),
                destinationSearchRevision = state.destinationSearchRevision + 1)
            if (requestedFuel != state.effectiveFuelType) {
                mutableUiState.value = mutableUiState.value.copy(
                    message = "Il carburante in uso è ${state.effectiveFuelType.abbreviation}. Modificalo in Impostazioni.",
                )
            } else if (state.routeTravelMode == RouteTravelMode.DRIVING && state.baseRoute != null && !state.routeInputsDirty) {
                cngSelectionReturnsToStops = state.placeSearchTarget == RouteEndpoint.INTERMEDIATE_STOP
                openAddStop()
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
        if (!requirePlaceSearchServer()) return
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
        if (!requirePlaceSearchServer()) return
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
                    !placeSearchAvailable.value ||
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
        if (!requirePlaceSearchServer()) return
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
            if (!requirePlaceSearchServer()) return@launch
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
                    val recentGps = current.followLocation
                        ?.takeIf { FollowLocationPolicy.canBiasSearch(it, clock.millis()) }
                        ?.coordinate
                    val searchOrigin = when (current.placeSearchTarget) {
                        RouteEndpoint.ORIGIN -> recentGps
                        RouteEndpoint.DESTINATION -> current.originCoordinateOrNull()
                            .takeIf { current.originLocationMethod != null }
                            ?: recentGps
                        RouteEndpoint.INTERMEDIATE_STOP -> null
                    }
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
                    !placeSearchAvailable.value ||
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

    fun selectDestinationSuggestion(suggestion: DestinationSuggestion) {
        if (!requirePlaceSearchServer()) return
        val snapshot = mutableUiState.value
        if (snapshot.operation != null || suggestion !in snapshot.destinationSuggestions) return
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
                    !placeSearchAvailable.value ||
                    latest.destinationSearchSessionId != resolved.sessionId ||
                    latest.destinationSearchRevision != resolved.revision ||
                    latest.pendingDestinationSuggestion?.id != suggestion.id ||
                    (alongRouteSearch != null && latest.alongRouteContext()?.let {
                        it.routeId != alongRouteSearch.routeId ||
                            it.routeRevision != alongRouteSearch.routeRevision
                    } != false)
                ) return@launch
                if (resolved.selection.formattedAddress == null) {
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
        if (mutableUiState.value.placeSearchTarget == RouteEndpoint.INTERMEDIATE_STOP) {
            previewIntermediateStop(resolved)
        } else {
            applyResolvedDestination(resolved)
        }
    }

    private fun previewIntermediateStop(resolved: ResolvedDestination) {
        val coordinate = resolved.navigationTarget.location
        val selectedSuggestion = mutableUiState.value.pendingDestinationSuggestion
        val displayName = selectedSuggestion?.title
            ?.takeIf(String::isNotBlank)
            ?: resolved.selection.formattedAddress
            ?: coordinate.toStopCoordinateLabel()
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

    fun chooseIntermediateStop() {
        val state = mutableUiState.value
        val draft = pendingIntermediateDraft ?: return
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
        val selectionLabel = resolved.selection.formattedAddress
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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

    fun addCngIntermediateStop() {
        if (!requireCngServer(allowOffline = true)) return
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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
            state.plannedIntermediateStops.filterNot(PlannedIntermediateStop::isCng)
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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

    fun openAddStop() {
        if (!requireCngServer(allowOffline = true)) return
        if (
            mutableUiState.value.baseRoute != null &&
            !mutableUiState.value.routeInputsDirty &&
            !mutableUiState.value.isBusy
        ) {
            mutableUiState.value = mutableUiState.value.withMapSafeSearchLabels().copy(
                stage = PlannerStage.CONFIGURE_CNG,
                workflowMode = CngWorkflowMode.MANUAL,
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
        if (!requireCngServer()) return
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
        if (mutableUiState.value.stage != PlannerStage.SERVER_CONNECTION) {
            serverReturnStage = mutableUiState.value.stage
        }
        val connection = serverConnectionRepository.load()
        mutableUiState.value = mutableUiState.value
            .withServerConnection(connection)
            .copy(
                stage = PlannerStage.SERVER_CONNECTION,
                operation = null,
                message = null,
                serverConnectionMessage = null,
            )
    }

    fun updateServerBaseUrl(value: String) {
        if (value.length <= 500) {
            mutableUiState.value = mutableUiState.value.copy(
                serverBaseUrlInput = value,
                serverAllowInsecureHttp = if (value == mutableUiState.value.serverBaseUrlInput) {
                    mutableUiState.value.serverAllowInsecureHttp
                } else {
                    false
                },
            ).withServerFeedback(null)
        }
    }

    fun updateServerUsername(value: String) {
        if (value.length <= 200 && '\n' !in value && '\r' !in value) {
            mutableUiState.value = mutableUiState.value.copy(
                serverUsernameInput = value,
            ).withServerFeedback(null)
        }
    }

    fun updateServerPassword(value: String) {
        if (value.length <= 500 && '\n' !in value && '\r' !in value) {
            mutableUiState.value = mutableUiState.value.copy(
                serverPasswordInput = value,
            ).withServerFeedback(null)
        }
    }

    fun updateServerAllowInsecureHttp(value: Boolean) {
        mutableUiState.value = mutableUiState.value.copy(
            serverAllowInsecureHttp = value,
        ).withServerFeedback(null)
    }

    fun saveServerConnection() {
        val state = mutableUiState.value
        try {
            val connection = ServerConnection.create(
                baseUrl = state.serverBaseUrlInput,
                username = state.serverUsernameInput,
                password = state.serverPasswordInput,
                allowInsecureHttp = state.serverAllowInsecureHttp,
                requireCredentials = !BuildConfig.COMPASS_OIDC_ENABLED,
            )
            val saved = serverConnectionRepository.save(connection)
            mutableUiState.value = state.withServerConnection(saved).copy(
                stage = if (state.stage == PlannerStage.OPTIONS) state.stage else serverReturnStage,
                message = null,
                serverConnectionMessage = null,
            )
        } catch (error: IllegalArgumentException) {
            mutableUiState.value = state.withServerFeedback(error.message ?: "Configurazione server non valida.")
        } catch (_: Exception) {
            mutableUiState.value = state.withServerFeedback("Impossibile salvare la configurazione server.")
        }
    }

    private fun RoutePlannerUiState.withServerFeedback(feedback: String?): RoutePlannerUiState =
        if (stage == PlannerStage.OPTIONS) copy(serverConnectionMessage = feedback)
        else copy(message = feedback, serverConnectionMessage = null)

    fun editVehicleProfile(profile: VehicleProfile?) {
        mutableUiState.value = mutableUiState.value.copy(
            editingVehicleProfileId = profile?.id,
            vehicleProfileNameInput = profile?.name.orEmpty(),
            vehicleProfileFuel = profile?.fuelType,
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

    fun updateVehicleProfileFuel(fuelType: FuelType) {
        mutableUiState.value = mutableUiState.value.copy(vehicleProfileFuel = fuelType)
    }

    private var commitFuelChange: (() -> Unit)? = null

    private fun deferActiveFuelChange(
        target: FuelType, vehicle: VehicleProfile?, commit: () -> Unit,
    ): Boolean {
        val nav = navigationSession.state.value
        val route = nav.route ?: return false
        if (route.fuelType == target || nav.phase in setOf(
                NavigationPhase.IDLE, NavigationPhase.ARRIVED, NavigationPhase.ROUTE_PREVIEW,
            ) || nav.futurePlannerStops().none { it.isCng }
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
        requestJob = viewModelScope.launch(RoutingFuel(change.fuelType)) {
            try {
                val origin = nav.rawLocation?.coordinate ?: nav.snappedLocation ?: previous.origin
                val personal = nav.futurePlannerStops().filterNot { it.isCng }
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
                    require(mixed.preservesCngReserve(ordered, remaining, full, change.reserveKm))
                    mixed.toNavigationRoute(ordered.toNavigationStops())
                }
                val latest = navigationSession.state.value
                require(latest.route == previous && latest.futurePlannerStops() == nav.futurePlannerStops())
                commit()
                require(mutableUiState.value.effectiveFuelType == change.fuelType)
                navigationSession.replaceRoute(
                    result.copy(fuelType = change.fuelType, fuelPlan = org.compass.cng.navigation.NavigationFuelPlan(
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

    fun updateManualFuel(fuelType: FuelType) {
        if (mutableUiState.value.vehicleProfiles.selectedProfile != null) return
        if (!deferActiveFuelChange(fuelType, null) { persistManualFuel(fuelType) }) persistManualFuel(fuelType)
    }

    private fun persistManualFuel(fuelType: FuelType) {
        val state = mutableUiState.value
        if (state.vehicleProfiles.selectedProfile != null) return
        val saved = runCatching {
            appPreferencesRepository.save(
                appPreferencesRepository.load().copy(manualFuelPreference = fuelType),
            )
        }.getOrElse {
            mutableUiState.value = state.copy(message = "Impossibile salvare il carburante.")
            return
        }
        applyFuelPreferences(state.copy(manualFuelPreference = saved.manualFuelPreference))
    }

    private fun applyFuelPreferences(state: RoutePlannerUiState) {
        if (state.effectiveFuelType == mutableUiState.value.effectiveFuelType) {
            mutableUiState.value = state
            return
        }
        if (state.pendingActiveFuelChange == null) requestJob?.cancel()
        val selected = state.vehicleProfiles.selectedProfile
        val usingCng = state.effectiveFuelType == FuelType.CNG
        mutableUiState.value = state.copy(
            effectiveRangeKmInput = selected?.effectiveCngRangeKm?.toInput()
                ?: RoutePlannerUiState.DEFAULT_EFFECTIVE_RANGE_KM.takeIf { usingCng }.orEmpty(),
            reserveRangeKmInput = selected?.cngReserveKm?.toInput()
                ?: if (usingCng) RoutePlannerUiState.DEFAULT_RESERVE_RANGE_KM else "0",
            effectiveGasolineRangeKmInput = selected?.effectiveGasolineRangeKm?.toInput().orEmpty(),
            gasolineReserveRangeKmInput = selected?.gasolineReserveKm?.toInput().orEmpty(),
            estimatedRemainingRangeKmInput = "",
            estimatedRemainingGasolineRangeKmInput = "",
            operation = null,
            rankedStations = null,
            nearbyFuelSearch = null,
            predictiveSuggestion = null,
            pendingStation = null,
            selectedRoute = null,
            selectedItineraryRoute = null,
            plannedIntermediateStops = state.plannedIntermediateStops.filterNot { it.isCng },
            intermediateStopsRoute = state.intermediateStopsRoute.takeIf { state.plannedIntermediateStops.none { it.isCng } },
            stage = if (state.stage in setOf(PlannerStage.CNG_CANDIDATES, PlannerStage.PREDICTIVE_STATUS,
                    PlannerStage.PREDICTIVE_ITINERARY)) PlannerStage.PREVIEW else state.stage,
        )
    }

    fun saveVehicleProfile(select: Boolean = false): Boolean {
        val state = mutableUiState.value
        val name = state.vehicleProfileNameInput.trim()
        val cngRange = state.vehicleProfileCngRangeInput.parseDecimal()
        val cngReserve = state.vehicleProfileCngReserveInput.parseDecimal()
        val gasolineRange = state.vehicleProfileGasolineRangeInput.parseDecimal()
        val gasolineReserve = state.vehicleProfileGasolineReserveInput.parseDecimal()
        val error = when {
            name.isEmpty() -> "Inserisci un nome per il mezzo."
            state.vehicleProfileFuel == null -> "Scegli il carburante del veicolo."
            cngRange == null || cngRange <= 0 || cngRange > 2_000 ->
                "Inserisci un'autonomia ${state.vehicleProfileFuel.abbreviation} piena tra 0 e 2.000 km."
            cngReserve == null || cngReserve < 0 || cngReserve >= cngRange ->
                "La riserva ${state.vehicleProfileFuel.abbreviation} deve essere inferiore all'autonomia piena."
            gasolineRange == null || gasolineRange !in 0.0..2_000.0 ->
                "Inserisci un'autonomia benzina piena tra 0 e 2.000 km."
            gasolineReserve == null ||
                (gasolineReserve != 0.0 && gasolineReserve !in 0.0..<gasolineRange) ->
                "La riserva benzina deve essere inferiore all'autonomia piena."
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
                deferActiveFuelChange(profile.fuelType, profile, save)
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
        if (!deferActiveFuelChange(profile.fuelType, profile) { persistVehicleSelection(profileId) }) {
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
        val target = mutableUiState.value.manualFuelPreference ?: FuelType.CNG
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
            deferActiveFuelChange(state.manualFuelPreference ?: FuelType.CNG, null) { persistVehicleDeletion(profileId) }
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
        if (!requireCngServer(allowOffline = true)) return
        val state = mutableUiState.value
        if (state.routeTravelMode != RouteTravelMode.DRIVING) return
        val rangeKm = state.effectiveRangeKmInput.parseDecimal()
        val detourMinutes = state.maximumDetourMinutesInput.parseDecimal()
        val validationMessage = when {
            rangeKm == null || rangeKm <= 0 || rangeKm > 2_000 -> {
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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
                    effectiveCngRangeKm = requireNotNull(rangeKm),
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

    private fun evaluatePredictiveRange(includeGasolineFallback: Boolean) {
        if (!requireCngServer()) return
        val state = mutableUiState.value
        val effectiveRangeKm = state.effectiveRangeKmInput.parseDecimal()
        val remainingRangeKm = state.estimatedRemainingRangeKmInput.parseDecimal()
        val reserveRangeKm = state.reserveRangeKmInput.parseDecimal()
        val detourMinutes = state.maximumDetourMinutesInput.parseDecimal()
        val gasolineInputPresent = includeGasolineFallback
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
            val route = requireNotNull(state.baseRoute)
            val planningStops = state.plannedIntermediateStops.filterNot(
                PlannedIntermediateStop::isCng,
            )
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
                    gasolineFallbackPromptVisible = !includeGasolineFallback &&
                        suggestion.state in setOf(
                            PredictiveSuggestionState.NO_REACHABLE_STATION,
                            PredictiveSuggestionState.NO_ELIGIBLE_STATION,
                            PredictiveSuggestionState.NO_COMPLETE_ITINERARY,
                        ),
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

    fun selectStation(station: RankedCngStation) {
        if (!requireCngServer(allowOffline = true)) return
        val state = mutableUiState.value
        if (state.stage != PlannerStage.CNG_CANDIDATES || state.isBusy) return
        if (state.rankedStations?.candidates?.contains(station) != true) return

        requestJob?.cancel()
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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
                    selectedStop = route.selectedStop.withNavigationDetailsFrom(station),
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
                                .ifBlank { "Distributore ${state.effectiveFuelType.abbreviation} ${cngStop.mimitStationId}" },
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
        if (!requireCngServer()) return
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
            val routeBase = requireNotNull(state.baseRoute)
            mutableUiState.value = state.copy(
                operation = PlannerOperation.SELECTED_ROUTE,
                message = null,
            )
            try {
                val existingStops = state.predictiveInputStops
                    ?: state.plannedIntermediateStops.filterNot(PlannedIntermediateStop::isCng)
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
                    }.distinctBy { it.cngStop?.mimitStationId ?: it.id }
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

    fun navigateBack() {
        consumeDirectNavigationRequest()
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
            PlannerStage.PREVIEW -> mutableUiState.value.copy(
                stage = PlannerStage.CONFIGURE_ROUTE,
                message = null,
            )
            PlannerStage.CONFIGURE_ROUTE -> mutableUiState.value.copy(
                stage = if (mutableUiState.value.baseRoute == null) {
                    PlannerStage.FOLLOW
                } else {
                    PlannerStage.PREVIEW
                },
                message = null,
            )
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
                stage = serverReturnStage,
                message = null,
            )
            PlannerStage.OPTIONS -> {
                val settings = mutableUiState.value
                val restored = if (optionsReturnStage == PlannerStage.SERVER_CONNECTION) settings
                else settings.withServerConnection(serverConnectionRepository.load())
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
        val location = navigationState.value.rawLocation ?: mutableUiState.value.followLocation
        if (location == null || System.currentTimeMillis() - location.timestampEpochMillis !in 0..60_000 ||
            !location.accuracyMeters.isFinite() || location.accuracyMeters !in 0.0..50.0
        ) {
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
        previewNavigation(route)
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
        previewNavigation(route)
        mutableUiState.value = state.withMapSafeSearchLabels().copy(
            stage = PlannerStage.NAVIGATION_PREVIEW,
            message = null,
        )
    }

    private fun previewNavigation(route: org.compass.cng.navigation.NavigationRoute) {
        navigationSession.preview(route.copy(fuelType = mutableUiState.value.effectiveFuelType))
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
        mutableUiState.value = mutableUiState.value.copy(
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
        mutableUiState.value = state.copy(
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

    fun deleteCngStopFromSummary(mimitStationId: String) {
        val state = mutableUiState.value
        val directRoute = state.baseRoute ?: return
        if (state.isBusy) return
        val remainingIds = navigationSession.state.value.route?.fuelStops
            ?.map { it.mimitStationId }
            ?.filterNot { it == mimitStationId }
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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
        requestJob = viewModelScope.launch(RoutingFuel(mutableUiState.value.effectiveFuelType)) {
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
                        message = if (error.cause is org.compass.cng.offline.OfflineRouteTimeout)
                            org.compass.cng.offline.OFFLINE_TIMEOUT_MESSAGE else error.failure.baseRouteMessage(),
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

    private fun openServerConnectionForFailure(message: String, returnStage: PlannerStage) {
        serverReturnStage = returnStage
        mutableUiState.value = mutableUiState.value
            .withServerConnection(serverConnectionRepository.load())
            .copy(
                stage = PlannerStage.SERVER_CONNECTION,
                operation = null,
                message = message,
                serverConnectionMessage = null,
            )
    }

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
        private val backendAvailability: org.compass.cng.offline.BackendAvailability =
            org.compass.cng.offline.BackendAvailability(),
        private val offlineRoutingStatus: kotlinx.coroutines.flow.StateFlow<org.compass.cng.offline.OfflineRoutingStatus> =
            kotlinx.coroutines.flow.MutableStateFlow(org.compass.cng.offline.OfflineRoutingStatus()),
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
                eventLogger = eventLogger,
            ) as T
        }
    }

    companion object {
        val INITIAL_ROUTE_ORIGIN: Coordinate = RoutePlannerUiState.DEFAULT_MAP_CENTER
        val INITIAL_ROUTE_DESTINATION: Coordinate = RoutePlannerUiState.DEFAULT_ROUTE_DESTINATION
    }
}

private fun String?.isGpsMessage(): Boolean = this?.let {
    it.startsWith("Segnale GPS") || it.startsWith("Impossibile ottenere la posizione")
} == true


private fun RoutePreviewFailure.placeSearchMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Ricerca non disponibile: controlla la connessione."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.SERVER -> "Il servizio di ricerca non è disponibile."
    RoutePreviewFailure.ROUTE_REQUIRED -> "Calcola prima un percorso."
    RoutePreviewFailure.STALE_SEARCH_CONTEXT ->
        "Il percorso è cambiato. Riapri Aggiungi tappa."
    RoutePreviewFailure.RATE_LIMITED -> "Troppe ricerche. Attendi e riprova."
    else -> "La risposta del servizio di ricerca non è valida."
}

private fun RoutePreviewFailure.requiresServerConfiguration(): Boolean =
    this == RoutePreviewFailure.NETWORK || this == RoutePreviewFailure.AUTHENTICATION

private data class ParsedCoordinate(
    val coordinate: Coordinate?,
    val message: String?,
)

private fun parseCoordinate(
    latitudeInput: String,
    longitudeInput: String,
    label: String,
): ParsedCoordinate {
    val latitude = latitudeInput.parseDecimal()
    val longitude = longitudeInput.parseDecimal()
    return when {
        latitude == null || latitude < -90 || latitude > 90 -> ParsedCoordinate(
            null,
            "Inserisci una latitudine valida per la $label, tra -90 e 90.",
        )
        longitude == null || longitude < -180 || longitude > 180 -> ParsedCoordinate(
            null,
            "Inserisci una longitudine valida per la $label, tra -180 e 180.",
        )
        else -> ParsedCoordinate(Coordinate(latitude, longitude), null)
    }
}

private fun String.isDecimalInput(): Boolean = matches(Regex("^[0-9]{0,4}([.,][0-9]{0,2})?$"))

private fun NavigationState.futurePlannerStops(): List<PlannedIntermediateStop> {
    val fuelProgress = if (fuelStopProgress.isNotEmpty()) {
        fuelStopProgress
    } else {
        listOfNotNull(nextFuelStop)
    }
    val intermediateProgress = if (intermediateStopProgress.isNotEmpty()) {
        intermediateStopProgress
    } else {
        listOfNotNull(nextIntermediateStop)
    }
    return buildList {
        fuelProgress
            .filter {
                it.lifecycle in setOf(
                    NavigationFuelStopLifecycle.PLANNED,
                    NavigationFuelStopLifecycle.APPROACHING,
                )
            }
            .forEach { progress ->
                val stop = progress.stop
                add(
                    stop.sequence to PlannedIntermediateStop(
                        id = "navigation-cng-${stop.sequence}-${stop.mimitStationId}",
                        location = stop.location,
                        locationMethod = RouteLocationMethod.SEARCH,
                        privateDisplayName = stop.name
                            ?: "Distributore ${route?.fuelType?.abbreviation.orEmpty()} ${stop.mimitStationId}",
                        cngStop = SelectedCngStop(
                            mimitStationId = stop.mimitStationId,
                            name = stop.name,
                            municipality = stop.municipality,
                            province = stop.province,
                            location = stop.location,
                            expectedArrivalAt = stop.expectedArrivalAt,
                            dwellTimeSeconds = stop.dwellTimeSeconds,
                            opening = stop.opening,
                            phone = stop.phone,
                            brand = stop.brand,
                            operator = stop.operator,
                            price = stop.price,
                        ),
                    ),
                )
            }
        intermediateProgress
            .filter {
                it.lifecycle in setOf(
                    NavigationIntermediateStopLifecycle.PLANNED,
                    NavigationIntermediateStopLifecycle.APPROACHING,
                )
            }
            .forEach { progress ->
                val stop = progress.stop
                add(
                    stop.sequence to PlannedIntermediateStop(
                        id = "navigation-stop-${stop.sequence}",
                        location = stop.location,
                        locationMethod = RouteLocationMethod.COORDINATES,
                        privateDisplayName = stop.mapLabel,
                    ),
                )
            }
    }.sortedBy { it.first }.map { it.second }
}

private fun String.isCoordinateInput(): Boolean = matches(Regex("^-?[0-9]{0,3}([.,][0-9]{0,6})?$"))

private fun String.parseDecimal(): Double? = replace(',', '.').toDoubleOrNull()

private fun Double.toCoordinateInput(): String = "%.6f".format(java.util.Locale.US, this)

private fun Double.toOneDecimalInput(): String = "%.1f".format(java.util.Locale.ITALIAN, this)

private fun intermediateStopAddedTimeMessage(
    extraDurationSeconds: Double,
    maximumAddedMinutes: Double,
): String = "La tappa aggiunge " +
    "${(extraDurationSeconds / 60.0).toOneDecimalInput()} min di guida, " +
    "oltre il limite di ${maximumAddedMinutes.toOneDecimalInput()} min."

private fun RoutePlannerUiState.originCoordinateOrNull(): Coordinate? = parseCoordinate(
    originLatitudeInput,
    originLongitudeInput,
    "partenza",
).coordinate

private fun RoutePlannerUiState.destinationCoordinateOrNull(): Coordinate? = parseCoordinate(
    destinationLatitudeInput,
    destinationLongitudeInput,
    "destinazione",
).coordinate

private fun RoutePlannerUiState.favoriteCandidate(endpoint: RouteEndpoint): Coordinate? =
    when (endpoint) {
        RouteEndpoint.ORIGIN -> originCoordinateOrNull().takeIf { originLocationMethod != null }
        RouteEndpoint.DESTINATION -> destinationCoordinateOrNull().takeIf {
            destinationLocationMethod != null
        }
        RouteEndpoint.INTERMEDIATE_STOP -> editingIntermediateStopId?.let { id ->
            plannedIntermediateStops.firstOrNull { it.id == id }?.location
        }
    }

private fun RoutePlannerUiState.alongRouteContext(): AlongRouteContext? {
    val direct = baseRoute ?: return null
    val multiLeg = intermediateStopsRoute?.takeIf {
        plannedIntermediateStops.isNotEmpty() &&
            it.legs.size == plannedIntermediateStops.size + 1
    }
    val activeLegs = multiLeg?.legs ?: listOf(direct)
    if (activeLegs.any { it.geometry.size < 2 }) return null
    val routeId = multiLeg?.navigation?.routeId ?: direct.navigation.routeId
    val encodedLegs = activeLegs.map { AlongRouteLeg(Polyline6Encoder.encode(it.geometry)) }
    val routeRevision = alongRouteRevision(routeId, encodedLegs)
    val maximumAddedMinutes = intermediateStopMaximumAddedMinutesInput.parseDecimal()
        ?.takeIf { it.isFinite() && it >= 0.0 }
        ?: return null
    return AlongRouteContext(
        routeId = routeId,
        routeRevision = routeRevision,
        origin = activeLegs.first().origin,
        finalDestination = activeLegs.last().destination,
        remainingWaypoints = multiLeg?.stops ?: emptyList(),
        legs = encodedLegs,
        allowHighways = activeLegs.all { it.allowsHighways },
        travelMode = direct.travelMode,
        baselineDurationSeconds = direct.durationSeconds,
        currentDurationSeconds = multiLeg?.durationSeconds ?: direct.durationSeconds,
        maximumTotalAddedDurationSeconds = maximumAddedMinutes * 60.0,
    )
}

internal fun alongRouteRevision(routeId: String, legs: List<AlongRouteLeg>): Int =
    legs.fold(routeId.hashCode()) { revision, leg ->
        31 * revision + leg.encodedPolyline6.hashCode()
    } and Int.MAX_VALUE

private const val DEFAULT_INTERMEDIATE_STOP_TIME_DIVISOR = 3.0

private fun Double.toInput(): String = if (this % 1.0 == 0.0) {
    toInt().toString()
} else {
    toString()
}

private fun RoutePlannerUiState.withVehicleProfiles(
    profiles: VehicleProfiles,
): RoutePlannerUiState {
    val selected = profiles.selectedProfile
    return copy(
        vehicleProfiles = profiles,
        effectiveRangeKmInput = selected?.effectiveCngRangeKm?.toInput()
            ?: effectiveRangeKmInput,
        reserveRangeKmInput = selected?.cngReserveKm?.toInput() ?: reserveRangeKmInput,
        effectiveGasolineRangeKmInput = selected?.effectiveGasolineRangeKm?.toInput().orEmpty(),
        gasolineReserveRangeKmInput = selected?.gasolineReserveKm?.toInput().orEmpty(),
    )
}

private fun RoutePlannerUiState.withServerConnection(
    connection: ServerConnection,
): RoutePlannerUiState = copy(
    serverBaseUrlInput = connection.baseUrl,
    serverUsernameInput = connection.username,
    serverPasswordInput = connection.password,
    serverAllowInsecureHttp = connection.allowInsecureHttp,
)

private fun RoutePlannerUiState.withMapSafeSearchLabels(): RoutePlannerUiState = copy(
    originDisplayName = if (originLocationMethod == RouteLocationMethod.SEARCH) {
        "Partenza selezionata"
    } else {
        originDisplayName
    },
    destinationDisplayName = if (destinationLocationMethod == RouteLocationMethod.SEARCH) {
        "Destinazione selezionata"
    } else {
        destinationDisplayName
    },
    intermediateStopDisplayName = if (
        intermediateStopLocationMethod == RouteLocationMethod.SEARCH
    ) {
        "Tappa intermedia"
    } else {
        intermediateStopDisplayName
    },
    intermediateStopAttributions = if (
        intermediateStopLocationMethod == RouteLocationMethod.SEARCH
    ) {
        emptyList()
    } else {
        intermediateStopAttributions
    },
)

private fun RoutePreviewFailure.baseRouteMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile contattare il server Compass."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile tra le coordinate impostate."
    RoutePreviewFailure.SERVER -> "Il servizio di routing non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito un percorso non valido."
    RoutePreviewFailure.STATION_NOT_FOUND,
    RoutePreviewFailure.STATION_UNAVAILABLE,
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE,
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La risposta del server non è valida."
}

private fun RoutePreviewFailure.candidateMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile cercare le stazioni: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile per la ricerca delle stazioni."
    RoutePreviewFailure.SERVER -> "La ricerca delle stazioni non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito stazioni non valide."
    RoutePreviewFailure.STATION_NOT_FOUND,
    RoutePreviewFailure.STATION_UNAVAILABLE,
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE,
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La ricerca delle stazioni non è più valida."
}

private fun RoutePreviewFailure.selectedRouteMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile ricalcolare il percorso: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile attraverso questa stazione."
    RoutePreviewFailure.STATION_NOT_FOUND -> "La stazione selezionata non esiste più."
    RoutePreviewFailure.STATION_UNAVAILABLE -> "La stazione selezionata non è raggiungibile."
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE -> {
        "Il percorso non conserva la riserva richiesta."
    }
    RoutePreviewFailure.SERVER -> "Il ricalcolo del percorso non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito un percorso non valido."
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La richiesta di ricalcolo non è più valida."
}

private fun RoutePreviewFailure.predictiveMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile valutare l'autonomia: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile per valutare l'autonomia."
    RoutePreviewFailure.SERVER -> "La valutazione predittiva non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito una previsione non valida."
    RoutePreviewFailure.STATION_NOT_FOUND,
    RoutePreviewFailure.STATION_UNAVAILABLE,
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE,
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La valutazione delle stazioni non è più valida."
}

private fun RoutePreviewFailure.selectedItineraryRouteMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile calcolare l'itinerario: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile attraverso tutte le stazioni."
    RoutePreviewFailure.STATION_NOT_FOUND -> "Una stazione del piano non esiste più."
    RoutePreviewFailure.STATION_UNAVAILABLE -> "Una stazione del piano non è raggiungibile."
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE -> {
        "Il percorso reale non conserva la riserva su tutte le tratte. Ricalcola il piano."
    }
    RoutePreviewFailure.SERVER -> "Il calcolo dell'itinerario carburante non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito un itinerario non valido."
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La richiesta dell'itinerario non è più valida."
}

private fun Coordinate.toStopCoordinateLabel(): String =
    "%.6f, %.6f".format(java.util.Locale.ROOT, latitude, longitude)

private fun List<PlannedIntermediateStop>.toNavigationStops(): List<NavigationOrderedStop> =
    map { stop ->
        NavigationOrderedStop(
            label = stop.privateDisplayName,
            cngStop = stop.cngStop,
        )
    }

private fun RouteWithIntermediateStops.preservesCngReserve(
    stops: List<PlannedIntermediateStop>,
    initialRangeKm: Double,
    fullRangeKm: Double,
    reserveKm: Double,
): Boolean {
    var availableRangeKm = initialRangeKm
    legs.forEachIndexed { index, leg ->
        availableRangeKm -= leg.distanceMeters / 1_000.0
        if (availableRangeKm < reserveKm) return false
        if (stops.getOrNull(index)?.isCng == true) availableRangeKm = fullRangeKm
    }
    return true
}
