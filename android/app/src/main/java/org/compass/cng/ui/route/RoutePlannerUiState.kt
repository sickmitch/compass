package org.compass.cng.ui.route

import org.compass.cng.domain.fuel.FuelPair
import org.compass.cng.domain.fuel.FuelType


import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.model.NearbyFuelStation
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.AlongRouteSearchResults
import org.compass.cng.domain.model.DestinationSearchIntent
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.domain.model.ResolvedDestination
import org.compass.cng.domain.model.PlaceSearchResult
import org.compass.cng.domain.model.PlaceSearchSource
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.RankedCngStation
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.RouteWithIntermediateStop
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.navigation.NavigationFuelPlan
import org.compass.cng.navigation.NavigationLocation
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
    /** Chosen from the nearest-stations list in follow mode. */
    FUEL_STATION,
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
    /** Added by an accepted two-fuel plan: planning again replaces it. */
    val addedByFuelPlan: Boolean = false,
) {
    val mapLabel: String get() = cngStop?.name ?: privateDisplayName
    val isCng: Boolean get() = cngStop != null

    /** Fuel bought at this stop, or null for an ordinary waypoint. */
    fun fuelType(primary: FuelType): FuelType? = cngStop?.let { it.fuelType ?: primary }

    /** False for the stops that a new fuel plan replaces with its own. */
    fun staysWhenPlanning(primary: FuelType): Boolean = !refillsPrimary(primary) && !addedByFuelPlan

    fun refillsPrimary(primary: FuelType): Boolean = fuelType(primary) == primary

    /** A stop for a replaced primary fuel goes; the others stay if the new vehicle uses them. */
    fun survivesFuelChange(previous: FuelType, next: FuelPair): Boolean {
        val fuel = fuelType(previous) ?: return true
        return fuel in next.stopFuels && (fuel != previous || next.primary == previous)
    }
}

data class NearbyFuelSearch(
    val stations: List<NearbyFuelStation> = emptyList(),
    val loading: Boolean = true,
    val message: String? = null,
    /** True while missing driving times are still being calculated. */
    val etaLoading: Boolean = false,
    /** Results came from the offline package: prices are not available. */
    val offline: Boolean = false,
    /** Instant the driving times refer to, for the arrival clock. */
    val computedAtEpochMillis: Long? = null,
)

data class ActiveFuelChange(val fuels: FuelPair, val fullRangeKm: Double?, val reserveKm: Double) {
    val fuelType: FuelType get() = fuels.primary
}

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
    /** Favorite whose origin the user has to confirm before using it. */
    val favoriteOriginQuestion: FavoritePlace? = null,
    val intermediateStopNameInput: String = "",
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
    /** Two-tank plan the driver accepted for [predictiveSuggestion]; read it through [activeFuelTanks]. */
    val acceptedFuelTanks: NavigationFuelPlan? = null,
    val message: String? = null,
    val vehicleProfiles: VehicleProfiles = VehicleProfiles(),
    val manualFuelPreference: FuelType? = FuelType.CNG,
    val manualReserveFuelPreference: FuelType = FuelType.GASOLINE,
    /** Fuel of the manual stop being searched; null means the primary fuel. */
    val manualStopFuel: FuelType? = null,
    val vehicleProfileFuel: FuelType? = null,
    val vehicleProfileReserveFuel: FuelType = FuelType.GASOLINE,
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
    /** The chosen objective of new car routes. A computed route states the one it really uses. */
    val routeObjective: RouteObjective = RouteObjective.TIME,
    val highwayConfirmationPromptVisible: Boolean = false,
    val highwayUseConfirmed: Boolean = false,
    val backendSystemInfo: BackendSystemInfo? = null,
    val backendSystemInfoLoading: Boolean = false,
    val backendSystemInfoError: String? = null,
    val favoritePlaceMessage: String? = null,
    val serverConnectionMessage: String? = null,
) {
    val manualFuels: FuelPair
        get() = FuelPair.of(manualFuelPreference ?: FuelType.CNG, manualReserveFuelPreference)

    val effectiveFuels: FuelPair get() = vehicleProfiles.selectedProfile?.fuels ?: manualFuels

    val effectiveFuelType: FuelType get() = effectiveFuels.primary

    /** Liquid fuel used after the gas, or null for a gasoline-only or diesel-only vehicle. */
    val reserveFuelType: FuelType? get() = effectiveFuels.reserve

    /** False only on a server known to be older: an unknown version answers for itself. */
    val mixedFuelSupported: Boolean get() = backendSystemInfo?.supportsMixedFuel != false

    /** Dropping or replacing the proposal also drops its accepted tanks. */
    val activeFuelTanks: NavigationFuelPlan?
        get() = acceptedFuelTanks?.takeIf {
            predictiveSuggestion?.state == PredictiveSuggestionState.MIXED_FUEL
        }

    val activeStopFuel: FuelType
        get() = manualStopFuel?.takeIf { it in effectiveFuels.stopFuels } ?: effectiveFuelType

    /**
     * Blocks choosing gasoline or diesel as the vehicle fuel only on a server known to be older.
     * Being offline does not: the choice is a preference and may precede the first connection.
     */
    val liquidFuelSelectionNotice: String?
        get() = liquidFuelNotice(online = true, backend = backendSystemInfo)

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
