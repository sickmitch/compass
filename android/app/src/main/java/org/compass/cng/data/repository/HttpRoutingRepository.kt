package org.compass.cng.data.repository

import java.time.DateTimeException
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.compass.cng.data.api.ApiClientException
import org.compass.cng.data.api.ApiManeuver
import org.compass.cng.data.api.ApiMixedFuelLeg
import org.compass.cng.data.api.ApiMixedFuelPlan
import org.compass.cng.data.api.ApiOpeningEvaluation
import org.compass.cng.data.api.ApiCngPrice
import org.compass.cng.data.api.ApiRankedCandidate
import org.compass.cng.data.api.ApiRoute
import org.compass.cng.data.api.ApiRouteLeg
import org.compass.cng.data.api.ApiRouteSpeedLimit
import org.compass.cng.data.api.ApiNavigationTiming
import org.compass.cng.data.api.CompassApiClient
import org.compass.cng.data.api.toApiCngPrice
import org.compass.cng.data.search.NoOpPlaceSearchCache
import org.compass.cng.data.search.PlaceSearchCache
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.NEAREST_FUEL_STATION_RADIUS_METERS
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.fuel.routingFuel
import org.compass.cng.domain.geometry.Polyline6Decoder
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.CngItineraryRouteLeg
import org.compass.cng.domain.model.CngRouteLeg
import org.compass.cng.domain.model.CngRouteLegKind
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.AlongRouteSearchRequest
import org.compass.cng.domain.model.AlongRouteSearchResults
import org.compass.cng.domain.model.AddressComponent
import org.compass.cng.domain.model.DestinationKind
import org.compass.cng.domain.model.DestinationSuggestRequest
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.domain.model.DestinationSuggestions
import org.compass.cng.domain.model.NavigationTarget
import org.compass.cng.domain.model.NormalizedAddress
import org.compass.cng.domain.model.ResolvedDestination
import org.compass.cng.domain.model.ResolvedDestinationSelection
import org.compass.cng.domain.model.GasolineFallback
import org.compass.cng.domain.model.MixedFuelLeg
import org.compass.cng.domain.model.MixedFuelPlan
import org.compass.cng.domain.model.MixedFuelStop
import org.compass.cng.domain.model.ReserveFuelRequest
import org.compass.cng.domain.model.Maneuver
import org.compass.cng.domain.model.ManeuverSign
import org.compass.cng.domain.model.ManeuverSignElement
import org.compass.cng.domain.model.NavigationTiming
import org.compass.cng.domain.model.OpeningAtEta
import org.compass.cng.domain.model.OpeningState
import org.compass.cng.domain.model.OpeningValidation
import org.compass.cng.domain.model.PlaceKind
import org.compass.cng.domain.model.PlaceSearchResult
import org.compass.cng.domain.model.PlaceSearchResults
import org.compass.cng.domain.model.PlaceSearchSource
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
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithIntermediateStop
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.RouteSpeedLimit
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.withoutRepeatedPoints
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.RoutingObjective
import org.compass.cng.domain.model.routingObjective

class HttpRoutingRepository(
    private val apiClient: CompassApiClient,
    private val placeSearchCache: PlaceSearchCache = NoOpPlaceSearchCache,
    private val eventLogger: (String) -> Unit = {},
    /** False when Places UI Kit shows the results: the server then reads only Place IDs and coordinates. */
    private val placeNames: Boolean = true,
) : RoutingRepository {
    override suspend fun nearestFuelStations(position: Coordinate, allowHighways: Boolean, count: Int):
        List<org.compass.cng.domain.model.NearbyFuelStation> = mapFailures {
        val nearest = try {
            apiClient.nearestFuelStations(position, count, NEAREST_FUEL_STATION_RADIUS_METERS, allowHighways)
        } catch (error: ApiClientException.Http) {
            if (error.statusCode != 404) throw error
            null
        }
        nearest?.stations?.map { station ->
            org.compass.cng.domain.model.NearbyFuelStation(
                station.id, station.name, station.municipality,
                Coordinate(station.location.latitude, station.location.longitude),
                station.distanceMeters, station.price?.toApiCngPrice()?.toCngPrice(),
                station.roadDistanceMeters, station.roadDurationSeconds,
            )
        } ?: run {
            // Backends before /fuel/stations/nearest: straight-line order, no road costs.
            eventLogger("nearest_fuel_stations fallback=straight_line")
            apiClient.nearbyFuelStations(position, "", NEAREST_FUEL_STATION_RADIUS_METERS, count).map { station ->
                org.compass.cng.domain.model.NearbyFuelStation(
                    station.id, station.name, station.municipality,
                    Coordinate(station.location.latitude, station.location.longitude),
                    station.distanceMeters, station.price?.toApiCngPrice()?.toCngPrice(),
                )
            }
        }
    }

    override suspend fun searchAlongRoute(
        request: AlongRouteSearchRequest,
    ): AlongRouteSearchResults = mapFailures {
        val response = apiClient.searchAlongRoute(
            org.compass.cng.data.api.ApiAlongRouteSearchRequest(
                query = request.query,
                sessionId = request.sessionId,
                revision = request.revision,
                route = request.route,
                pageCursor = request.pageCursor,
                fullSearch = request.fullSearch,
                placeNames = placeNames,
            ),
        )
        AlongRouteSearchResults(
            sessionId = response.sessionId,
            revision = response.revision,
            routeId = response.routeId,
            routeRevision = response.routeRevision,
            routeFingerprint = response.routeFingerprint,
            mode = response.mode,
            limitation = response.limitation,
            nextPageCursor = response.nextPageCursor,
            results = response.results.map { result ->
                DestinationSuggestion(
                    id = result.id,
                    provider = result.provider,
                    providerRef = result.providerRef,
                    kind = result.kind.toDestinationKind(),
                    title = result.title,
                    subtitle = result.subtitle,
                    addressPreview = result.addressPreview,
                    distanceMeters = result.distanceMeters,
                    providerRank = result.providerRank,
                    attribution = result.attribution,
                    searchIntent = result.searchIntent,
                    marginalAddedDurationSeconds = result.marginalAddedDurationSeconds,
                    totalAddedDurationSeconds = result.totalAddedDurationSeconds,
                    withinTimeBudget = result.withinTimeBudget,
                    insertionLegIndex = result.insertionLegIndex,
                )
            },
        )
    }

    override suspend fun resolveAlongRoute(
        search: AlongRouteSearchResults,
        suggestion: DestinationSuggestion,
        currentRoute: org.compass.cng.domain.model.AlongRouteContext,
    ): ResolvedDestination = mapFailures {
        apiClient.resolveAlongRoute(search.toApi(), suggestion.providerRef, currentRoute).toDomain()
    }

    override suspend fun suggestDestinations(
        request: DestinationSuggestRequest,
    ): DestinationSuggestions = mapFailures {
        val response = apiClient.suggestDestinations(
            org.compass.cng.data.api.ApiDestinationSuggestRequest(
                query = request.query,
                sessionId = request.sessionId,
                revision = request.revision,
                intent = request.intent.name,
                operation = request.operation.name.lowercase(),
                context = request.context,
                placeNames = placeNames,
            ),
        )
        DestinationSuggestions(
            sessionId = response.sessionId,
            revision = response.revision,
            results = response.results.map { result ->
                DestinationSuggestion(
                    id = result.id,
                    provider = result.provider,
                    providerRef = result.providerRef,
                    kind = result.kind.toDestinationKind(),
                    title = result.title,
                    subtitle = result.subtitle,
                    addressPreview = result.addressPreview,
                    distanceMeters = result.distanceMeters,
                    providerRank = result.providerRank,
                    attribution = result.attribution,
                    searchIntent = result.searchIntent,
                    marginalAddedDurationSeconds = result.marginalAddedDurationSeconds,
                    totalAddedDurationSeconds = result.totalAddedDurationSeconds,
                    withinTimeBudget = result.withinTimeBudget,
                )
            },
        )
    }

    override suspend fun resolveDestination(
        sessionId: String,
        revision: Int,
        suggestion: DestinationSuggestion,
    ): ResolvedDestination = mapFailures {
        val response = apiClient.resolveDestination(
            sessionId,
            revision,
            suggestion.provider,
            suggestion.providerRef,
        )
        ResolvedDestination(
            sessionId = response.sessionId,
            revision = response.revision,
            selection = ResolvedDestinationSelection(
                provider = response.provider,
                providerRef = response.providerRef,
                formattedAddress = response.formattedAddress,
                addressComponents = response.addressComponents.map {
                    AddressComponent(it.longText, it.shortText, it.types)
                },
                normalizedAddress = NormalizedAddress(
                    street = response.normalizedAddress.street,
                    streetNumber = response.normalizedAddress.streetNumber,
                    locality = response.normalizedAddress.locality,
                    province = response.normalizedAddress.province,
                    region = response.normalizedAddress.region,
                    postalCode = response.normalizedAddress.postalCode,
                    country = response.normalizedAddress.country,
                ),
                location = response.coordinate,
                kind = response.kind.toDestinationKind(),
                attribution = response.attribution,
                fieldSources = response.fieldSources,
            ),
            navigationTarget = NavigationTarget(
                location = response.navigationCoordinate,
                providerRef = response.navigationProviderRef,
                mapLabel = response.mapLabel,
            ),
        )
    }

    override suspend fun locatePlace(placeId: String): Pair<String, Coordinate>? = mapFailures {
        try {
            apiClient.locatePlace(placeId)
        } catch (error: ApiClientException.Http) {
            if (error.code == "place_not_found") null else throw error
        }
    }

    override suspend fun searchPlaces(query: String, limit: Int): PlaceSearchResults {
        return try {
            val live = mapFailures {
                val response = apiClient.searchPlaces(query, limit)
                PlaceSearchResults(
                    query = response.query,
                    results = response.results.map { result ->
                        PlaceSearchResult(
                            id = result.id,
                            displayName = result.displayName,
                            address = result.address,
                            location = Coordinate(result.latitude, result.longitude),
                            kind = when (result.kind) {
                                "address" -> PlaceKind.ADDRESS
                                "locality" -> PlaceKind.LOCALITY
                                "poi" -> PlaceKind.POI
                                "coordinate" -> PlaceKind.COORDINATE
                                else -> PlaceKind.UNKNOWN
                            },
                            category = result.category,
                            poiName = result.poiName,
                            provider = result.provider,
                        )
                    },
                    cacheable = response.cacheable,
                    source = PlaceSearchSource.LIVE,
                )
            }
            if (live.cacheable) {
                placeSearchCache.put(live)
            }
            eventLogger(
                "place search completed: result_count=${live.results.size} " +
                    "cacheable=${live.cacheable}",
            )
            live
        } catch (error: RoutePreviewException) {
            if (error.failure in setOf(RoutePreviewFailure.NETWORK, RoutePreviewFailure.SERVER)) {
                placeSearchCache.get(query)?.let { cached ->
                    eventLogger(
                        "place search cache fallback: failure=${error.failure.name} " +
                            "result_count=${cached.results.size}",
                    )
                    return cached
                }
            }
            throw error
        }
    }

    override suspend fun previewRoute(
        origin: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
    ): RoutePreview = previewRoute(origin, destination, originDirection, allowHighways = true)

    override suspend fun previewRoute(
        origin: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
    ): RoutePreview = mapFailures {
        apiClient.getRoute(origin, destination, originDirection, allowHighways)
            .toRoutePreview(origin, destination, allowHighways, objective = routingObjective())
    }

    override suspend fun previewRoute(
        origin: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
        travelMode: RouteTravelMode,
    ): RoutePreview = mapFailures {
        apiClient.getRoute(origin, destination, originDirection, allowHighways, travelMode)
            .toRoutePreview(origin, destination, allowHighways, travelMode, routingObjective(travelMode))
    }

    override suspend fun routeWithIntermediateStop(
        origin: Coordinate,
        intermediateStop: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
    ): RouteWithIntermediateStop = routeWithIntermediateStop(
        origin, intermediateStop, destination, originDirection, allowHighways = true,
    )

    override suspend fun routeWithIntermediateStop(
        origin: Coordinate,
        intermediateStop: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
    ): RouteWithIntermediateStop = mapFailures {
        val response = apiClient.getRouteWithIntermediateStop(
            origin,
            intermediateStop,
            destination,
            originDirection,
            allowHighways,
        )
        RouteWithIntermediateStop(
            stop = response.intermediateStop,
            distanceMeters = response.distanceMeters,
            durationSeconds = response.durationSeconds,
            legs = response.legs.mapIndexed { index, leg ->
                leg.toRoutePreview(
                    provider = response.provider,
                    allowHighways = allowHighways,
                    objective = routingObjective(),
                    navigation = response.navigation.toLegNavigationTiming(
                        sequence = index + 1,
                        durationSeconds = leg.durationSeconds,
                    ),
                )
            },
            provider = response.provider,
            navigation = response.navigation.toNavigationTiming(),
        )
    }

    override suspend fun routeWithIntermediateStop(
        origin: Coordinate,
        intermediateStop: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
        travelMode: RouteTravelMode,
    ): RouteWithIntermediateStop = mapFailures {
        val response = apiClient.getRouteWithIntermediateStop(
            origin, intermediateStop, destination, originDirection, allowHighways, travelMode,
        )
        RouteWithIntermediateStop(
            stop = response.intermediateStop,
            distanceMeters = response.distanceMeters,
            durationSeconds = response.durationSeconds,
            legs = response.legs.mapIndexed { index, leg ->
                leg.toRoutePreview(
                    provider = response.provider,
                    allowHighways = allowHighways,
                    travelMode = travelMode,
                    objective = routingObjective(travelMode),
                    navigation = response.navigation.toLegNavigationTiming(
                        sequence = index + 1,
                        durationSeconds = leg.durationSeconds,
                    ),
                )
            },
            provider = response.provider,
            navigation = response.navigation.toNavigationTiming(),
        )
    }

    override suspend fun routeWithIntermediateStops(
        origin: Coordinate,
        intermediateStops: List<Coordinate>,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
    ): RouteWithIntermediateStops = routeWithIntermediateStops(
        origin, intermediateStops, destination, originDirection, allowHighways = true,
    )

    override suspend fun routeWithIntermediateStops(
        origin: Coordinate,
        intermediateStops: List<Coordinate>,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
    ): RouteWithIntermediateStops = mapFailures {
        val response = apiClient.getRouteWithIntermediateStops(
            origin,
            intermediateStops,
            destination,
            originDirection,
            allowHighways,
        )
        RouteWithIntermediateStops(
            stops = response.intermediateStops,
            distanceMeters = response.distanceMeters,
            durationSeconds = response.durationSeconds,
            legs = response.legs.mapIndexed { index, leg ->
                leg.toRoutePreview(
                    provider = response.provider,
                    allowHighways = allowHighways,
                    objective = routingObjective(),
                    navigation = response.navigation.toLegNavigationTiming(
                        sequence = index + 1,
                        durationSeconds = leg.durationSeconds,
                    ),
                )
            },
            provider = response.provider,
            navigation = response.navigation.toNavigationTiming(),
        )
    }

    override suspend fun routeWithIntermediateStops(
        origin: Coordinate,
        intermediateStops: List<Coordinate>,
        destination: Coordinate,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
        travelMode: RouteTravelMode,
    ): RouteWithIntermediateStops = mapFailures {
        val response = apiClient.getRouteWithIntermediateStops(
            origin, intermediateStops, destination, originDirection, allowHighways, travelMode,
        )
        RouteWithIntermediateStops(
            stops = response.intermediateStops,
            distanceMeters = response.distanceMeters,
            durationSeconds = response.durationSeconds,
            legs = response.legs.mapIndexed { index, leg ->
                leg.toRoutePreview(
                    provider = response.provider,
                    allowHighways = allowHighways,
                    travelMode = travelMode,
                    objective = routingObjective(travelMode),
                    navigation = response.navigation.toLegNavigationTiming(
                        sequence = index + 1,
                        durationSeconds = leg.durationSeconds,
                    ),
                )
            },
            provider = response.provider,
            navigation = response.navigation.toNavigationTiming(),
        )
    }

    override suspend fun rankedCngStations(
        origin: Coordinate,
        destination: Coordinate,
        effectiveCngRangeKm: Double,
        maximumDetourMinutes: Double,
        departureAt: OffsetDateTime,
    ): RankedCngStations = rankedCngStations(
        origin, destination, effectiveCngRangeKm, maximumDetourMinutes, departureAt,
        allowHighways = true,
    )

    override suspend fun rankedCngStations(
        origin: Coordinate,
        destination: Coordinate,
        effectiveCngRangeKm: Double,
        maximumDetourMinutes: Double,
        departureAt: OffsetDateTime,
        allowHighways: Boolean,
    ): RankedCngStations = mapFailures {
        require(effectiveCngRangeKm > 0) { "effective CNG range must be positive" }
        require(maximumDetourMinutes >= 0) { "maximum detour must not be negative" }
        val response = apiClient.getRankedCngCandidates(
            origin = origin,
            destination = destination,
            effectiveCngRangeKm = effectiveCngRangeKm,
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = departureAt.toString(),
            allowHighways = allowHighways,
        )
        val candidates = response.candidates.map(ApiRankedCandidate::toRankedCngStation)
        require(candidates.map { it.ranking.rank } == (1..candidates.size).toList()) {
            "candidate ranking is not contiguous"
        }
        RankedCngStations(
            departureAt = OffsetDateTime.parse(response.departureAt),
            maximumDetourMinutes = response.maximumDetourMinutes,
            baseRoute = response.baseRoute.toRoutePreview(
                origin, destination, allowHighways, objective = routingObjective(),
            ),
            candidates = candidates,
            effectiveCngRangeKm = effectiveCngRangeKm,
        )
    }

    override suspend fun rankedCngStationsAlongItinerary(
        origin: Coordinate,
        destination: Coordinate,
        intermediateStops: List<Coordinate>,
        effectiveCngRangeKm: Double?,
        maximumDetourMinutes: Double,
        departureAt: OffsetDateTime,
    ): RankedCngStations = rankedCngStationsAlongItinerary(
        origin, destination, intermediateStops, effectiveCngRangeKm,
        maximumDetourMinutes, departureAt, allowHighways = true,
    )

    override suspend fun rankedCngStationsAlongItinerary(
        origin: Coordinate,
        destination: Coordinate,
        intermediateStops: List<Coordinate>,
        effectiveCngRangeKm: Double?,
        maximumDetourMinutes: Double,
        departureAt: OffsetDateTime,
        allowHighways: Boolean,
    ): RankedCngStations = mapFailures {
        require(effectiveCngRangeKm != null || !routingFuel().isGas) {
            "a gas search needs the vehicle range"
        }
        require(effectiveCngRangeKm == null || effectiveCngRangeKm > 0) {
            "effective CNG range must be positive"
        }
        require(maximumDetourMinutes >= 0) { "maximum detour must not be negative" }
        require(intermediateStops.size <= 8) { "at most 8 intermediate stops are supported" }
        val response = apiClient.getRankedCngCandidates(
            origin = origin,
            destination = destination,
            effectiveCngRangeKm = effectiveCngRangeKm,
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = departureAt.toString(),
            intermediateStops = intermediateStops,
            allowHighways = allowHighways,
        )
        val candidates = response.candidates.map(ApiRankedCandidate::toRankedCngStation)
        require(candidates.map { it.ranking.rank } == (1..candidates.size).toList()) {
            "candidate ranking is not contiguous"
        }
        RankedCngStations(
            departureAt = OffsetDateTime.parse(response.departureAt),
            maximumDetourMinutes = response.maximumDetourMinutes,
            baseRoute = response.baseRoute.toRoutePreview(
                origin, destination, allowHighways, objective = routingObjective(),
            ),
            candidates = candidates,
            effectiveCngRangeKm = effectiveCngRangeKm,
        )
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
    ): PredictiveCngSuggestion = predictiveCngStations(
        origin, destination, effectiveCngRangeKm, estimatedRemainingCngRangeKm,
        reserveCngRangeKm, maximumDetourMinutes, departureAt, excludedMimitStationIds,
        estimatedRemainingGasolineRangeKm, reserveGasolineRangeKm, originDirection,
        allowHighways = true,
    )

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
        allowHighways: Boolean,
    ): PredictiveCngSuggestion = predictiveCngStationsInternal(
        origin = origin,
        destination = destination,
        intermediateStops = emptyList(),
        effectiveCngRangeKm = effectiveCngRangeKm,
        estimatedRemainingCngRangeKm = estimatedRemainingCngRangeKm,
        reserveCngRangeKm = reserveCngRangeKm,
        maximumDetourMinutes = maximumDetourMinutes,
        departureAt = departureAt,
        excludedMimitStationIds = excludedMimitStationIds,
        estimatedRemainingGasolineRangeKm = estimatedRemainingGasolineRangeKm,
        reserveGasolineRangeKm = reserveGasolineRangeKm,
        originDirection = originDirection,
        allowHighways = allowHighways,
    )

    private suspend fun predictiveCngStationsInternal(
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
        allowHighways: Boolean,
    ): PredictiveCngSuggestion = plan(
        origin, destination, intermediateStops, effectiveCngRangeKm, estimatedRemainingCngRangeKm,
        reserveCngRangeKm, maximumDetourMinutes, departureAt, excludedMimitStationIds,
        estimatedRemainingGasolineRangeKm, reserveGasolineRangeKm, originDirection, allowHighways,
        reserveFuel = null,
    )

    override suspend fun planWithReserveFuel(
        origin: Coordinate,
        destination: Coordinate,
        intermediateStops: List<Coordinate>,
        effectiveCngRangeKm: Double,
        estimatedRemainingCngRangeKm: Double,
        reserveCngRangeKm: Double,
        reserveFuel: ReserveFuelRequest,
        maximumDetourMinutes: Double,
        departureAt: OffsetDateTime,
        excludedMimitStationIds: Set<String>,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
    ): PredictiveCngSuggestion = plan(
        origin, destination, intermediateStops, effectiveCngRangeKm, estimatedRemainingCngRangeKm,
        reserveCngRangeKm, maximumDetourMinutes, departureAt, excludedMimitStationIds,
        null, null, originDirection, allowHighways, reserveFuel,
    )

    private suspend fun plan(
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
        allowHighways: Boolean,
        reserveFuel: ReserveFuelRequest?,
    ): PredictiveCngSuggestion = mapFailures {
        val distinctStops = intermediateStops.withoutRepeatedPoints()
        require(intermediateStops.size <= 8) { "at most 8 intermediate stops are supported" }
        require(effectiveCngRangeKm > 0) { "effective CNG range must be positive" }
        require(
            estimatedRemainingCngRangeKm >= 0 &&
                estimatedRemainingCngRangeKm <= effectiveCngRangeKm,
        ) {
            "estimated remaining range is outside vehicle range"
        }
        require(
            reserveCngRangeKm >= 0 && (
                reserveCngRangeKm < estimatedRemainingCngRangeKm ||
                    // With a reserve fuel the trip can start without usable gas.
                    (reserveFuel != null && reserveCngRangeKm == estimatedRemainingCngRangeKm)
                ),
        ) {
            "reserve range must be below remaining range"
        }
        require(
            (estimatedRemainingGasolineRangeKm == null) == (reserveGasolineRangeKm == null),
        ) { "gasoline remaining range and reserve must be supplied together" }
        if (estimatedRemainingGasolineRangeKm != null && reserveGasolineRangeKm != null) {
            require(
                estimatedRemainingGasolineRangeKm > 0 &&
                    reserveGasolineRangeKm >= 0 &&
                    reserveGasolineRangeKm < estimatedRemainingGasolineRangeKm,
            ) { "gasoline reserve must be below remaining range" }
        }
        require(maximumDetourMinutes >= 0) { "maximum detour must not be negative" }
        require(excludedMimitStationIds.size <= 32) {
            "at most 32 MIMIT station IDs may be excluded"
        }
        require(excludedMimitStationIds.all { id ->
            id.isNotEmpty() && id.length <= 32 && id.all { character ->
                character in '0'..'9'
            }
        }) { "excluded MIMIT station IDs must be numeric" }
        val response = apiClient.getPredictiveCngCandidates(
            origin = origin,
            destination = destination,
            effectiveCngRangeKm = effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = estimatedRemainingCngRangeKm,
            reserveCngRangeKm = reserveCngRangeKm,
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = departureAt.toString(),
            excludedMimitStationIds = excludedMimitStationIds,
            estimatedRemainingGasolineRangeKm = estimatedRemainingGasolineRangeKm,
            reserveGasolineRangeKm = reserveGasolineRangeKm,
            originDirection = originDirection,
            intermediateStops = distinctStops,
            allowHighways = allowHighways,
            reserveFuel = reserveFuel?.copy(
                refuelStopIndexes = reserveFuel.refuelStopIndexes
                    .map(intermediateStops::stopIndexAfterCollapse).toSet(),
            ),
        )
        require(response.excludedMimitStationIds.toSet() == excludedMimitStationIds) {
            "server did not acknowledge the excluded MIMIT station IDs"
        }
        val candidates = response.candidates.map { predictive ->
            PredictiveCngStation(
                station = predictive.candidate.toRankedCngStation(),
                estimatedRemainingRangeAtArrivalKm = (
                    predictive.estimatedRemainingRangeAtArrivalKm
                ),
                reserveMarginAtArrivalKm = predictive.reserveMarginAtArrivalKm,
            )
        }
        require(candidates.map { it.station.ranking.rank } == (1..candidates.size).toList()) {
            "predictive candidate ranking is not contiguous"
        }
        PredictiveCngSuggestion(
            state = response.suggestionState.toPredictiveSuggestionState(),
            departureAt = OffsetDateTime.parse(response.departureAt),
            maximumDetourMinutes = response.maximumDetourMinutes,
            baseRoute = response.baseRoute.toRoutePreview(
                origin, destination, allowHighways, objective = routingObjective(),
            ),
            rangeBasis = PredictiveRangeBasis(
                effectiveCngRangeKm = response.rangeBasis.effectiveCngRangeKm,
                estimatedRemainingCngRangeKm = (
                    response.rangeBasis.estimatedRemainingCngRangeKm
                ),
                reserveCngRangeKm = response.rangeBasis.reserveCngRangeKm,
                usableRangeBeforeReserveKm = response.rangeBasis.usableRangeBeforeReserveKm,
                remainingRouteDistanceKm = response.rangeBasis.remainingRouteDistanceKm,
                rangeShortfallToDestinationKm = response.rangeBasis.rangeShortfallToDestinationKm,
                destinationReachableWithReserve = (
                    response.rangeBasis.destinationReachableWithReserve
                ),
                consumptionModel = response.rangeBasis.consumptionModel,
            ),
            candidates = candidates,
            itinerary = response.itinerary?.let { itinerary ->
                PredictiveCngItinerary(
                    stops = itinerary.stops.map { stop ->
                        PredictiveItineraryStop(
                            sequence = stop.sequence,
                            station = SelectedCngStop(
                                mimitStationId = stop.mimitStationId,
                                name = stop.name,
                                municipality = stop.municipality,
                                province = stop.province,
                                location = Coordinate(stop.latitude, stop.longitude),
                            ),
                            arrivalAt = OffsetDateTime.parse(stop.arrivalAt),
                            legDistanceMeters = stop.legDistanceMeters,
                            legDurationSeconds = stop.legDurationSeconds,
                            availableRangeAtDepartureKm = stop.availableRangeAtDepartureKm,
                            estimatedRemainingRangeAtArrivalKm = (
                                stop.estimatedRemainingRangeAtArrivalKm
                            ),
                            reserveMarginAtArrivalKm = stop.reserveMarginAtArrivalKm,
                            opening = stop.opening.toOpeningAtEta(),
                            phone = stop.phone,
                            brand = stop.brand,
                            operator = stop.operator,
                            osmMatchConfidence = stop.osmMatchConfidence,
                            price = stop.price?.toCngPrice(),
                            insertionLegIndex = intermediateStops.legIndexBeforeCollapse(stop.insertionLegIndex),
                            dwellTimeSeconds = stop.dwellTimeSeconds,
                        )
                    },
                    destinationLeg = PredictiveDestinationLeg(
                        distanceMeters = itinerary.destinationLeg.distanceMeters,
                        durationSeconds = itinerary.destinationLeg.durationSeconds,
                        availableRangeAtDepartureKm = (
                            itinerary.destinationLeg.availableRangeAtDepartureKm
                        ),
                        estimatedRemainingRangeAtArrivalKm = (
                            itinerary.destinationLeg.estimatedRemainingRangeAtArrivalKm
                        ),
                        reserveMarginAtArrivalKm = (
                            itinerary.destinationLeg.reserveMarginAtArrivalKm
                        ),
                        destinationEta = OffsetDateTime.parse(
                            itinerary.destinationLeg.destinationEta,
                        ),
                    ),
                    totalDistanceMeters = itinerary.totalDistanceMeters,
                    totalDurationSeconds = itinerary.totalDurationSeconds,
                    totalRefuelingDwellSeconds = itinerary.totalRefuelingDwellSeconds,
                    totalTripDurationSeconds = itinerary.totalTripDurationSeconds,
                    refuelAssumption = itinerary.refuelAssumption,
                    distanceModel = itinerary.distanceModel,
                    waypointDwellSeconds = if (reserveFuel?.refuelStopIndexes.isNullOrEmpty()) {
                        0.0
                    } else {
                        itinerary.totalRefuelingDwellSeconds - itinerary.stops.sumOf { it.dwellTimeSeconds }
                    },
                )
            },
            reserveFuel = reserveFuel,
            mixedFuelPlan = response.mixedFuelPlan?.let { plan ->
                val requested = requireNotNull(reserveFuel) { "unrequested mixed-fuel plan" }
                require(plan.reserveFuelType == requested.fuelType.apiValue) {
                    "mixed-fuel plan uses another reserve fuel"
                }
                val primaryFuel = routingFuel()
                plan.toMixedFuelPlan(requested, primaryFuel, intermediateStops::legIndexBeforeCollapse)
            },
            gasolineFallback = response.gasolineFallback?.let { fallback ->
                GasolineFallback(
                    estimatedRemainingGasolineRangeKm = (
                        fallback.estimatedRemainingGasolineRangeKm
                    ),
                    reserveGasolineRangeKm = fallback.reserveGasolineRangeKm,
                    usableGasolineRangeKm = fallback.usableGasolineRangeKm,
                    cngRangeUsedBeforeSwitchKm = fallback.cngRangeUsedBeforeSwitchKm,
                    requiredGasolineRangeKm = fallback.requiredGasolineRangeKm,
                    gasolineMarginAtDestinationKm = (
                        fallback.gasolineMarginAtDestinationKm
                    ),
                    strategy = fallback.strategy,
                )
            },
        )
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
    ): PredictiveCngSuggestion = predictiveCngStationsAlongItinerary(
        origin, destination, intermediateStops, effectiveCngRangeKm,
        estimatedRemainingCngRangeKm, reserveCngRangeKm, maximumDetourMinutes,
        departureAt, excludedMimitStationIds, estimatedRemainingGasolineRangeKm,
        reserveGasolineRangeKm, originDirection, allowHighways = true,
    )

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
        allowHighways: Boolean,
    ): PredictiveCngSuggestion {
        return predictiveCngStationsInternal(
            origin = origin,
            destination = destination,
            intermediateStops = intermediateStops,
            effectiveCngRangeKm = effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = estimatedRemainingCngRangeKm,
            reserveCngRangeKm = reserveCngRangeKm,
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = departureAt,
            excludedMimitStationIds = excludedMimitStationIds,
            estimatedRemainingGasolineRangeKm = estimatedRemainingGasolineRangeKm,
            reserveGasolineRangeKm = reserveGasolineRangeKm,
            originDirection = originDirection,
            allowHighways = allowHighways,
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
    ): RouteWithCngItinerary = routeWithCngItinerary(
        origin, destination, mimitStationIds, effectiveCngRangeKm,
        estimatedRemainingCngRangeKm, reserveCngRangeKm, originDirection,
        allowHighways = true,
    )

    override suspend fun routeWithCngItinerary(
        origin: Coordinate,
        destination: Coordinate,
        mimitStationIds: List<String>,
        effectiveCngRangeKm: Double,
        estimatedRemainingCngRangeKm: Double,
        reserveCngRangeKm: Double,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
    ): RouteWithCngItinerary = mapFailures {
        require(mimitStationIds.isNotEmpty() && mimitStationIds.size <= 32) {
            "CNG itinerary must contain between 1 and 32 stops"
        }
        require(mimitStationIds.distinct().size == mimitStationIds.size) {
            "CNG itinerary must not repeat a station"
        }
        require(mimitStationIds.all { it.matches(Regex("^[0-9]{1,32}$")) }) {
            "invalid MIMIT station ID"
        }
        require(effectiveCngRangeKm > 0 && estimatedRemainingCngRangeKm > 0) {
            "CNG ranges must be positive"
        }
        require(estimatedRemainingCngRangeKm <= effectiveCngRangeKm) {
            "remaining range must not exceed effective range"
        }
        require(reserveCngRangeKm >= 0 && reserveCngRangeKm < estimatedRemainingCngRangeKm) {
            "reserve must be lower than remaining range"
        }
        val response = apiClient.getRouteWithCngItinerary(
            origin = origin,
            destination = destination,
            mimitStationIds = mimitStationIds,
            effectiveCngRangeKm = effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = estimatedRemainingCngRangeKm,
            reserveCngRangeKm = reserveCngRangeKm,
            originDirection = originDirection,
            allowHighways = allowHighways,
        )
        val selectedStops = response.selectedStops.map { stop ->
            SelectedCngStop(
                mimitStationId = stop.mimitStationId,
                name = stop.name,
                municipality = stop.municipality,
                province = stop.province,
                location = Coordinate(stop.latitude, stop.longitude),
                expectedArrivalAt = stop.expectedArrivalAt?.let(OffsetDateTime::parse),
                dwellTimeSeconds = stop.dwellTimeSeconds,
            )
        }
        require(selectedStops.map(SelectedCngStop::mimitStationId) == mimitStationIds) {
            "routed CNG stops do not match the requested itinerary"
        }
        RouteWithCngItinerary(
            selectedStops = selectedStops,
            distanceMeters = response.distanceMeters,
            durationSeconds = response.durationSeconds,
            legs = response.legs.map { leg ->
                CngItineraryRouteLeg(
                    sequence = leg.sequence,
                    kind = when (leg.kind) {
                        "origin_to_cng_station" -> CngRouteLegKind.ORIGIN_TO_CNG_STATION
                        "cng_station_to_cng_station" -> {
                            CngRouteLegKind.CNG_STATION_TO_CNG_STATION
                        }
                        "cng_station_to_destination" -> {
                            CngRouteLegKind.CNG_STATION_TO_DESTINATION
                        }
                        else -> error("unsupported CNG itinerary leg kind")
                    },
                    route = RoutePreview(
                        origin = Coordinate(leg.originLatitude, leg.originLongitude),
                        destination = Coordinate(
                            leg.destinationLatitude,
                            leg.destinationLongitude,
                        ),
                        distanceMeters = leg.distanceMeters,
                        durationSeconds = leg.durationSeconds,
                        geometry = Polyline6Decoder.decode(leg.encodedPolyline),
                        maneuvers = leg.maneuvers.map(ApiManeuver::toManeuver),
                        provider = response.provider,
                        navigation = response.navigation.toLegNavigationTiming(
                            sequence = leg.sequence,
                            durationSeconds = leg.durationSeconds,
                        ),
                        speedLimits = leg.speedLimits.map(ApiRouteSpeedLimit::toRouteSpeedLimit),
                        speedLimitSource = leg.speedLimitSource,
                        usesHighways = leg.usesHighways,
                        allowsHighways = allowHighways,
                        objective = routingObjective(),
                    ),
                    availableRangeAtDepartureKm = leg.availableRangeAtDepartureKm,
                    estimatedRemainingRangeAtArrivalKm = (
                        leg.estimatedRemainingRangeAtArrivalKm
                    ),
                    reserveMarginAtArrivalKm = leg.reserveMarginAtArrivalKm,
                )
            },
            provider = response.provider,
            rangeValidation = response.rangeValidation,
            navigation = response.navigation.toNavigationTiming(),
        )
    }

    override suspend fun routeWithCngStop(
        origin: Coordinate,
        destination: Coordinate,
        mimitStationId: String,
        originDirection: RouteOriginDirection?,
    ): RouteWithCngStop = routeWithCngStop(
        origin, destination, mimitStationId, originDirection, allowHighways = true,
    )

    override suspend fun routeWithCngStop(
        origin: Coordinate,
        destination: Coordinate,
        mimitStationId: String,
        originDirection: RouteOriginDirection?,
        allowHighways: Boolean,
    ): RouteWithCngStop = mapFailures {
        require(mimitStationId.matches(Regex("^[0-9]{1,32}$"))) { "invalid MIMIT station ID" }
        val response = apiClient.getRouteWithCngStop(
            origin,
            destination,
            mimitStationId,
            originDirection,
            allowHighways,
        )
        val legs = response.legs.map { leg ->
            CngRouteLeg(
                kind = when (leg.kind) {
                    "origin_to_cng_station" -> CngRouteLegKind.ORIGIN_TO_CNG_STATION
                    "cng_station_to_destination" -> CngRouteLegKind.CNG_STATION_TO_DESTINATION
                    else -> error("unsupported selected-stop leg kind")
                },
                route = RoutePreview(
                    origin = Coordinate(leg.originLatitude, leg.originLongitude),
                    destination = Coordinate(leg.destinationLatitude, leg.destinationLongitude),
                    distanceMeters = leg.distanceMeters,
                    durationSeconds = leg.durationSeconds,
                    geometry = Polyline6Decoder.decode(leg.encodedPolyline),
                    maneuvers = leg.maneuvers.map(ApiManeuver::toManeuver),
                    provider = response.provider,
                    navigation = response.navigation.toLegNavigationTiming(
                        sequence = response.legs.indexOf(leg) + 1,
                        durationSeconds = leg.durationSeconds,
                    ),
                    speedLimits = leg.speedLimits.map(ApiRouteSpeedLimit::toRouteSpeedLimit),
                    speedLimitSource = leg.speedLimitSource,
                    usesHighways = leg.usesHighways,
                    allowsHighways = allowHighways,
                    objective = routingObjective(),
                ),
            )
        }
        RouteWithCngStop(
            selectedStop = SelectedCngStop(
                mimitStationId = response.selectedStop.mimitStationId,
                name = response.selectedStop.name,
                municipality = response.selectedStop.municipality,
                province = response.selectedStop.province,
                location = Coordinate(
                    response.selectedStop.latitude,
                    response.selectedStop.longitude,
                ),
                expectedArrivalAt = response.selectedStop.expectedArrivalAt?.let(
                    OffsetDateTime::parse,
                ),
                dwellTimeSeconds = response.selectedStop.dwellTimeSeconds,
            ),
            distanceMeters = response.distanceMeters,
            durationSeconds = response.durationSeconds,
            legs = legs,
            provider = response.provider,
            navigation = response.navigation.toNavigationTiming(),
        )
    }

    private suspend fun <Result> mapFailures(block: suspend () -> Result): Result {
        try {
            return block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: ApiClientException.Http) {
            // Backends before 0.16.0 refuse an objective. The returned route states that it uses time.
            if (error.code == "invalid_request" && routingObjective() != RouteObjective.TIME) {
                return withContext(RoutingObjective(RouteObjective.TIME)) { mapFailures(block) }
            }
            val failure = when (error.code) {
                "invalid_credentials" -> RoutePreviewFailure.AUTHENTICATION
                "route_not_found" -> RoutePreviewFailure.NO_ROUTE
                "station_not_found" -> RoutePreviewFailure.STATION_NOT_FOUND
                "station_inactive", "station_location_unavailable" -> {
                    RoutePreviewFailure.STATION_UNAVAILABLE
                }
                "cng_itinerary_out_of_range" -> {
                    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE
                }
                "route_required" -> RoutePreviewFailure.ROUTE_REQUIRED
                "route_context_stale" -> RoutePreviewFailure.STALE_SEARCH_CONTEXT
                "rate_limited" -> RoutePreviewFailure.RATE_LIMITED
                else -> when (error.statusCode) {
                    401 -> RoutePreviewFailure.AUTHENTICATION
                    403 -> RoutePreviewFailure.FORBIDDEN
                    429 -> RoutePreviewFailure.RATE_LIMITED
                    else -> RoutePreviewFailure.SERVER
                }
            }
            throw RoutePreviewException(failure, error)
        } catch (error: ApiClientException.Network) {
            throw RoutePreviewException(RoutePreviewFailure.NETWORK, error)
        } catch (error: ApiClientException.InvalidResponse) {
            throw RoutePreviewException(RoutePreviewFailure.INVALID_RESPONSE, error)
        } catch (error: IllegalArgumentException) {
            throw RoutePreviewException(RoutePreviewFailure.INVALID_RESPONSE, error)
        } catch (error: IllegalStateException) {
            throw RoutePreviewException(RoutePreviewFailure.INVALID_RESPONSE, error)
        } catch (error: DateTimeException) {
            throw RoutePreviewException(RoutePreviewFailure.INVALID_RESPONSE, error)
        }
    }
}

private fun AlongRouteSearchResults.toApi() =
    org.compass.cng.data.api.ApiAlongRouteSearchResults(
        sessionId = sessionId,
        revision = revision,
        routeId = routeId,
        routeRevision = routeRevision,
        routeFingerprint = routeFingerprint,
        mode = mode,
        limitation = limitation,
        nextPageCursor = nextPageCursor,
        results = emptyList(),
    )

private fun org.compass.cng.data.api.ApiResolvedDestination.toDomain() = ResolvedDestination(
    sessionId = sessionId,
    revision = revision,
    selection = ResolvedDestinationSelection(
        provider = provider,
        providerRef = providerRef,
        formattedAddress = formattedAddress,
        addressComponents = addressComponents.map {
            AddressComponent(it.longText, it.shortText, it.types)
        },
        normalizedAddress = NormalizedAddress(
            street = normalizedAddress.street,
            streetNumber = normalizedAddress.streetNumber,
            locality = normalizedAddress.locality,
            province = normalizedAddress.province,
            region = normalizedAddress.region,
            postalCode = normalizedAddress.postalCode,
            country = normalizedAddress.country,
        ),
        location = coordinate,
        kind = kind.toDestinationKind(),
        attribution = attribution,
        fieldSources = fieldSources,
    ),
    navigationTarget = NavigationTarget(
        location = navigationCoordinate,
        providerRef = navigationProviderRef,
        mapLabel = mapLabel,
    ),
)

private fun String.toDestinationKind(): DestinationKind = when (this) {
    "business" -> DestinationKind.BUSINESS
    "address" -> DestinationKind.ADDRESS
    "locality" -> DestinationKind.LOCALITY
    else -> DestinationKind.UNKNOWN
}

private fun ApiRoute.toRoutePreview(
    origin: Coordinate,
    destination: Coordinate,
    allowHighways: Boolean = true,
    travelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    objective: RouteObjective = RouteObjective.TIME,
): RoutePreview = RoutePreview(
    origin = origin,
    destination = destination,
    distanceMeters = distanceMeters,
    durationSeconds = durationSeconds,
    geometry = Polyline6Decoder.decode(encodedPolyline),
    maneuvers = maneuvers.map(ApiManeuver::toManeuver),
    provider = provider,
    navigation = navigation.toNavigationTiming(),
    speedLimits = speedLimits.map(ApiRouteSpeedLimit::toRouteSpeedLimit),
    speedLimitSource = speedLimitSource,
    usesHighways = usesHighways,
    allowsHighways = allowHighways,
    travelMode = travelMode,
    objective = objective,
)

private fun ApiRouteLeg.toRoutePreview(
    provider: String,
    navigation: NavigationTiming,
    allowHighways: Boolean = true,
    travelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    objective: RouteObjective = RouteObjective.TIME,
): RoutePreview = RoutePreview(
    origin = Coordinate(originLatitude, originLongitude),
    destination = Coordinate(destinationLatitude, destinationLongitude),
    distanceMeters = distanceMeters,
    durationSeconds = durationSeconds,
    geometry = Polyline6Decoder.decode(encodedPolyline),
    maneuvers = maneuvers.map(ApiManeuver::toManeuver),
    provider = provider,
    navigation = navigation,
    speedLimits = speedLimits.map(ApiRouteSpeedLimit::toRouteSpeedLimit),
    speedLimitSource = speedLimitSource,
    usesHighways = usesHighways,
    allowsHighways = allowHighways,
    travelMode = travelMode,
    objective = objective,
)

private fun ApiRouteSpeedLimit.toRouteSpeedLimit(): RouteSpeedLimit = RouteSpeedLimit(
    beginShapeIndex = beginShapeIndex,
    endShapeIndex = endShapeIndex,
    speedLimitKph = speedLimitKph,
)

private fun ApiManeuver.toManeuver(): Maneuver = Maneuver(
    type = type,
    instruction = instruction,
    distanceMeters = distanceMeters,
    durationSeconds = durationSeconds,
    beginShapeIndex = beginShapeIndex,
    endShapeIndex = endShapeIndex,
    streetNames = streetNames,
    verbalTransitionAlertInstruction = verbalTransitionAlertInstruction,
    verbalPreTransitionInstruction = verbalPreTransitionInstruction,
    verbalPostTransitionInstruction = verbalPostTransitionInstruction,
    bearingBefore = bearingBefore,
    bearingAfter = bearingAfter,
    travelMode = travelMode,
    travelType = travelType,
    sign = sign?.let { value ->
        ManeuverSign(
            exitNumberElements = value.exitNumberElements.map {
                ManeuverSignElement(it.text, it.consecutiveCount)
            },
            exitBranchElements = value.exitBranchElements.map {
                ManeuverSignElement(it.text, it.consecutiveCount)
            },
            exitTowardElements = value.exitTowardElements.map {
                ManeuverSignElement(it.text, it.consecutiveCount)
            },
            exitNameElements = value.exitNameElements.map {
                ManeuverSignElement(it.text, it.consecutiveCount)
            },
        )
    },
    roundaboutExitCount = roundaboutExitCount,
)

private fun ApiNavigationTiming.toNavigationTiming(): NavigationTiming = NavigationTiming(
    routeId = routeId,
    drivingDurationSeconds = drivingDurationSeconds,
    remainingDrivingDurationSeconds = remainingDrivingDurationSeconds,
    refuelingStopCount = refuelingStopCount,
    dwellSecondsPerRefuelingStop = dwellSecondsPerRefuelingStop,
    totalRefuelingDwellSeconds = totalRefuelingDwellSeconds,
    totalTripDurationSeconds = totalTripDurationSeconds,
    departureAt = departureAt?.let(OffsetDateTime::parse),
    drivingArrivalAt = drivingArrivalAt?.let(OffsetDateTime::parse),
    tripArrivalAt = tripArrivalAt?.let(OffsetDateTime::parse),
)

private fun ApiNavigationTiming.toLegNavigationTiming(
    sequence: Int,
    durationSeconds: Double,
): NavigationTiming = NavigationTiming(
    routeId = "${routeId}_leg_$sequence",
    drivingDurationSeconds = durationSeconds,
    remainingDrivingDurationSeconds = durationSeconds,
    refuelingStopCount = 0,
    dwellSecondsPerRefuelingStop = dwellSecondsPerRefuelingStop,
    totalRefuelingDwellSeconds = 0.0,
    totalTripDurationSeconds = durationSeconds,
    departureAt = null,
    drivingArrivalAt = null,
    tripArrivalAt = null,
)

private fun ApiRankedCandidate.toRankedCngStation(): RankedCngStation = RankedCngStation(
    stationId = stationId,
    mimitStationId = mimitStationId,
    name = name,
    municipality = municipality,
    province = province,
    location = Coordinate(latitude, longitude),
    distanceFromPreviousWaypointMeters = distanceFromPreviousWaypointMeters,
    detourMinutes = detourMinutes,
    stationEta = OffsetDateTime.parse(stationEta),
    destinationEta = OffsetDateTime.parse(destinationEta),
    opening = opening.toOpeningAtEta(),
    phone = phone,
    brand = brand,
    operator = operator,
    osmMatchConfidence = osmMatchConfidence,
    price = price?.toCngPrice(),
    ranking = RankingBreakdown(
        rank = ranking.rank,
        totalScore = ranking.totalScore,
        detourScore = ranking.detourScore,
        openingScore = ranking.openingScore,
        priceScore = ranking.priceScore,
        priceFreshnessScore = ranking.priceFreshnessScore,
    ),
)

private fun ApiOpeningEvaluation.toOpeningAtEta(): OpeningAtEta = OpeningAtEta(
    state = state.toOpeningState(),
    validation = validation.toOpeningValidation(),
    openingHours = openingHours,
    source = source,
    sourceConfidence = sourceConfidence,
    evaluatedAt = OffsetDateTime.parse(evaluatedAt),
    timezone = timezone,
    nextChangeAt = nextChangeAt?.let(OffsetDateTime::parse),
    warnings = warnings,
)

private fun ApiCngPrice.toCngPrice(): CngPrice = CngPrice(
    unitPrice = unitPrice,
    currency = currency,
    unit = unit,
    serviceMode = serviceMode,
    observedAt = OffsetDateTime.parse(observedAt),
    ingestedAt = OffsetDateTime.parse(ingestedAt),
    sourceName = sourceName,
    ageSeconds = ageSeconds,
    freshness = freshnessState.toPriceFreshness(),
)

private fun String.toPredictiveSuggestionState(): PredictiveSuggestionState = when (this) {
    "not_needed" -> PredictiveSuggestionState.NOT_NEEDED
    "suggested" -> PredictiveSuggestionState.SUGGESTED
    "gasoline_fallback" -> PredictiveSuggestionState.GASOLINE_FALLBACK
    "mixed_fuel" -> PredictiveSuggestionState.MIXED_FUEL
    "no_reachable_station" -> PredictiveSuggestionState.NO_REACHABLE_STATION
    "no_eligible_station" -> PredictiveSuggestionState.NO_ELIGIBLE_STATION
    "no_complete_itinerary" -> PredictiveSuggestionState.NO_COMPLETE_ITINERARY
    "search_incomplete" -> PredictiveSuggestionState.SEARCH_INCOMPLETE
    else -> error("unsupported predictive suggestion state")
}

private fun String.toOpeningState(): OpeningState = when (this) {
    "open" -> OpeningState.OPEN
    "closed" -> OpeningState.CLOSED
    "unknown" -> OpeningState.UNKNOWN
    else -> error("unsupported opening state")
}

private fun String.toOpeningValidation(): OpeningValidation = when (this) {
    "valid" -> OpeningValidation.VALID
    "missing" -> OpeningValidation.MISSING
    "invalid" -> OpeningValidation.INVALID
    else -> error("unsupported opening validation")
}

private fun String.toPriceFreshness(): PriceFreshness = when (this) {
    "fresh" -> PriceFreshness.FRESH
    "stale" -> PriceFreshness.STALE
    "future_observation" -> PriceFreshness.FUTURE_OBSERVATION
    "unknown" -> PriceFreshness.UNKNOWN
    else -> error("unsupported price freshness state")
}

private fun ApiMixedFuelPlan.toMixedFuelPlan(
    reserveFuel: ReserveFuelRequest,
    primaryFuel: FuelType,
    insertionLeg: (Int) -> Int,
) = MixedFuelPlan(
    reserveFuel = reserveFuel,
    stops = stops.map { stop ->
        val fuel = requireNotNull(FuelType.fromApiValue(stop.fuelType)) { "unsupported stop fuel" }
        require(fuel == primaryFuel || fuel == reserveFuel.fuelType) { "stop for a fuel not used here" }
        MixedFuelStop(
            sequence = stop.sequence,
            station = SelectedCngStop(
                mimitStationId = stop.mimitStationId,
                name = stop.name,
                municipality = stop.municipality,
                province = stop.province,
                location = Coordinate(stop.latitude, stop.longitude),
                expectedArrivalAt = OffsetDateTime.parse(stop.arrivalAt),
                dwellTimeSeconds = stop.dwellTimeSeconds,
                opening = stop.opening.toOpeningAtEta(),
                phone = stop.phone,
                brand = stop.brand,
                operator = stop.operator,
                price = stop.price?.toCngPrice(),
                fuelType = fuel,
            ),
            leg = stop.leg.toMixedFuelLeg(),
            insertionLegIndex = insertionLeg(stop.insertionLegIndex),
        )
    },
    destinationLeg = destinationLeg.toMixedFuelLeg(),
    destinationEta = OffsetDateTime.parse(destinationEta),
    reserveFuelDistanceMeters = reserveFuelDistanceMeters,
    totalDistanceMeters = totalDistanceMeters,
    totalDurationSeconds = totalDurationSeconds,
    totalTripDurationSeconds = totalTripDurationSeconds,
)

private fun ApiMixedFuelLeg.toMixedFuelLeg() = MixedFuelLeg(
    distanceMeters, durationSeconds, reserveFuelDistanceMeters, primaryRangeAtDepartureKm,
    primaryRangeAtArrivalKm, reserveFuelRangeAtDepartureKm, reserveFuelRangeAtArrivalKm,
)

/** Position of a stop once repeated consecutive points count as one. */
internal fun List<Coordinate>.stopIndexAfterCollapse(stopIndex: Int): Int =
    (1..stopIndex).count { this[it] != this[it - 1] }

/** Maps a leg of the trip without repeated points back to the leg of the original stop list. */
internal fun List<Coordinate>.legIndexBeforeCollapse(legIndex: Int): Int {
    val firstOccurrences = indices.filter { it == 0 || this[it] != this[it - 1] }
    return firstOccurrences.getOrElse(legIndex) { size + legIndex - firstOccurrences.size }
}
