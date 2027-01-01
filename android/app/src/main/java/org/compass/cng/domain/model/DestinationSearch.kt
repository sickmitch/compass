package org.compass.cng.domain.model

enum class DestinationKind {
    BUSINESS,
    ADDRESS,
    LOCALITY,
    UNKNOWN,
}

enum class DestinationSearchIntent {
    ORIGIN_SEARCH,
    DESTINATION_SEARCH,
    ADD_STOP_ALONG_ROUTE,
}

enum class DestinationSearchOperation {
    AUTOCOMPLETE,
    TEXT_SEARCH,
}

data class DestinationSearchContext(
    val location: Coordinate? = null,
    val biasRadiusMeters: Double? = null,
    val routeBounds: DestinationSearchBounds? = null,
)

data class DestinationSearchBounds(
    val southWest: Coordinate,
    val northEast: Coordinate,
)

data class DestinationSuggestRequest(
    val query: String,
    val sessionId: String,
    val revision: Int,
    val intent: DestinationSearchIntent,
    val operation: DestinationSearchOperation = DestinationSearchOperation.AUTOCOMPLETE,
    val context: DestinationSearchContext = DestinationSearchContext(),
)

data class DestinationSuggestion(
    val id: String,
    val provider: String,
    val providerRef: String,
    val kind: DestinationKind,
    val title: String,
    val subtitle: String?,
    val addressPreview: String?,
    val distanceMeters: Int?,
    val providerRank: Int,
    val attribution: String,
    val searchIntent: String? = null,
    val marginalAddedDurationSeconds: Double? = null,
    val totalAddedDurationSeconds: Double? = null,
    val withinTimeBudget: Boolean? = null,
    val insertionLegIndex: Int? = null,
    /** Set only for on-device results, which need no provider resolution. */
    val location: Coordinate? = null,
) {
    /** The server sent only the Place ID: Places UI Kit shows name and address. */
    val needsPlaceCard: Boolean get() = title.isBlank()
}

data class DestinationSuggestions(
    val sessionId: String,
    val revision: Int,
    val results: List<DestinationSuggestion>,
)

data class AddressComponent(
    val longText: String,
    val shortText: String?,
    val types: List<String>,
)

data class NormalizedAddress(
    val street: String?,
    val streetNumber: String?,
    val locality: String?,
    val province: String?,
    val region: String?,
    val postalCode: String?,
    val country: String?,
)

data class ResolvedDestinationSelection(
    val provider: String,
    val providerRef: String,
    val formattedAddress: String?,
    val addressComponents: List<AddressComponent>,
    val normalizedAddress: NormalizedAddress,
    val location: Coordinate,
    val kind: DestinationKind,
    val attribution: List<String>,
    val fieldSources: Map<String, String>,
)

/** Deliberately excludes Google title/address before entering a MapLibre surface. */
data class NavigationTarget(
    val location: Coordinate,
    val providerRef: String?,
    val mapLabel: String,
)

data class ResolvedDestination(
    val sessionId: String,
    val revision: Int,
    val selection: ResolvedDestinationSelection,
    val navigationTarget: NavigationTarget,
)

data class AlongRouteLeg(
    val encodedPolyline6: String,
)

data class AlongRouteContext(
    val routeId: String,
    val routeRevision: Int,
    val origin: Coordinate,
    val finalDestination: Coordinate,
    val remainingWaypoints: List<Coordinate>,
    val legs: List<AlongRouteLeg>,
    val allowHighways: Boolean = true,
    val travelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    val objective: RouteObjective = RouteObjective.TIME,
    val progressShapeIndex: Int? = null,
    val insertionLegIndex: Int? = null,
    val baselineDurationSeconds: Double? = null,
    val currentDurationSeconds: Double? = null,
    val maximumTotalAddedDurationSeconds: Double? = null,
)

data class AlongRouteSearchRequest(
    val query: String,
    val sessionId: String,
    val revision: Int,
    val route: AlongRouteContext?,
    val pageCursor: String? = null,
    val fullSearch: Boolean = false,
)

data class AlongRouteSearchResults(
    val sessionId: String,
    val revision: Int,
    val routeId: String,
    val routeRevision: Int,
    val routeFingerprint: String,
    val mode: String,
    val limitation: String,
    val nextPageCursor: String?,
    val results: List<DestinationSuggestion>,
)
