package org.compass.cng.data.api

import java.io.IOException
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.compass.cng.auth.SessionExpired
import org.compass.cng.auth.RequestAccount
import org.compass.cng.domain.fuel.routingFuel
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.ReserveFuelRequest
import org.compass.cng.domain.model.DEFAULT_CNG_REFUEL_DWELL_SECONDS
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.routingObjective
import org.compass.cng.domain.server.ServerConnection

/** Cancellation closes the socket even while waiting for headers or reading a response body. */
internal suspend fun <T> okhttp3.Call.decodeCancellable(decode: (okhttp3.Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, error: IOException) {
                continuation.resumeWithException(error)
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                try {
                    val value = response.use { decode(it) }
                    continuation.resume(value)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            }
        })
    }

private const val MAX_API_RESPONSE_BYTES = 16L * 1024 * 1024

private fun okhttp3.Response.readApiBody(limit: Long): String {
    val source = body.source()
    if (source.request(limit + 1)) {
        throw ApiClientException.InvalidResponse(IllegalArgumentException("Response too large"))
    }
    return source.readUtf8()
}

internal fun ServerConnection.authenticatedRequest(): Request.Builder = Request.Builder().apply {
    if (oidcSubject != null) tag(RequestAccount::class.java, RequestAccount(oidcSubject))
    else if (hasCredentials) header("Authorization", Credentials.basic(username, password, Charsets.UTF_8))
}

class CompassApiClient(
    private val connectionProvider: () -> ServerConnection,
    private val httpClient: OkHttpClient,
    private val json: Json,
    private val eventLogger: (String) -> Unit = {},
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val routingAvailability: (Boolean) -> Unit = {},
) {
    constructor(
        baseUrl: String,
        httpClient: OkHttpClient,
        json: Json,
        eventLogger: (String) -> Unit = {},
        monotonicNanos: () -> Long = System::nanoTime,
    ) : this(
        connectionProvider = {
            ServerConnection.create(
                baseUrl = baseUrl,
                allowInsecureHttp = baseUrl.trim().startsWith("http://", ignoreCase = true),
            )
        },
        httpClient = httpClient,
        json = json,
        eventLogger = eventLogger,
        monotonicNanos = monotonicNanos,
    )

    private val apiBaseUrl: HttpUrl get() = connectionProvider().baseUrl.toHttpUrl()
    private val routeUrl: HttpUrl get() = resolve("api/v1/routes")
    private val routeWithIntermediateStopUrl: HttpUrl
        get() = resolve("api/v1/routes/with-intermediate-stop")
    private val routeWithIntermediateStopsUrl: HttpUrl
        get() = resolve("api/v1/routes/with-intermediate-stops")
    private val placeSearchUrl: HttpUrl get() = resolve("api/v1/places/search")
    private val destinationSuggestUrl: HttpUrl get() = resolve("api/v1/destinations/suggest")
    private val destinationResolveUrl: HttpUrl get() = resolve("api/v1/destinations/resolve")
    private val destinationLocateUrl: HttpUrl get() = resolve("api/v1/destinations/locate")
    private val alongRouteSearchUrl: HttpUrl
        get() = resolve("api/v1/places/search-along-route")
    private val alongRouteResolveUrl: HttpUrl
        get() = resolve("api/v1/places/search-along-route/resolve")
    private val rankedCandidatesUrl: HttpUrl get() = resolve("api/v1/cng/ranked-candidates")
    private val predictiveCandidatesUrl: HttpUrl
        get() = resolve("api/v1/cng/predictive-candidates")
    private val routeWithCngStopUrl: HttpUrl get() = resolve("api/v1/routes/with-cng-stop")
    private val routeWithCngItineraryUrl: HttpUrl
        get() = resolve("api/v1/routes/with-cng-itinerary")
    private val predictiveHttpClient = httpClient.newBuilder()
        .readTimeout(PREDICTIVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(PREDICTIVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val enforcementHttpClient = httpClient.newBuilder()
        .callTimeout(12, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    suspend fun getEnforcementPackage(position: Coordinate): org.compass.cng.enforcement.EnforcementPackage =
        withContext(Dispatchers.IO) {
            val url = resolve("api/v1/enforcement/map-package").newBuilder()
                .addQueryParameter("latitude", position.latitude.toString())
                .addQueryParameter("longitude", position.longitude.toString())
                .addQueryParameter("radius_meters", "3000").build()
            get<org.compass.cng.enforcement.EnforcementPackage>(
                url, maxBytes = 2_000_000L, client = enforcementHttpClient,
            ).validated()
        }

    suspend fun checkEnforcementApproach(trace: org.compass.cng.enforcement.ApproachTrace):
        org.compass.cng.enforcement.ApproachResult = post(
            resolve("api/v1/enforcement/approach"), json.encodeToString(trace),
            client = enforcementHttpClient, maxBytes = 64_000L,
        )

    suspend fun isBackendReady(oidc: Boolean = connectionProvider().oidcSubject != null): Boolean = if (oidc) {
        get<HealthResponseDto>(resolve("health/live"), maxBytes = 4096).status == "ok"
    } else {
        get<HealthResponseDto>(resolve("health/ready"), maxBytes = 16_384).status == "ok"
    }

    suspend fun getBackendSystemInfo(): ApiBackendSystemInfo {
        val health = get<HealthResponseDto>(resolve("health/live"))
        return ApiBackendSystemInfo(
            service = health.service,
            version = health.version,
            status = health.status,
        )
    }

    internal suspend fun nearbyFuelStations(
        position: Coordinate,
        query: String,
        radiusMeters: Int? = null,
        limit: Int? = null,
    ): List<NearbyFuelStationDto> {
        val product = routingFuel()
        val url = resolve("api/v1/fuel/stations").newBuilder()
            .addQueryParameter("latitude", position.latitude.toString())
            .addQueryParameter("longitude", position.longitude.toString())
            .addQueryParameter("fuel_type", product.apiValue)
            .addQueryParameter("query", query)
            .apply {
                radiusMeters?.let { addQueryParameter("radius_meters", it.toString()) }
                limit?.let { addQueryParameter("limit", it.toString()) }
            }
            .build()
        return get<List<NearbyFuelStationDto>>(url).also { stations ->
            if (stations.any { it.fuel != product.apiValue || (it.price != null && it.price.unit != product.priceUnit) }) {
                throw ApiClientException.InvalidResponse(IllegalArgumentException("Unexpected fuel product"))
            }
        }
    }

    /** Nearest stations by driving distance; backends before /nearest answer 404. */
    internal suspend fun nearestFuelStations(
        position: Coordinate,
        limit: Int,
        radiusMeters: Int,
        allowHighways: Boolean,
    ): NearestFuelStationsDto {
        val product = routingFuel()
        val url = resolve("api/v1/fuel/stations/nearest").newBuilder()
            .addQueryParameter("latitude", position.latitude.toString())
            .addQueryParameter("longitude", position.longitude.toString())
            .addQueryParameter("fuel_type", product.apiValue)
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("radius_meters", radiusMeters.toString())
            .addQueryParameter("allow_highways", allowHighways.toString())
            .apply {
                routingObjective().takeIf { it != RouteObjective.TIME }
                    ?.let { addQueryParameter("optimize_for", it.apiValue) }
            }
            .build()
        return get<NearestFuelStationsDto>(url).also { response ->
            val invalid = response.roadCosts !in setOf("available", "unavailable") ||
                response.stations.size > limit ||
                response.stations.any { station ->
                    station.fuel != product.apiValue ||
                        (station.price != null && station.price.unit != product.priceUnit) ||
                        station.price?.fuelType?.let { it != product.apiValue } == true ||
                        station.roadDistanceMeters?.let { it < 0 || !it.isFinite() } == true ||
                        station.roadDurationSeconds?.let { it < 0 || !it.isFinite() } == true
                }
            if (invalid) {
                throw ApiClientException.InvalidResponse(IllegalArgumentException("Unexpected nearest stations"))
            }
        }
    }

    suspend fun searchPlaces(query: String, limit: Int = 8): ApiPlaceSearchResults {
        require(query.isNotBlank()) { "search query must not be blank" }
        require(limit in 1..20) { "search limit must be between 1 and 20" }
        val url = placeSearchUrl.newBuilder()
            .addQueryParameter("q", query.trim())
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("language", "it")
            .build()
        return get<PlaceSearchResponseDto>(url).toApiPlaceSearchResults()
    }

    suspend fun suggestDestinations(
        request: ApiDestinationSuggestRequest,
    ): ApiDestinationSuggestions = try {
        post<DestinationSuggestResponseDto>(
            destinationSuggestUrl,
            json.encodeToString(DestinationSuggestRequestDto.fromApi(request)),
        ).toApi()
    } catch (error: IllegalArgumentException) {
        throw ApiClientException.InvalidResponse(error)
    }

    suspend fun resolveDestination(
        sessionId: String,
        revision: Int,
        provider: String,
        providerRef: String,
    ): ApiResolvedDestination = try {
        post<DestinationResolveResponseDto>(
            destinationResolveUrl,
            json.encodeToString(
                DestinationResolveRequestDto(sessionId, revision, provider, providerRef),
            ),
        ).toApi()
    } catch (error: IllegalArgumentException) {
        throw ApiClientException.InvalidResponse(error)
    }

    suspend fun locatePlace(placeId: String): Pair<String, Coordinate> = try {
        post<DestinationLocateResponseDto>(
            destinationLocateUrl,
            json.encodeToString(DestinationLocateRequestDto("google_places_new", placeId)),
        ).let {
            require(it.provider == "google_places_new" && it.providerRef.isNotBlank())
            it.providerRef to Coordinate(it.location.latitude, it.location.longitude)
        }
    } catch (error: IllegalArgumentException) {
        throw ApiClientException.InvalidResponse(error)
    }

    suspend fun searchAlongRoute(
        request: ApiAlongRouteSearchRequest,
    ): ApiAlongRouteSearchResults {
        val route = request.route
        eventLogger(
            "along_route prepared: revision=${request.revision} " +
                "route_revision=${route?.routeRevision ?: -1} " +
                "legs=${route?.legs?.size ?: 0} " +
                "waypoints=${route?.remainingWaypoints?.size ?: 0} " +
                "time_policy=${route?.hasCompleteTimePolicy() == true} " +
                "pagination=${request.pageCursor != null} full_search=${request.fullSearch}",
        )
        return try {
            post<AlongRouteSearchResponseDto>(
            alongRouteSearchUrl,
            json.encodeToString(AlongRouteSearchRequestDto.fromApi(request)),
            ).toApi().also { response ->
                eventLogger(
                    "along_route accepted: revision=${response.revision} " +
                        "route_revision=${response.routeRevision} mode=${response.mode} " +
                        "results=${response.results.size}",
                )
            }
        } catch (error: ApiClientException.Http) {
            eventLogger(
                "along_route rejected: revision=${request.revision} " +
                    "route_revision=${route?.routeRevision ?: -1} " +
                    "status=${error.statusCode} code=${error.code}",
            )
            throw error
        } catch (error: IllegalArgumentException) {
            throw ApiClientException.InvalidResponse(error)
        }
    }

    suspend fun resolveAlongRoute(
        search: ApiAlongRouteSearchResults,
        providerRef: String,
        currentRoute: org.compass.cng.domain.model.AlongRouteContext,
    ): ApiResolvedDestination = try {
        post<AlongRouteResolveResponseDto>(
            alongRouteResolveUrl,
            json.encodeToString(
                AlongRouteResolveRequestDto(
                    intent = "ADD_STOP_ALONG_ROUTE",
                    sessionId = search.sessionId,
                    revision = search.revision,
                    routeId = search.routeId,
                    routeRevision = search.routeRevision,
                    routeFingerprint = search.routeFingerprint,
                    providerRef = providerRef,
                    route = currentRoute.toDto(),
                ),
            ),
        ).toApi()
    } catch (error: IllegalArgumentException) {
        throw ApiClientException.InvalidResponse(error)
    }

    suspend fun getRoute(
        origin: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection? = null,
        allowHighways: Boolean = true,
        travelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    ): ApiRoute {
        val payload = RouteRequestDto(
            origin = origin.toDto(),
            destination = destination.toDto(),
            costing = travelMode.costing,
            language = "it-IT",
            departureAt = OffsetDateTime.now().toString(),
            originHeadingDegrees = originDirection?.headingDegrees,
            originHeadingToleranceDegrees = originDirection?.headingToleranceDegrees,
            allowHighways = allowHighways,
            optimizeFor = routingObjective(travelMode).apiValue,
        )
        val response = post<RouteResponseDto>(routeUrl, json.encodeToString(payload))
        return try {
            response.toApiRoute().also { route ->
                eventLogger(
                    "route decoded: distance_meters=${route.distanceMeters.toLong()} " +
                        "duration_seconds=${route.durationSeconds.toLong()} " +
                        "maneuvers=${route.maneuvers.size}",
                )
            }
        } catch (error: IllegalArgumentException) {
            eventLogger("route rejected: kind=invalid_response cause=${error.causesForLog()}")
            throw ApiClientException.InvalidResponse(error)
        }
    }

    suspend fun getRouteWithIntermediateStop(
        origin: Coordinate,
        intermediateStop: Coordinate,
        destination: Coordinate,
        originDirection: RouteOriginDirection? = null,
        allowHighways: Boolean = true,
        travelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    ): ApiRouteWithIntermediateStop {
        val payload = RouteWithIntermediateStopRequestDto(
            origin = origin.toDto(),
            intermediateStop = intermediateStop.toDto(),
            destination = destination.toDto(),
            costing = travelMode.costing,
            language = "it-IT",
            departureAt = OffsetDateTime.now().toString(),
            originHeadingDegrees = originDirection?.headingDegrees,
            originHeadingToleranceDegrees = originDirection?.headingToleranceDegrees,
            allowHighways = allowHighways,
            optimizeFor = routingObjective(travelMode).apiValue,
        )
        val response = post<RouteWithIntermediateStopResponseDto>(
            routeWithIntermediateStopUrl,
            json.encodeToString(payload),
        )
        return try {
            response.toApiRouteWithIntermediateStop()
        } catch (error: IllegalArgumentException) {
            throw ApiClientException.InvalidResponse(error)
        }
    }

    suspend fun getRouteWithIntermediateStops(
        origin: Coordinate,
        intermediateStops: List<Coordinate>,
        destination: Coordinate,
        originDirection: RouteOriginDirection? = null,
        allowHighways: Boolean = true,
        travelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    ): ApiRouteWithIntermediateStops {
        require(intermediateStops.size in 1..8) { "between one and eight stops are required" }
        val payload = RouteWithIntermediateStopsRequestDto(
            origin = origin.toDto(),
            intermediateStops = intermediateStops.map(Coordinate::toDto),
            destination = destination.toDto(),
            costing = travelMode.costing,
            language = "it-IT",
            departureAt = OffsetDateTime.now().toString(),
            originHeadingDegrees = originDirection?.headingDegrees,
            originHeadingToleranceDegrees = originDirection?.headingToleranceDegrees,
            allowHighways = allowHighways,
            optimizeFor = routingObjective(travelMode).apiValue,
        )
        val response = post<RouteWithIntermediateStopsResponseDto>(
            routeWithIntermediateStopsUrl,
            json.encodeToString(payload),
        )
        return try {
            response.toApiRouteWithIntermediateStops()
        } catch (error: IllegalArgumentException) {
            throw ApiClientException.InvalidResponse(error)
        }
    }

    suspend fun getRankedCngCandidates(
        origin: Coordinate,
        destination: Coordinate,
        effectiveCngRangeKm: Double?,
        maximumDetourMinutes: Double,
        departureAt: String,
        intermediateStops: List<Coordinate> = emptyList(),
        allowHighways: Boolean = true,
    ): ApiRankedCandidates {
        val payload = RankedCandidatesRequestDto(
            fuelType = routingFuel().apiValue,
            origin = origin.toDto(),
            destination = destination.toDto(),
            costing = "auto",
            language = "it-IT",
            effectiveCngRangeKm = effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = effectiveCngRangeKm,
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = departureAt,
            includeClosed = false,
            intermediateStops = intermediateStops.map(Coordinate::toDto),
            allowHighways = allowHighways,
            optimizeFor = routingObjective().apiValue,
        )
        return post<RankedCandidatesResponseDto>(
            rankedCandidatesUrl,
            json.encodeToString(payload),
        ).toApiRankedCandidates()
    }

    suspend fun getRouteWithCngStop(
        origin: Coordinate,
        destination: Coordinate,
        mimitStationId: String,
        originDirection: RouteOriginDirection? = null,
        allowHighways: Boolean = true,
    ): ApiRouteWithCngStop {
        val payload = RouteWithCngStopRequestDto(
            fuelType = routingFuel().apiValue,
            origin = origin.toDto(),
            destination = destination.toDto(),
            costing = "auto",
            language = "it-IT",
            departureAt = OffsetDateTime.now().toString(),
            mimitStationId = mimitStationId,
            originHeadingDegrees = originDirection?.headingDegrees,
            originHeadingToleranceDegrees = originDirection?.headingToleranceDegrees,
            allowHighways = allowHighways,
            optimizeFor = routingObjective().apiValue,
        )
        return post<RouteWithCngStopResponseDto>(
            routeWithCngStopUrl,
            json.encodeToString(payload),
        ).toApiRouteWithCngStop()
    }

    suspend fun getPredictiveCngCandidates(
        origin: Coordinate,
        destination: Coordinate,
        effectiveCngRangeKm: Double,
        estimatedRemainingCngRangeKm: Double,
        reserveCngRangeKm: Double,
        maximumDetourMinutes: Double,
        departureAt: String,
        excludedMimitStationIds: Set<String> = emptySet(),
        estimatedRemainingGasolineRangeKm: Double? = null,
        reserveGasolineRangeKm: Double? = null,
        originDirection: RouteOriginDirection? = null,
        intermediateStops: List<Coordinate> = emptyList(),
        allowHighways: Boolean = true,
        reserveFuel: ReserveFuelRequest? = null,
    ): ApiPredictiveCandidates {
        val payload = PredictiveCandidatesRequestDto(
            fuelType = routingFuel().apiValue,
            origin = origin.toDto(),
            destination = destination.toDto(),
            costing = "auto",
            language = "it-IT",
            effectiveCngRangeKm = effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = estimatedRemainingCngRangeKm,
            reserveCngRangeKm = reserveCngRangeKm,
            estimatedRemainingGasolineRangeKm = estimatedRemainingGasolineRangeKm,
            reserveGasolineRangeKm = reserveGasolineRangeKm,
            mixedFuel = reserveFuel?.let {
                MixedFuelRequestDto(
                    fuelType = it.fuelType.apiValue,
                    estimatedRemainingRangeKm = it.estimatedRemainingRangeKm,
                    reserveRangeKm = it.reserveRangeKm,
                    fullRangeKm = it.fullRangeKm,
                    refuelIntermediateStopIndexes = it.refuelStopIndexes.sorted(),
                )
            },
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = departureAt,
            includeClosed = false,
            excludedMimitStationIds = excludedMimitStationIds.sorted(),
            originHeadingDegrees = originDirection?.headingDegrees,
            originHeadingToleranceDegrees = originDirection?.headingToleranceDegrees,
            intermediateStops = intermediateStops.map(Coordinate::toDto),
            allowHighways = allowHighways,
            optimizeFor = routingObjective().apiValue,
        )
        return post<PredictiveCandidatesResponseDto>(
            predictiveCandidatesUrl,
            json.encodeToString(payload),
            client = predictiveHttpClient,
        ).toApiPredictiveCandidates()
    }

    suspend fun getRouteWithCngItinerary(
        origin: Coordinate,
        destination: Coordinate,
        mimitStationIds: List<String>,
        effectiveCngRangeKm: Double,
        estimatedRemainingCngRangeKm: Double,
        reserveCngRangeKm: Double,
        originDirection: RouteOriginDirection? = null,
        allowHighways: Boolean = true,
    ): ApiRouteWithCngItinerary {
        val payload = RouteWithCngItineraryRequestDto(
            fuelType = routingFuel().apiValue,
            origin = origin.toDto(),
            destination = destination.toDto(),
            costing = "auto",
            language = "it-IT",
            departureAt = OffsetDateTime.now().toString(),
            mimitStationIds = mimitStationIds,
            effectiveCngRangeKm = effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = estimatedRemainingCngRangeKm,
            reserveCngRangeKm = reserveCngRangeKm,
            originHeadingDegrees = originDirection?.headingDegrees,
            originHeadingToleranceDegrees = originDirection?.headingToleranceDegrees,
            allowHighways = allowHighways,
            optimizeFor = routingObjective().apiValue,
        )
        return post<RouteWithCngItineraryResponseDto>(
            routeWithCngItineraryUrl,
            json.encodeToString(payload),
        ).toApiRouteWithCngItinerary()
    }

    private fun resolve(path: String): HttpUrl = apiBaseUrl.resolve(path)
        ?: error("COMPASS_API_BASE_URL cannot resolve $path")

    private suspend inline fun <reified ResponseDto> post(
        url: HttpUrl,
        requestJson: String,
        client: OkHttpClient = httpClient,
        maxBytes: Long = MAX_API_RESPONSE_BYTES,
    ): ResponseDto = withContext(Dispatchers.IO) {
        val endpoint = url.encodedPath
        val observesRouting = endpoint.contains("/api/v1/routes") || endpoint.contains("/api/v1/cng")
        val startedAtNanos = monotonicNanos()
        val request = authenticatedRequestBuilder()
            .url(url)
            .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        eventLogger(
            "request started: method=POST endpoint=$endpoint " +
                "call_timeout_ms=${client.callTimeoutMillis} " +
                "read_timeout_ms=${client.readTimeoutMillis}",
        )
        try {
            client.newCall(request).decodeCancellable { response ->
                val body = response.readApiBody(maxBytes)
                val error = if (response.isSuccessful) null else {
                    runCatching { json.decodeFromString<ErrorResponseDto>(body) }.getOrNull()
                }
                if (observesRouting) {
                    // Compass answered and so did its router, which refused this request:
                    // the server is reachable. A proxy 502 has no Compass error body.
                    routingAvailability(
                        response.code < 500 || error?.code in REACHABLE_ROUTING_ERROR_CODES,
                    )
                }
                eventLogger(
                    "request completed: method=POST endpoint=$endpoint status=${response.code} " +
                        "duration_ms=${elapsedMillis(startedAtNanos)}",
                )
                if (!response.isSuccessful) {
                    eventLogger(
                        "request rejected: method=POST endpoint=$endpoint status=${response.code} " +
                            "code=${error?.code ?: "none"} " +
                            "duration_ms=${elapsedMillis(startedAtNanos)}",
                    )
                    throw ApiClientException.Http(
                        statusCode = response.code,
                        code = error?.code ?: "http_${response.code}",
                    )
                }
                try {
                    json.decodeFromString<ResponseDto>(body)
                } catch (error: SerializationException) {
                    throw ApiClientException.InvalidResponse(error)
                }
            }
        } catch (error: CancellationException) {
            eventLogger(
                "request cancelled: method=POST endpoint=$endpoint " +
                    "duration_ms=${elapsedMillis(startedAtNanos)}",
            )
            throw error
        } catch (error: ApiClientException.Http) {
            throw error
        } catch (error: ApiClientException.InvalidResponse) {
            eventLogger(
                "request failed: method=POST endpoint=$endpoint kind=invalid_response " +
                    "duration_ms=${elapsedMillis(startedAtNanos)} " +
                    "cause=${error.cause.causesForLog()}",
            )
            throw error
        } catch (error: IOException) {
            if (error is SessionExpired) throw ApiClientException.Http(401, "invalid_credentials")
            if (observesRouting) routingAvailability(false)
            eventLogger(
                "request failed: method=POST endpoint=$endpoint kind=network " +
                    "duration_ms=${elapsedMillis(startedAtNanos)} cause=${error.causesForLog()}",
            )
            throw ApiClientException.Network(error)
        } catch (error: IllegalArgumentException) {
            eventLogger(
                "request failed: method=POST endpoint=$endpoint kind=invalid_response " +
                    "duration_ms=${elapsedMillis(startedAtNanos)} cause=${error.causesForLog()}",
            )
            throw ApiClientException.InvalidResponse(error)
        }
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        ((monotonicNanos() - startedAtNanos).coerceAtLeast(0L) / NANOS_PER_MILLISECOND)

    private fun authenticatedRequestBuilder(): Request.Builder = connectionProvider().authenticatedRequest()

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val PREDICTIVE_TIMEOUT_SECONDS = 240L
        val REACHABLE_ROUTING_ERROR_CODES = setOf("routing_provider_error")
    }

    private suspend inline fun <reified ResponseDto> get(
        url: HttpUrl, maxBytes: Long = MAX_API_RESPONSE_BYTES, client: OkHttpClient = httpClient,
    ): ResponseDto =
        withContext(Dispatchers.IO) {
            val endpoint = url.encodedPath
            val startedAtNanos = monotonicNanos()
            val request = authenticatedRequestBuilder().url(url).get().build()
            eventLogger("request started: method=GET endpoint=$endpoint")
            try {
                client.newCall(request).decodeCancellable { response ->
                    val body = response.readApiBody(maxBytes)
                    eventLogger(
                        "request completed: method=GET endpoint=$endpoint status=${response.code} " +
                            "duration_ms=${elapsedMillis(startedAtNanos)}",
                    )
                    if (!response.isSuccessful) {
                        val error = runCatching { json.decodeFromString<ErrorResponseDto>(body) }
                            .getOrNull()
                        throw ApiClientException.Http(
                            statusCode = response.code,
                            code = error?.code ?: "http_${response.code}",
                        )
                    }
                    try {
                        json.decodeFromString<ResponseDto>(body)
                    } catch (error: SerializationException) {
                        throw ApiClientException.InvalidResponse(error)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: ApiClientException.Http) {
                throw error
            } catch (error: ApiClientException.InvalidResponse) {
                throw error
            } catch (error: IOException) {
                if (error is SessionExpired) throw ApiClientException.Http(401, "invalid_credentials")
                eventLogger(
                    "request failed: method=GET endpoint=$endpoint kind=network " +
                        "duration_ms=${elapsedMillis(startedAtNanos)} cause=${error.causesForLog()}",
                )
                throw ApiClientException.Network(error)
            } catch (error: IllegalArgumentException) {
                throw ApiClientException.InvalidResponse(error)
            }
        }
}

data class ApiBackendSystemInfo(
    val service: String,
    val version: String,
    val status: String,
)

@Serializable
private data class HealthResponseDto(
    val status: String,
    val service: String,
    val version: String,
    val database: String,
    val routing: String,
    val data: String,
)

@Serializable
private data class PlaceSearchResponseDto(
    val query: String,
    val cacheable: Boolean = true,
    val results: List<PlaceSearchResultDto>,
)

@Serializable
private data class DestinationSuggestRequestDto(
    val intent: String,
    val operation: String,
    val query: String,
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    val language: String = "it",
    val context: DestinationContextDto? = null,
    /** Null when names are wanted, so servers without this field still accept the request. */
    @SerialName("place_names") val placeNames: Boolean? = null,
) {
    companion object {
        fun fromApi(value: ApiDestinationSuggestRequest) = DestinationSuggestRequestDto(
            intent = value.intent,
            operation = value.operation,
            query = value.query,
            sessionId = value.sessionId,
            revision = value.revision,
            placeNames = value.placeNames.takeUnless { it },
            context = value.context.takeIf {
                it.location != null || it.routeBounds != null
            }?.let { context ->
                DestinationContextDto(
                    location = context.location?.let {
                        CoordinateDto(it.latitude, it.longitude)
                    },
                    biasRadiusMeters = context.biasRadiusMeters,
                    routeBounds = context.routeBounds?.let {
                        DestinationBoundsDto(
                            southWest = CoordinateDto(
                                it.southWest.latitude,
                                it.southWest.longitude,
                            ),
                            northEast = CoordinateDto(
                                it.northEast.latitude,
                                it.northEast.longitude,
                            ),
                        )
                    },
                )
            },
        )
    }
}

@Serializable
private data class DestinationContextDto(
    val location: CoordinateDto? = null,
    @SerialName("bias_radius_meters") val biasRadiusMeters: Double? = null,
    @SerialName("route_bounds") val routeBounds: DestinationBoundsDto? = null,
)

@Serializable
private data class DestinationBoundsDto(
    @SerialName("south_west") val southWest: CoordinateDto,
    @SerialName("north_east") val northEast: CoordinateDto,
)

@Serializable
private data class DestinationSuggestResponseDto(
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    val provider: String,
    @SerialName("maximum_results") val maximumResults: Int,
    val results: List<DestinationSuggestionDto>,
)

@Serializable
private data class DestinationSuggestionDto(
    val id: String,
    val provider: String,
    @SerialName("provider_ref") val providerRef: String,
    val kind: String,
    val title: String,
    val subtitle: String?,
    @SerialName("address_preview") val addressPreview: String?,
    @SerialName("distance_meters") val distanceMeters: Int?,
    @SerialName("provider_rank") val providerRank: Int,
    @SerialName("requires_resolution") val requiresResolution: Boolean,
    val attribution: String,
    @SerialName("search_intent") val searchIntent: String? = null,
    @SerialName("marginal_added_duration_seconds")
    val marginalAddedDurationSeconds: Double? = null,
    @SerialName("total_added_duration_seconds") val totalAddedDurationSeconds: Double? = null,
    @SerialName("within_time_budget") val withinTimeBudget: Boolean? = null,
    @SerialName("insertion_leg_index") val insertionLegIndex: Int? = null,
)

@Serializable
private data class DestinationResolveRequestDto(
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    val provider: String,
    @SerialName("provider_ref") val providerRef: String,
)

@Serializable
private data class DestinationLocateRequestDto(
    val provider: String,
    @SerialName("provider_ref") val providerRef: String,
)

@Serializable
private data class DestinationLocateResponseDto(
    val provider: String,
    @SerialName("provider_ref") val providerRef: String,
    val location: CoordinateDto,
)

@Serializable
private data class DestinationResolveResponseDto(
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    val selection: ResolvedSelectionDto,
    @SerialName("navigation_target") val navigationTarget: NavigationTargetDto,
)

@Serializable
private data class AlongRouteSearchRequestDto(
    val intent: String,
    val query: String,
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    val language: String = "it",
    val route: AlongRouteContextDto?,
    @SerialName("page_cursor") val pageCursor: String?,
    @SerialName("full_search") val fullSearch: Boolean,
    /** Null when names are wanted, so servers without this field still accept the request. */
    @SerialName("place_names") val placeNames: Boolean? = null,
) {
    companion object {
        fun fromApi(value: ApiAlongRouteSearchRequest) = AlongRouteSearchRequestDto(
            intent = "ADD_STOP_ALONG_ROUTE",
            query = value.query,
            sessionId = value.sessionId,
            revision = value.revision,
            pageCursor = value.pageCursor,
            fullSearch = value.fullSearch,
            placeNames = value.placeNames.takeUnless { it },
            route = value.route?.toDto(),
        )
    }
}

@Serializable
private data class AlongRouteContextDto(
    @SerialName("route_id") val routeId: String,
    @SerialName("route_revision") val routeRevision: Int,
    val origin: CoordinateDto,
    @SerialName("final_destination") val finalDestination: CoordinateDto,
    @SerialName("remaining_waypoints") val remainingWaypoints: List<CoordinateDto>,
    val legs: List<AlongRouteLegDto>,
    @SerialName("allow_highways") val allowHighways: Boolean,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
    val costing: String,
    @SerialName("progress_shape_index") val progressShapeIndex: Int?,
    @SerialName("insertion_leg_index") val insertionLegIndex: Int?,
    @SerialName("baseline_duration_seconds") val baselineDurationSeconds: Double?,
    @SerialName("current_duration_seconds") val currentDurationSeconds: Double?,
    @SerialName("maximum_total_added_duration_seconds")
    val maximumTotalAddedDurationSeconds: Double?,
)

@Serializable
private data class AlongRouteLegDto(
    @SerialName("encoded_polyline") val encodedPolyline: String,
    val precision: Int,
)

private fun org.compass.cng.domain.model.AlongRouteContext.toDto() = AlongRouteContextDto(
    routeId = routeId,
    routeRevision = routeRevision,
    origin = origin.toDto(),
    finalDestination = finalDestination.toDto(),
    remainingWaypoints = remainingWaypoints.map(Coordinate::toDto),
    legs = legs.map { AlongRouteLegDto(it.encodedPolyline6, precision = 6) },
    allowHighways = allowHighways,
    optimizeFor = objective.apiValue,
    costing = travelMode.costing,
    progressShapeIndex = progressShapeIndex,
    insertionLegIndex = insertionLegIndex,
    baselineDurationSeconds = baselineDurationSeconds,
    currentDurationSeconds = currentDurationSeconds,
    maximumTotalAddedDurationSeconds = maximumTotalAddedDurationSeconds,
)

private fun org.compass.cng.domain.model.AlongRouteContext.hasCompleteTimePolicy(): Boolean =
    baselineDurationSeconds != null &&
        currentDurationSeconds != null &&
        maximumTotalAddedDurationSeconds != null

@Serializable
private data class AlongRouteSearchResponseDto(
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    @SerialName("route_id") val routeId: String,
    @SerialName("route_revision") val routeRevision: Int,
    @SerialName("route_fingerprint") val routeFingerprint: String,
    val mode: String,
    val limitation: String,
    @SerialName("next_page_cursor") val nextPageCursor: String?,
    val results: List<DestinationSuggestionDto>,
)

@Serializable
private data class AlongRouteResolveRequestDto(
    val intent: String,
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    @SerialName("route_id") val routeId: String,
    @SerialName("route_revision") val routeRevision: Int,
    @SerialName("route_fingerprint") val routeFingerprint: String,
    @SerialName("provider_ref") val providerRef: String,
    val route: AlongRouteContextDto,
)

@Serializable
private data class AlongRouteResolveResponseDto(
    @SerialName("session_id") val sessionId: String,
    val revision: Int,
    @SerialName("route_id") val routeId: String,
    @SerialName("route_revision") val routeRevision: Int,
    val selection: AlongRouteResolvedSelectionDto,
    @SerialName("navigation_target") val navigationTarget: NavigationTargetDto,
)

@Serializable
private data class AlongRouteResolvedSelectionDto(
    val provider: String,
    @SerialName("provider_ref") val providerRef: String,
    @SerialName("formatted_address") val formattedAddress: String?,
    val location: CoordinateDto,
    val kind: String,
    val attribution: List<String>,
)

@Serializable
private data class ResolvedSelectionDto(
    val provider: String,
    @SerialName("provider_ref") val providerRef: String,
    @SerialName("formatted_address") val formattedAddress: String?,
    @SerialName("address_components") val addressComponents: List<AddressComponentDto>,
    @SerialName("normalized_address") val normalizedAddress: NormalizedAddressDto,
    val location: CoordinateDto,
    val kind: String,
    @SerialName("resolution_status") val resolutionStatus: String,
    val attribution: List<String>,
    @SerialName("field_sources") val fieldSources: Map<String, String>,
)

@Serializable
private data class NormalizedAddressDto(
    val street: String?,
    @SerialName("street_number") val streetNumber: String?,
    val locality: String?,
    val province: String?,
    val region: String?,
    @SerialName("postal_code") val postalCode: String?,
    val country: String?,
)

@Serializable
private data class AddressComponentDto(
    @SerialName("long_text") val longText: String,
    @SerialName("short_text") val shortText: String?,
    val types: List<String>,
)

@Serializable
private data class NavigationTargetDto(
    val location: CoordinateDto,
    @SerialName("provider_ref") val providerRef: String?,
    @SerialName("map_label") val mapLabel: String,
)

@Serializable
private data class PlaceSearchResultDto(
    @SerialName("result_id") val resultId: String,
    @SerialName("display_name") val displayName: String,
    val address: String?,
    val location: CoordinateDto,
    val kind: String,
    val category: String?,
    @SerialName("poi_name") val poiName: String?,
    val provider: String,
    @SerialName("provider_place_id") val providerPlaceId: String?,
)

private fun Throwable?.causesForLog(): String {
    if (this == null) return "unknown"
    val names = mutableListOf<String>()
    var current: Throwable? = this
    while (current != null && names.size < 4) {
        names += current::class.java.simpleName.ifEmpty { current::class.java.name }
        current = current.cause
    }
    return names.joinToString(">")
}

sealed class ApiClientException(cause: Throwable? = null) : Exception(cause) {
    class Network(cause: Throwable) : ApiClientException(cause)
    class InvalidResponse(cause: Throwable) : ApiClientException(cause)
    class Http(
        val statusCode: Int,
        val code: String,
    ) : ApiClientException()
}

@Serializable
private data class CoordinateDto(
    val latitude: Double,
    val longitude: Double,
)

@Serializable
private data class RouteRequestDto(
    val origin: CoordinateDto,
    val destination: CoordinateDto,
    val costing: String,
    val language: String,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("origin_heading_degrees") val originHeadingDegrees: Double? = null,
    @SerialName("origin_heading_tolerance_degrees")
    val originHeadingToleranceDegrees: Int? = null,
    @SerialName("allow_highways") val allowHighways: Boolean = true,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
)

@Serializable
private data class RouteWithIntermediateStopRequestDto(
    val origin: CoordinateDto,
    @SerialName("intermediate_stop") val intermediateStop: CoordinateDto,
    val destination: CoordinateDto,
    val costing: String,
    val language: String,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("origin_heading_degrees") val originHeadingDegrees: Double? = null,
    @SerialName("origin_heading_tolerance_degrees")
    val originHeadingToleranceDegrees: Int? = null,
    @SerialName("allow_highways") val allowHighways: Boolean = true,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
)

@Serializable
private data class RouteWithIntermediateStopsRequestDto(
    val origin: CoordinateDto,
    @SerialName("intermediate_stops") val intermediateStops: List<CoordinateDto>,
    val destination: CoordinateDto,
    val costing: String,
    val language: String,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("origin_heading_degrees") val originHeadingDegrees: Double? = null,
    @SerialName("origin_heading_tolerance_degrees")
    val originHeadingToleranceDegrees: Int? = null,
    @SerialName("allow_highways") val allowHighways: Boolean = true,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
)

@Serializable
private data class RankedCandidatesRequestDto(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("fuel_type") val fuelType: String = "cng",
    val origin: CoordinateDto,
    val destination: CoordinateDto,
    val costing: String,
    val language: String,
    @SerialName("effective_cng_range_km") val effectiveCngRangeKm: Double?,
    @SerialName("estimated_remaining_cng_range_km")
    val estimatedRemainingCngRangeKm: Double?,
    @SerialName("maximum_detour_minutes") val maximumDetourMinutes: Double,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("include_closed") val includeClosed: Boolean,
    @SerialName("intermediate_stops") val intermediateStops: List<CoordinateDto> = emptyList(),
    @SerialName("allow_highways") val allowHighways: Boolean = true,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
)

@Serializable
private data class PredictiveCandidatesRequestDto(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("fuel_type") val fuelType: String = "cng",
    val origin: CoordinateDto,
    val destination: CoordinateDto,
    val costing: String,
    val language: String,
    @SerialName("effective_cng_range_km") val effectiveCngRangeKm: Double,
    @SerialName("estimated_remaining_cng_range_km")
    val estimatedRemainingCngRangeKm: Double,
    @SerialName("reserve_cng_range_km") val reserveCngRangeKm: Double,
    @SerialName("estimated_remaining_gasoline_range_km")
    val estimatedRemainingGasolineRangeKm: Double?,
    @SerialName("reserve_gasoline_range_km") val reserveGasolineRangeKm: Double?,
    // Backends before 0.9.0 reject the field: never send it unless a mixed plan is requested.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("mixed_fuel") val mixedFuel: MixedFuelRequestDto? = null,
    @SerialName("maximum_detour_minutes") val maximumDetourMinutes: Double,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("include_closed") val includeClosed: Boolean,
    @SerialName("excluded_mimit_station_ids") val excludedMimitStationIds: List<String>,
    @SerialName("origin_heading_degrees") val originHeadingDegrees: Double? = null,
    @SerialName("origin_heading_tolerance_degrees")
    val originHeadingToleranceDegrees: Int? = null,
    @SerialName("intermediate_stops") val intermediateStops: List<CoordinateDto> = emptyList(),
    @SerialName("allow_highways") val allowHighways: Boolean = true,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
)

@Serializable
private data class MixedFuelRequestDto(
    @SerialName("fuel_type") val fuelType: String,
    @SerialName("estimated_remaining_range_km") val estimatedRemainingRangeKm: Double,
    @SerialName("reserve_range_km") val reserveRangeKm: Double,
    @SerialName("full_range_km") val fullRangeKm: Double?,
    @SerialName("refuel_intermediate_stop_indexes") val refuelIntermediateStopIndexes: List<Int>,
)

@Serializable
private data class RouteWithCngStopRequestDto(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("fuel_type") val fuelType: String = "cng",
    val origin: CoordinateDto,
    val destination: CoordinateDto,
    val costing: String,
    val language: String,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("mimit_station_id") val mimitStationId: String,
    @SerialName("origin_heading_degrees") val originHeadingDegrees: Double? = null,
    @SerialName("origin_heading_tolerance_degrees")
    val originHeadingToleranceDegrees: Int? = null,
    @SerialName("allow_highways") val allowHighways: Boolean = true,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
)

@Serializable
private data class RouteWithCngItineraryRequestDto(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("fuel_type") val fuelType: String = "cng",
    val origin: CoordinateDto,
    val destination: CoordinateDto,
    val costing: String,
    val language: String,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("mimit_station_ids") val mimitStationIds: List<String>,
    @SerialName("effective_cng_range_km") val effectiveCngRangeKm: Double,
    @SerialName("estimated_remaining_cng_range_km")
    val estimatedRemainingCngRangeKm: Double,
    @SerialName("reserve_cng_range_km") val reserveCngRangeKm: Double,
    @SerialName("origin_heading_degrees") val originHeadingDegrees: Double? = null,
    @SerialName("origin_heading_tolerance_degrees")
    val originHeadingToleranceDegrees: Int? = null,
    @SerialName("allow_highways") val allowHighways: Boolean = true,
    // Backends before 0.16.0 reject the field: never send the default.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("optimize_for") val optimizeFor: String = "time",
)

@Serializable
private data class RouteGeometryDto(
    val format: String,
    @SerialName("encoded_polyline") val encodedPolyline: String,
)

@Serializable
private data class RouteSpeedLimitDto(
    @SerialName("begin_shape_index") val beginShapeIndex: Int,
    @SerialName("end_shape_index") val endShapeIndex: Int,
    @SerialName("speed_limit_kph") val speedLimitKph: Int,
)

@Serializable
private data class ManeuverDto(
    val type: Int,
    val instruction: String,
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    @SerialName("begin_shape_index") val beginShapeIndex: Int,
    @SerialName("end_shape_index") val endShapeIndex: Int,
    @SerialName("street_names") val streetNames: List<String>,
    @SerialName("verbal_transition_alert_instruction")
    val verbalTransitionAlertInstruction: String?,
    @SerialName("verbal_pre_transition_instruction")
    val verbalPreTransitionInstruction: String?,
    @SerialName("verbal_post_transition_instruction")
    val verbalPostTransitionInstruction: String?,
    @SerialName("bearing_before") val bearingBefore: Int?,
    @SerialName("bearing_after") val bearingAfter: Int?,
    @SerialName("travel_mode") val travelMode: String?,
    @SerialName("travel_type") val travelType: String?,
    val sign: ManeuverSignDto? = null,
    @SerialName("roundabout_exit_count") val roundaboutExitCount: Int? = null,
)

@Serializable
private data class ManeuverSignElementDto(
    val text: String,
    @SerialName("consecutive_count") val consecutiveCount: Int? = null,
)

@Serializable
private data class ManeuverSignDto(
    @SerialName("exit_number_elements")
    val exitNumberElements: List<ManeuverSignElementDto>,
    @SerialName("exit_branch_elements")
    val exitBranchElements: List<ManeuverSignElementDto>,
    @SerialName("exit_toward_elements")
    val exitTowardElements: List<ManeuverSignElementDto>,
    @SerialName("exit_name_elements")
    val exitNameElements: List<ManeuverSignElementDto>,
)

@Serializable
private data class RouteResponseDto(
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val geometry: RouteGeometryDto,
    val maneuvers: List<ManeuverDto>,
    @SerialName("speed_limits") val speedLimits: List<RouteSpeedLimitDto> = emptyList(),
    @SerialName("speed_limit_source") val speedLimitSource: String? = null,
    val provider: String,
    @SerialName("uses_highways") val usesHighways: Boolean = false,
    val navigation: NavigationTimingDto? = null,
)

@Serializable
private data class NavigationTimingDto(
    @SerialName("route_id") val routeId: String,
    @SerialName("driving_duration_seconds") val drivingDurationSeconds: Double,
    @SerialName("remaining_driving_duration_seconds")
    val remainingDrivingDurationSeconds: Double,
    @SerialName("refueling_stop_count") val refuelingStopCount: Int,
    @SerialName("dwell_seconds_per_refueling_stop")
    val dwellSecondsPerRefuelingStop: Int,
    @SerialName("total_refueling_dwell_seconds") val totalRefuelingDwellSeconds: Double,
    @SerialName("total_trip_duration_seconds") val totalTripDurationSeconds: Double,
    @SerialName("departure_at") val departureAt: String?,
    @SerialName("driving_arrival_at") val drivingArrivalAt: String?,
    @SerialName("trip_arrival_at") val tripArrivalAt: String?,
)

@Serializable
private data class CorridorPolicyDto(
    @SerialName("effective_cng_range_km") val effectiveCngRangeKm: Double?,
    @SerialName("range_fraction") val rangeFraction: Double,
    @SerialName("uncapped_radius_km") val uncappedRadiusKm: Double?,
    @SerialName("radius_km") val radiusKm: Double,
    @SerialName("cap_applied") val capApplied: String,
)

@Serializable
private data class SpatialPruningMetricsDto(
    @SerialName("active_station_count") val activeStationCount: Int,
    @SerialName("active_station_with_location_count") val activeStationWithLocationCount: Int,
    @SerialName("excluded_missing_location_count") val excludedMissingLocationCount: Int,
    @SerialName("corridor_candidate_count") val corridorCandidateCount: Int,
    @SerialName("returned_candidate_count") val returnedCandidateCount: Int,
    @SerialName("pruned_with_location_count") val prunedWithLocationCount: Int,
    @SerialName("reduction_ratio") val reductionRatio: Double,
    @SerialName("candidate_limit_applied") val candidateLimitApplied: Boolean,
    @SerialName("routing_calls") val routingCalls: Int,
)

@Serializable
private data class NetworkCostBasisDto(
    val provider: String,
    @SerialName("duration_model") val durationModel: String,
    @SerialName("distance_model") val distanceModel: String,
)

@Serializable
private data class NetworkEvaluationMetricsDto(
    @SerialName("spatial_candidate_count") val spatialCandidateCount: Int,
    @SerialName("matrix_candidate_count") val matrixCandidateCount: Int,
    @SerialName("reachable_candidate_count") val reachableCandidateCount: Int,
    @SerialName("unreachable_candidate_count") val unreachableCandidateCount: Int,
    @SerialName("eligible_candidate_count") val eligibleCandidateCount: Int,
    @SerialName("excluded_by_range_count") val excludedByRangeCount: Int? = null,
    @SerialName("excluded_by_detour_count") val excludedByDetourCount: Int,
    @SerialName("matrix_batch_size") val matrixBatchSize: Int,
    @SerialName("matrix_calls") val matrixCalls: Int,
    @SerialName("matrix_fallback_splits") val matrixFallbackSplits: Int,
    @SerialName("matrix_location_failures") val matrixLocationFailures: Int,
    @SerialName("base_route_calls") val baseRouteCalls: Int,
    @SerialName("per_candidate_route_calls") val perCandidateRouteCalls: Int,
)

@Serializable
private data class RankingPolicyDto(
    @SerialName("detour_weight") val detourWeight: Double,
    @SerialName("opening_weight") val openingWeight: Double,
    @SerialName("price_weight") val priceWeight: Double,
    @SerialName("price_freshness_weight") val priceFreshnessWeight: Double,
    @SerialName("unknown_opening_score") val unknownOpeningScore: Double,
    @SerialName("closed_score_multiplier") val closedScoreMultiplier: Double,
    @SerialName("price_freshness_hours") val priceFreshnessHours: Double,
    @SerialName("opening_hours_timezone") val openingHoursTimezone: String,
    @SerialName("opening_hours_country") val openingHoursCountry: String,
    @SerialName("price_selection") val priceSelection: String,
    @SerialName("closed_candidate_policy") val closedCandidatePolicy: String,
)

@Serializable
private data class RankingEvaluationMetricsDto(
    @SerialName("detour_eligible_candidate_count") val detourEligibleCandidateCount: Int,
    @SerialName("opening_open_count") val openingOpenCount: Int,
    @SerialName("opening_closed_count") val openingClosedCount: Int,
    @SerialName("opening_unknown_count") val openingUnknownCount: Int,
    @SerialName("opening_valid_count") val openingValidCount: Int,
    @SerialName("opening_missing_count") val openingMissingCount: Int,
    @SerialName("opening_invalid_count") val openingInvalidCount: Int,
    @SerialName("excluded_closed_count") val excludedClosedCount: Int,
    @SerialName("price_available_count") val priceAvailableCount: Int,
    @SerialName("price_missing_count") val priceMissingCount: Int,
    @SerialName("ranked_candidate_count") val rankedCandidateCount: Int,
    @SerialName("enrichment_queries") val enrichmentQueries: Int,
)

@Serializable
private data class OpeningEvaluationDto(
    val state: String,
    val validation: String,
    @SerialName("opening_hours") val openingHours: String?,
    val source: String?,
    @SerialName("source_confidence") val sourceConfidence: Double?,
    @SerialName("evaluated_at") val evaluatedAt: String,
    val timezone: String,
    @SerialName("next_change_at") val nextChangeAt: String?,
    val comment: String?,
    val warnings: List<String>,
)

@Serializable
internal data class NearbyFuelStationDto(
    @SerialName("mimit_station_id") val id: String,
    @SerialName("fuel_type") val fuel: String,
    val name: String?,
    val municipality: String?,
    val location: NearbyFuelCoordinateDto,
    @SerialName("distance_meters") val distanceMeters: Double,
    val price: CngPriceDto?,
)

@Serializable
internal data class NearbyFuelCoordinateDto(
    val latitude: Double,
    val longitude: Double,
    val source: String? = null,
)

@Serializable
internal data class NearestFuelStationsDto(
    @SerialName("road_costs") val roadCosts: String,
    val stations: List<NearestFuelStationDto>,
)

@Serializable
internal data class NearestFuelStationDto(
    @SerialName("mimit_station_id") val id: String,
    @SerialName("fuel_type") val fuel: String,
    val name: String?,
    val municipality: String?,
    val location: NearbyFuelCoordinateDto,
    @SerialName("distance_meters") val distanceMeters: Double,
    val price: CngPriceDto?,
    @SerialName("road_distance_meters") val roadDistanceMeters: Double?,
    @SerialName("road_duration_seconds") val roadDurationSeconds: Double?,
)

@Serializable
internal data class CngPriceDto(
    @SerialName("unit_price") val unitPrice: Double,
    val currency: String,
    val unit: String,
    @SerialName("service_mode") val serviceMode: String,
    @SerialName("observed_at") val observedAt: String,
    @SerialName("ingested_at") val ingestedAt: String,
    @SerialName("source_name") val sourceName: String,
    @SerialName("age_seconds") val ageSeconds: Double?,
    @SerialName("freshness_state") val freshnessState: String,
    // Station endpoints add the product; ranking responses omit it.
    @SerialName("fuel_type") val fuelType: String? = null,
)

@Serializable
private data class RankingBreakdownDto(
    val rank: Int,
    @SerialName("total_score") val totalScore: Double,
    @SerialName("detour_score") val detourScore: Double,
    @SerialName("opening_score") val openingScore: Double,
    @SerialName("price_score") val priceScore: Double,
    @SerialName("price_freshness_score") val priceFreshnessScore: Double,
    @SerialName("detour_contribution") val detourContribution: Double,
    @SerialName("opening_contribution") val openingContribution: Double,
    @SerialName("price_contribution") val priceContribution: Double,
    @SerialName("price_freshness_contribution") val priceFreshnessContribution: Double,
    @SerialName("availability_multiplier") val availabilityMultiplier: Double,
)

@Serializable
private data class RankedCandidateDto(
    @SerialName("station_id") val stationId: Long,
    @SerialName("mimit_station_id") val mimitStationId: String,
    val name: String?,
    val municipality: String?,
    val province: String?,
    val latitude: Double,
    val longitude: Double,
    @SerialName("straight_line_distance_to_route_meters")
    val straightLineDistanceToRouteMeters: Double,
    @SerialName("route_fraction") val routeFraction: Double,
    @SerialName("distance_from_previous_waypoint_meters")
    val distanceFromPreviousWaypointMeters: Double,
    @SerialName("duration_from_previous_waypoint_seconds")
    val durationFromPreviousWaypointSeconds: Double,
    @SerialName("station_to_destination_distance_meters")
    val stationToDestinationDistanceMeters: Double,
    @SerialName("station_to_destination_duration_seconds")
    val stationToDestinationDurationSeconds: Double,
    @SerialName("route_via_station_distance_meters") val routeViaStationDistanceMeters: Double,
    @SerialName("route_via_station_duration_seconds") val routeViaStationDurationSeconds: Double,
    @SerialName("extra_distance_meters") val extraDistanceMeters: Double,
    @SerialName("detour_duration_seconds") val detourDurationSeconds: Double,
    @SerialName("detour_minutes") val detourMinutes: Double,
    @SerialName("station_eta") val stationEta: String,
    @SerialName("destination_eta") val destinationEta: String,
    val opening: OpeningEvaluationDto,
    val phone: String?,
    val brand: String?,
    val operator: String?,
    @SerialName("osm_match_confidence") val osmMatchConfidence: Double?,
    val price: CngPriceDto?,
    val ranking: RankingBreakdownDto,
)

@Serializable
private data class RankedCandidatesResponseDto(
    val stage: String,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("maximum_detour_minutes") val maximumDetourMinutes: Double,
    @SerialName("base_route") val baseRoute: RouteResponseDto,
    val corridor: CorridorPolicyDto,
    @SerialName("spatial_pruning") val spatialPruning: SpatialPruningMetricsDto,
    @SerialName("cost_basis") val costBasis: NetworkCostBasisDto,
    @SerialName("network_evaluation") val networkEvaluation: NetworkEvaluationMetricsDto,
    @SerialName("ranking_policy") val rankingPolicy: RankingPolicyDto,
    @SerialName("ranking_evaluation") val rankingEvaluation: RankingEvaluationMetricsDto,
    val candidates: List<RankedCandidateDto>,
)

@Serializable
private data class PredictiveRangeBasisDto(
    @SerialName("effective_cng_range_km") val effectiveCngRangeKm: Double,
    @SerialName("estimated_remaining_cng_range_km")
    val estimatedRemainingCngRangeKm: Double,
    @SerialName("reserve_cng_range_km") val reserveCngRangeKm: Double,
    @SerialName("usable_range_before_reserve_km") val usableRangeBeforeReserveKm: Double,
    @SerialName("remaining_route_distance_km") val remainingRouteDistanceKm: Double,
    @SerialName("range_shortfall_to_destination_km") val rangeShortfallToDestinationKm: Double,
    @SerialName("destination_reachable_with_reserve")
    val destinationReachableWithReserve: Boolean,
    @SerialName("remaining_route_origin") val remainingRouteOrigin: String,
    @SerialName("consumption_model") val consumptionModel: String,
)

@Serializable
private data class PredictiveReachabilityMetricsDto(
    @SerialName("detour_eligible_candidate_count") val detourEligibleCandidateCount: Int,
    @SerialName("reachable_before_reserve_count") val reachableBeforeReserveCount: Int,
    @SerialName("excluded_unreachable_before_reserve_count")
    val excludedUnreachableBeforeReserveCount: Int,
    @SerialName("ranked_reachable_candidate_count") val rankedReachableCandidateCount: Int,
    @SerialName("furthest_reachable_route_fraction") val furthestReachableRouteFraction: Double?,
    @SerialName("evaluation_skipped_destination_reachable")
    val evaluationSkippedDestinationReachable: Boolean,
    @SerialName("pairwise_matrix_calls") val pairwiseMatrixCalls: Int,
    @SerialName("pairwise_matrix_fallback_splits") val pairwiseMatrixFallbackSplits: Int,
    @SerialName("pairwise_matrix_location_failures") val pairwiseMatrixLocationFailures: Int,
    @SerialName("itinerary_search_labels") val itinerarySearchLabels: Int,
)

@Serializable
private data class PredictiveRankedCandidateDto(
    val candidate: RankedCandidateDto,
    @SerialName("estimated_remaining_range_at_arrival_km")
    val estimatedRemainingRangeAtArrivalKm: Double,
    @SerialName("reserve_margin_at_arrival_km") val reserveMarginAtArrivalKm: Double,
)

@Serializable
private data class PredictiveItineraryStopDto(
    val sequence: Int,
    @SerialName("station_id") val stationId: Long,
    @SerialName("mimit_station_id") val mimitStationId: String,
    val name: String?,
    val municipality: String?,
    val province: String?,
    val location: CoordinateDto,
    @SerialName("arrival_at") val arrivalAt: String,
    @SerialName("leg_distance_meters") val legDistanceMeters: Double,
    @SerialName("leg_duration_seconds") val legDurationSeconds: Double,
    @SerialName("available_range_at_departure_km") val availableRangeAtDepartureKm: Double,
    @SerialName("estimated_remaining_range_at_arrival_km")
    val estimatedRemainingRangeAtArrivalKm: Double,
    @SerialName("reserve_margin_at_arrival_km") val reserveMarginAtArrivalKm: Double,
    val opening: OpeningEvaluationDto,
    val phone: String?,
    val brand: String?,
    val operator: String?,
    @SerialName("osm_match_confidence") val osmMatchConfidence: Double?,
    val price: CngPriceDto?,
    @SerialName("insertion_leg_index") val insertionLegIndex: Int = 0,
    @SerialName("dwell_time_seconds")
    val dwellTimeSeconds: Int = DEFAULT_CNG_REFUEL_DWELL_SECONDS,
)

@Serializable
private data class PredictiveDestinationLegDto(
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    @SerialName("available_range_at_departure_km") val availableRangeAtDepartureKm: Double,
    @SerialName("estimated_remaining_range_at_arrival_km")
    val estimatedRemainingRangeAtArrivalKm: Double,
    @SerialName("reserve_margin_at_arrival_km") val reserveMarginAtArrivalKm: Double,
    @SerialName("destination_eta") val destinationEta: String,
)

@Serializable
private data class PredictiveItineraryDto(
    val stops: List<PredictiveItineraryStopDto>,
    @SerialName("destination_leg") val destinationLeg: PredictiveDestinationLegDto,
    @SerialName("total_distance_meters") val totalDistanceMeters: Double,
    @SerialName("total_duration_seconds") val totalDurationSeconds: Double,
    @SerialName("total_refueling_dwell_seconds")
    val totalRefuelingDwellSeconds: Double = stops.sumOf { it.dwellTimeSeconds.toDouble() },
    @SerialName("total_trip_duration_seconds")
    val totalTripDurationSeconds: Double = totalDurationSeconds + totalRefuelingDwellSeconds,
    @SerialName("refuel_assumption") val refuelAssumption: String,
    @SerialName("distance_model") val distanceModel: String,
)

@Serializable
private data class PredictiveCandidatesResponseDto(
    val stage: String,
    @SerialName("suggestion_state") val suggestionState: String,
    @SerialName("departure_at") val departureAt: String,
    @SerialName("maximum_detour_minutes") val maximumDetourMinutes: Double,
    @SerialName("excluded_mimit_station_ids")
    val excludedMimitStationIds: List<String> = emptyList(),
    @SerialName("base_route") val baseRoute: RouteResponseDto,
    val corridor: CorridorPolicyDto,
    @SerialName("spatial_pruning") val spatialPruning: SpatialPruningMetricsDto,
    @SerialName("cost_basis") val costBasis: NetworkCostBasisDto,
    @SerialName("network_evaluation") val networkEvaluation: NetworkEvaluationMetricsDto,
    @SerialName("range_basis") val rangeBasis: PredictiveRangeBasisDto,
    @SerialName("reachability_evaluation")
    val reachabilityEvaluation: PredictiveReachabilityMetricsDto,
    @SerialName("ranking_policy") val rankingPolicy: RankingPolicyDto,
    @SerialName("ranking_evaluation") val rankingEvaluation: RankingEvaluationMetricsDto,
    val candidates: List<PredictiveRankedCandidateDto>,
    val itinerary: PredictiveItineraryDto?,
    @SerialName("gasoline_fallback") val gasolineFallback: GasolineFallbackDto? = null,
    @SerialName("mixed_fuel_plan") val mixedFuelPlan: MixedFuelPlanDto? = null,
)

@Serializable
private data class MixedFuelPlanDto(
    @SerialName("reserve_fuel_type") val reserveFuelType: String,
    val stops: List<MixedFuelStopDto>,
    @SerialName("destination_leg") val destinationLeg: MixedFuelLegDto,
    @SerialName("destination_eta") val destinationEta: String,
    @SerialName("reserve_fuel_stop_count") val reserveFuelStopCount: Int,
    @SerialName("reserve_fuel_distance_meters") val reserveFuelDistanceMeters: Double,
    @SerialName("total_distance_meters") val totalDistanceMeters: Double,
    @SerialName("total_duration_seconds") val totalDurationSeconds: Double,
    @SerialName("total_refueling_dwell_seconds") val totalRefuelingDwellSeconds: Double,
    @SerialName("total_trip_duration_seconds") val totalTripDurationSeconds: Double,
    @SerialName("refuel_assumption") val refuelAssumption: String,
    @SerialName("consumption_order") val consumptionOrder: String,
    @SerialName("distance_model") val distanceModel: String,
)

@Serializable
private data class MixedFuelLegDto(
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    @SerialName("reserve_fuel_distance_meters") val reserveFuelDistanceMeters: Double,
    @SerialName("primary_range_at_departure_km") val primaryRangeAtDepartureKm: Double,
    @SerialName("primary_range_at_arrival_km") val primaryRangeAtArrivalKm: Double,
    @SerialName("reserve_fuel_range_at_departure_km") val reserveFuelRangeAtDepartureKm: Double,
    @SerialName("reserve_fuel_range_at_arrival_km") val reserveFuelRangeAtArrivalKm: Double,
)

@Serializable
private data class MixedFuelStopDto(
    val sequence: Int,
    @SerialName("fuel_type") val fuelType: String,
    @SerialName("station_id") val stationId: Long,
    @SerialName("mimit_station_id") val mimitStationId: String,
    val name: String?,
    val municipality: String?,
    val province: String?,
    val location: CoordinateDto,
    @SerialName("arrival_at") val arrivalAt: String,
    val leg: MixedFuelLegDto,
    val opening: OpeningEvaluationDto,
    val phone: String?,
    val brand: String?,
    val operator: String?,
    @SerialName("osm_match_confidence") val osmMatchConfidence: Double?,
    val price: CngPriceDto?,
    @SerialName("dwell_time_seconds") val dwellTimeSeconds: Int,
    @SerialName("insertion_leg_index") val insertionLegIndex: Int,
)

@Serializable
private data class GasolineFallbackDto(
    @SerialName("estimated_remaining_gasoline_range_km")
    val estimatedRemainingGasolineRangeKm: Double,
    @SerialName("reserve_gasoline_range_km") val reserveGasolineRangeKm: Double,
    @SerialName("usable_gasoline_range_km") val usableGasolineRangeKm: Double,
    @SerialName("cng_range_used_before_switch_km") val cngRangeUsedBeforeSwitchKm: Double,
    @SerialName("required_gasoline_range_km") val requiredGasolineRangeKm: Double,
    @SerialName("gasoline_margin_at_destination_km")
    val gasolineMarginAtDestinationKm: Double,
    val strategy: String,
)

@Serializable
private data class SelectedCngStopDto(
    @SerialName("mimit_station_id") val mimitStationId: String,
    val name: String?,
    val municipality: String?,
    val province: String?,
    val location: CoordinateDto,
    @SerialName("expected_arrival_at") val expectedArrivalAt: String? = null,
    @SerialName("dwell_time_seconds")
    val dwellTimeSeconds: Int = DEFAULT_CNG_REFUEL_DWELL_SECONDS,
)

@Serializable
private data class RouteLegDto(
    val sequence: Int? = null,
    val kind: String,
    val origin: CoordinateDto,
    val destination: CoordinateDto,
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val geometry: RouteGeometryDto,
    val maneuvers: List<ManeuverDto>,
    @SerialName("speed_limits") val speedLimits: List<RouteSpeedLimitDto> = emptyList(),
    @SerialName("speed_limit_source") val speedLimitSource: String? = null,
    @SerialName("uses_highways") val usesHighways: Boolean = false,
)

@Serializable
private data class RouteWithCngStopResponseDto(
    @SerialName("selected_stop") val selectedStop: SelectedCngStopDto,
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val legs: List<RouteLegDto>,
    val provider: String,
    @SerialName("uses_highways") val usesHighways: Boolean = false,
    val navigation: NavigationTimingDto? = null,
)

@Serializable
private data class RouteWithIntermediateStopResponseDto(
    @SerialName("intermediate_stop") val intermediateStop: CoordinateDto,
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val legs: List<RouteLegDto>,
    val provider: String,
    @SerialName("uses_highways") val usesHighways: Boolean = false,
    val navigation: NavigationTimingDto? = null,
)

@Serializable
private data class RouteWithIntermediateStopsResponseDto(
    @SerialName("intermediate_stops") val intermediateStops: List<CoordinateDto>,
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val legs: List<RouteLegDto>,
    val provider: String,
    @SerialName("uses_highways") val usesHighways: Boolean = false,
    val navigation: NavigationTimingDto? = null,
)

@Serializable
private data class CngItineraryStopDto(
    val sequence: Int,
    @SerialName("mimit_station_id") val mimitStationId: String,
    val name: String?,
    val municipality: String?,
    val province: String?,
    val location: CoordinateDto,
    @SerialName("expected_arrival_at") val expectedArrivalAt: String? = null,
    @SerialName("dwell_time_seconds")
    val dwellTimeSeconds: Int = DEFAULT_CNG_REFUEL_DWELL_SECONDS,
)

@Serializable
private data class CngItineraryRouteLegDto(
    val sequence: Int,
    val kind: String,
    val origin: CoordinateDto,
    val destination: CoordinateDto,
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val geometry: RouteGeometryDto,
    val maneuvers: List<ManeuverDto>,
    @SerialName("speed_limits") val speedLimits: List<RouteSpeedLimitDto> = emptyList(),
    @SerialName("speed_limit_source") val speedLimitSource: String? = null,
    @SerialName("uses_highways") val usesHighways: Boolean = false,
    @SerialName("available_range_at_departure_km") val availableRangeAtDepartureKm: Double,
    @SerialName("estimated_remaining_range_at_arrival_km")
    val estimatedRemainingRangeAtArrivalKm: Double,
    @SerialName("reserve_margin_at_arrival_km") val reserveMarginAtArrivalKm: Double,
)

@Serializable
private data class RouteWithCngItineraryResponseDto(
    @SerialName("selected_stops") val selectedStops: List<CngItineraryStopDto>,
    @SerialName("distance_meters") val distanceMeters: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val legs: List<CngItineraryRouteLegDto>,
    val provider: String,
    @SerialName("uses_highways") val usesHighways: Boolean = false,
    @SerialName("range_validation") val rangeValidation: String,
    val navigation: NavigationTimingDto? = null,
)

@Serializable
private data class ErrorResponseDto(
    val code: String,
    val message: String,
)

private fun Coordinate.toDto(): CoordinateDto = CoordinateDto(
    latitude = latitude,
    longitude = longitude,
)

private fun PlaceSearchResponseDto.toApiPlaceSearchResults(): ApiPlaceSearchResults =
    ApiPlaceSearchResults(
        query = query,
        cacheable = cacheable,
        results = results.map { result ->
            require(result.resultId.isNotBlank() && result.displayName.isNotBlank()) {
                "place result identity must not be blank"
            }
            require(result.kind in setOf("address", "locality", "poi", "coordinate", "unknown")) {
                "unsupported place result kind"
            }
            ApiPlaceSearchResult(
                id = result.resultId,
                displayName = result.displayName,
                address = result.address,
                latitude = result.location.latitude,
                longitude = result.location.longitude,
                kind = result.kind,
                category = result.category,
                poiName = result.poiName,
                provider = result.provider,
            )
        },
    )

private fun DestinationSuggestResponseDto.toApi(): ApiDestinationSuggestions {
    require(provider == "google_places_new" && maximumResults in setOf(5, 10))
    return ApiDestinationSuggestions(
        sessionId = sessionId,
        revision = revision,
        results = results.map { result ->
            require(result.provider == "google_places_new" && result.requiresResolution)
            require(result.kind in setOf("business", "address", "locality", "unknown"))
            ApiDestinationSuggestion(
                id = result.id,
                provider = result.provider,
                providerRef = result.providerRef,
                kind = result.kind,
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

private fun AlongRouteSearchResponseDto.toApi(): ApiAlongRouteSearchResults {
    require(mode in setOf("route_biased", "route_time_filtered", "global_specific"))
    return ApiAlongRouteSearchResults(
        sessionId = sessionId,
        revision = revision,
        routeId = routeId,
        routeRevision = routeRevision,
        routeFingerprint = routeFingerprint,
        mode = mode,
        limitation = limitation,
        nextPageCursor = nextPageCursor,
        results = results.map { result ->
            require(result.provider == "google_places_new" && !result.requiresResolution)
            require(result.kind in setOf("business", "address", "locality", "unknown"))
            ApiDestinationSuggestion(
                id = result.id,
                provider = result.provider,
                providerRef = result.providerRef,
                kind = result.kind,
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

private fun AlongRouteResolveResponseDto.toApi(): ApiResolvedDestination {
    require(selection.provider == "google_places_new")
    require(selection.kind in setOf("business", "address", "locality", "unknown"))
    require(navigationTarget.mapLabel == "Destinazione selezionata")
    require(navigationTarget.providerRef == selection.providerRef)
    val coordinate = Coordinate(selection.location.latitude, selection.location.longitude)
    require(
        coordinate == Coordinate(
            navigationTarget.location.latitude,
            navigationTarget.location.longitude,
        ),
    )
    return ApiResolvedDestination(
        sessionId = sessionId,
        revision = revision,
        provider = selection.provider,
        providerRef = selection.providerRef,
        formattedAddress = selection.formattedAddress,
        addressComponents = emptyList(),
        normalizedAddress = ApiNormalizedAddress(null, null, null, null, null, null, null),
        coordinate = coordinate,
        kind = selection.kind,
        attribution = selection.attribution,
        fieldSources = mapOf(
            "formatted_address" to "google_places_new",
            "location" to "google_places_new",
        ),
        navigationCoordinate = coordinate,
        navigationProviderRef = navigationTarget.providerRef,
        mapLabel = navigationTarget.mapLabel,
    )
}

private fun DestinationResolveResponseDto.toApi(): ApiResolvedDestination {
    require(selection.provider == "google_places_new")
    require(selection.resolutionStatus == "resolved")
    require(selection.kind in setOf("business", "address", "locality", "unknown"))
    require(navigationTarget.mapLabel == "Destinazione selezionata")
    require(navigationTarget.providerRef == selection.providerRef)
    require(selection.fieldSources.values.all { it == "google_places_new" })
    require("location" in selection.fieldSources)
    val selectionCoordinate = Coordinate(selection.location.latitude, selection.location.longitude)
    val navigationCoordinate = Coordinate(
        navigationTarget.location.latitude,
        navigationTarget.location.longitude,
    )
    require(selectionCoordinate == navigationCoordinate)
    return ApiResolvedDestination(
        sessionId = sessionId,
        revision = revision,
        provider = selection.provider,
        providerRef = selection.providerRef,
        formattedAddress = selection.formattedAddress,
        addressComponents = selection.addressComponents.map {
            ApiAddressComponent(it.longText, it.shortText, it.types)
        },
        normalizedAddress = ApiNormalizedAddress(
            street = selection.normalizedAddress.street,
            streetNumber = selection.normalizedAddress.streetNumber,
            locality = selection.normalizedAddress.locality,
            province = selection.normalizedAddress.province,
            region = selection.normalizedAddress.region,
            postalCode = selection.normalizedAddress.postalCode,
            country = selection.normalizedAddress.country,
        ),
        coordinate = selectionCoordinate,
        kind = selection.kind,
        attribution = selection.attribution,
        fieldSources = selection.fieldSources,
        navigationCoordinate = navigationCoordinate,
        navigationProviderRef = navigationTarget.providerRef,
        mapLabel = navigationTarget.mapLabel,
    )
}

private fun RouteResponseDto.toApiRoute(): ApiRoute {
    require(geometry.format == "polyline6") { "unsupported route geometry format" }
    require(distanceMeters > 0 && durationSeconds > 0) { "route cost must be positive" }
    require(geometry.encodedPolyline.isNotBlank()) { "route geometry must not be blank" }
    require(maneuvers.isNotEmpty()) { "route maneuvers must not be empty" }
    return ApiRoute(
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        encodedPolyline = geometry.encodedPolyline,
        maneuvers = maneuvers.map(ManeuverDto::toApiManeuver),
        provider = provider,
        navigation = navigation.toApiNavigationTiming(durationSeconds, refuelingStopCount = 0),
        speedLimits = speedLimits.toApiRouteSpeedLimits(),
        speedLimitSource = speedLimitSource.validatedSpeedLimitSource(),
        usesHighways = usesHighways,
    )
}

private fun ManeuverDto.toApiManeuver(): ApiManeuver {
    require(roundaboutExitCount == null || roundaboutExitCount >= 0) {
        "roundabout exit count must not be negative"
    }
    return ApiManeuver(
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
        sign = sign?.toApiManeuverSign(),
        roundaboutExitCount = roundaboutExitCount,
    )
}

private fun ManeuverSignDto.toApiManeuverSign() = ApiManeuverSign(
    exitNumberElements = exitNumberElements.map(ManeuverSignElementDto::toApiElement),
    exitBranchElements = exitBranchElements.map(ManeuverSignElementDto::toApiElement),
    exitTowardElements = exitTowardElements.map(ManeuverSignElementDto::toApiElement),
    exitNameElements = exitNameElements.map(ManeuverSignElementDto::toApiElement),
)

private fun ManeuverSignElementDto.toApiElement(): ApiManeuverSignElement {
    require(text.isNotBlank()) { "maneuver sign text must not be blank" }
    require(consecutiveCount == null || consecutiveCount >= 0) {
        "maneuver sign consecutive count must not be negative"
    }
    return ApiManeuverSignElement(
        text = text.trim(),
        consecutiveCount = consecutiveCount,
    )
}

private fun RankedCandidatesResponseDto.toApiRankedCandidates(): ApiRankedCandidates {
    require(stage == "ranking") { "unsupported candidate response stage" }
    require(costBasis.provider == "valhalla") { "unsupported routing provider" }
    require(candidates.size == rankingEvaluation.rankedCandidateCount) {
        "candidate count does not match ranking metrics"
    }
    return ApiRankedCandidates(
        departureAt = departureAt,
        maximumDetourMinutes = maximumDetourMinutes,
        baseRoute = baseRoute.toApiRoute(),
        candidates = candidates.map(RankedCandidateDto::toApiRankedCandidate),
    )
}

private fun PredictiveCandidatesResponseDto.toApiPredictiveCandidates(): ApiPredictiveCandidates {
    require(stage == "predictive_ranking") { "unsupported predictive response stage" }
    require(costBasis.provider == "valhalla") { "unsupported routing provider" }
    require(rangeBasis.remainingRouteOrigin == "request_origin") {
        "unsupported remaining-route origin"
    }
    require(rangeBasis.consumptionModel == "caller_estimated_remaining_range") {
        "unsupported predictive consumption model"
    }
    require(candidates.size == reachabilityEvaluation.rankedReachableCandidateCount) {
        "candidate count does not match reachability metrics"
    }
    require(candidates.size == rankingEvaluation.rankedCandidateCount) {
        "candidate count does not match ranking metrics"
    }
    require(
        suggestionState in setOf(
            "not_needed",
            "suggested",
            "gasoline_fallback",
            "mixed_fuel",
            "no_reachable_station",
            "no_eligible_station",
            "no_complete_itinerary",
            "search_incomplete",
        ),
    ) { "unsupported predictive suggestion state" }
    require(suggestionState != "suggested" || candidates.size == 1) {
        "suggested response must contain its selected first stop"
    }
    require(suggestionState == "suggested" || candidates.isEmpty()) {
        "non-suggestion response must not contain candidates"
    }
    require(
        suggestionState != "not_needed" || rangeBasis.destinationReachableWithReserve,
    ) { "not-needed response must prove destination reachability" }
    require((suggestionState == "suggested") == (itinerary != null)) {
        "only a suggested response may contain a complete itinerary"
    }
    require((suggestionState == "gasoline_fallback") == (gasolineFallback != null)) {
        "only a gasoline fallback response may contain gasoline metrics"
    }
    require((suggestionState == "mixed_fuel") == (mixedFuelPlan != null)) {
        "only a mixed-fuel response may contain a mixed-fuel plan"
    }
    val usableMeters = rangeBasis.usableRangeBeforeReserveKm * 1_000
    candidates.forEach { predictive ->
        require(predictive.candidate.distanceFromPreviousWaypointMeters <= usableMeters + 1.0) {
            "predictive candidate is unreachable before reserve"
        }
    }
    return ApiPredictiveCandidates(
        suggestionState = suggestionState,
        departureAt = departureAt,
        maximumDetourMinutes = maximumDetourMinutes,
        excludedMimitStationIds = excludedMimitStationIds,
        baseRoute = baseRoute.toApiRoute(),
        rangeBasis = ApiPredictiveRangeBasis(
            effectiveCngRangeKm = rangeBasis.effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = rangeBasis.estimatedRemainingCngRangeKm,
            reserveCngRangeKm = rangeBasis.reserveCngRangeKm,
            usableRangeBeforeReserveKm = rangeBasis.usableRangeBeforeReserveKm,
            remainingRouteDistanceKm = rangeBasis.remainingRouteDistanceKm,
            rangeShortfallToDestinationKm = rangeBasis.rangeShortfallToDestinationKm,
            destinationReachableWithReserve = rangeBasis.destinationReachableWithReserve,
            consumptionModel = rangeBasis.consumptionModel,
        ),
        candidates = candidates.map { predictive ->
            ApiPredictiveRankedCandidate(
                candidate = predictive.candidate.toApiRankedCandidate(),
                estimatedRemainingRangeAtArrivalKm = (
                    predictive.estimatedRemainingRangeAtArrivalKm
                ),
                reserveMarginAtArrivalKm = predictive.reserveMarginAtArrivalKm,
            )
        },
        itinerary = itinerary?.toApiPredictiveItinerary(),
        mixedFuelPlan = mixedFuelPlan?.toApiMixedFuelPlan(),
        gasolineFallback = gasolineFallback?.let {
            ApiGasolineFallback(
                estimatedRemainingGasolineRangeKm = it.estimatedRemainingGasolineRangeKm,
                reserveGasolineRangeKm = it.reserveGasolineRangeKm,
                usableGasolineRangeKm = it.usableGasolineRangeKm,
                cngRangeUsedBeforeSwitchKm = it.cngRangeUsedBeforeSwitchKm,
                requiredGasolineRangeKm = it.requiredGasolineRangeKm,
                gasolineMarginAtDestinationKm = it.gasolineMarginAtDestinationKm,
                strategy = it.strategy,
            )
        },
    )
}

private fun MixedFuelPlanDto.toApiMixedFuelPlan(): ApiMixedFuelPlan {
    require(refuelAssumption == "full_range_after_each_stop") { "unsupported mixed-fuel refuel assumption" }
    require(consumptionOrder == "primary_then_reserve") { "unsupported mixed-fuel consumption order" }
    require(distanceModel == "road_network") { "unsupported mixed-fuel distance model" }
    require(reserveFuelStopCount == stops.count { it.fuelType == reserveFuelType }) {
        "mixed-fuel stop count does not match its stops"
    }
    return ApiMixedFuelPlan(
        reserveFuelType = reserveFuelType,
        stops = stops.map { stop ->
            ApiMixedFuelStop(
                sequence = stop.sequence,
                fuelType = stop.fuelType,
                mimitStationId = stop.mimitStationId,
                name = stop.name,
                municipality = stop.municipality,
                province = stop.province,
                latitude = stop.location.latitude,
                longitude = stop.location.longitude,
                arrivalAt = stop.arrivalAt,
                leg = stop.leg.toApiMixedFuelLeg(),
                opening = stop.opening.toApiOpeningEvaluation(),
                phone = stop.phone,
                brand = stop.brand,
                operator = stop.operator,
                price = stop.price?.toApiCngPrice(),
                dwellTimeSeconds = stop.dwellTimeSeconds,
                insertionLegIndex = stop.insertionLegIndex,
            )
        },
        destinationLeg = destinationLeg.toApiMixedFuelLeg(),
        destinationEta = destinationEta,
        reserveFuelDistanceMeters = reserveFuelDistanceMeters,
        totalDistanceMeters = totalDistanceMeters,
        totalDurationSeconds = totalDurationSeconds,
        totalTripDurationSeconds = totalTripDurationSeconds,
    )
}

private fun MixedFuelLegDto.toApiMixedFuelLeg() = ApiMixedFuelLeg(
    distanceMeters, durationSeconds, reserveFuelDistanceMeters, primaryRangeAtDepartureKm,
    primaryRangeAtArrivalKm, reserveFuelRangeAtDepartureKm, reserveFuelRangeAtArrivalKm,
)

private fun PredictiveItineraryDto.toApiPredictiveItinerary(): ApiPredictiveItinerary =
    ApiPredictiveItinerary(
        stops = stops.map { stop ->
            ApiPredictiveItineraryStop(
                sequence = stop.sequence,
                stationId = stop.stationId,
                mimitStationId = stop.mimitStationId,
                name = stop.name,
                municipality = stop.municipality,
                province = stop.province,
                latitude = stop.location.latitude,
                longitude = stop.location.longitude,
                arrivalAt = stop.arrivalAt,
                legDistanceMeters = stop.legDistanceMeters,
                legDurationSeconds = stop.legDurationSeconds,
                availableRangeAtDepartureKm = stop.availableRangeAtDepartureKm,
                estimatedRemainingRangeAtArrivalKm = (
                    stop.estimatedRemainingRangeAtArrivalKm
                ),
                reserveMarginAtArrivalKm = stop.reserveMarginAtArrivalKm,
                opening = stop.opening.toApiOpeningEvaluation(),
                phone = stop.phone,
                brand = stop.brand,
                operator = stop.operator,
                osmMatchConfidence = stop.osmMatchConfidence,
                price = stop.price?.toApiCngPrice(),
                insertionLegIndex = stop.insertionLegIndex,
                dwellTimeSeconds = stop.dwellTimeSeconds,
            )
        },
        destinationLeg = ApiPredictiveDestinationLeg(
            distanceMeters = destinationLeg.distanceMeters,
            durationSeconds = destinationLeg.durationSeconds,
            availableRangeAtDepartureKm = destinationLeg.availableRangeAtDepartureKm,
            estimatedRemainingRangeAtArrivalKm = (
                destinationLeg.estimatedRemainingRangeAtArrivalKm
            ),
            reserveMarginAtArrivalKm = destinationLeg.reserveMarginAtArrivalKm,
            destinationEta = destinationLeg.destinationEta,
        ),
        totalDistanceMeters = totalDistanceMeters,
        totalDurationSeconds = totalDurationSeconds,
        totalRefuelingDwellSeconds = totalRefuelingDwellSeconds,
        totalTripDurationSeconds = totalTripDurationSeconds,
        refuelAssumption = refuelAssumption,
        distanceModel = distanceModel,
    )

private fun RankedCandidateDto.toApiRankedCandidate(): ApiRankedCandidate = ApiRankedCandidate(
    stationId = stationId,
    mimitStationId = mimitStationId,
    name = name,
    municipality = municipality,
    province = province,
    latitude = latitude,
    longitude = longitude,
    distanceFromPreviousWaypointMeters = distanceFromPreviousWaypointMeters,
    detourMinutes = detourMinutes,
    stationEta = stationEta,
    destinationEta = destinationEta,
    opening = opening.toApiOpeningEvaluation(),
    phone = phone,
    brand = brand,
    operator = operator,
    osmMatchConfidence = osmMatchConfidence,
    price = price?.toApiCngPrice(),
    ranking = ApiRankingBreakdown(
        rank = ranking.rank,
        totalScore = ranking.totalScore,
        detourScore = ranking.detourScore,
        openingScore = ranking.openingScore,
        priceScore = ranking.priceScore,
        priceFreshnessScore = ranking.priceFreshnessScore,
    ),
)

private fun OpeningEvaluationDto.toApiOpeningEvaluation(): ApiOpeningEvaluation =
    ApiOpeningEvaluation(
        state = state,
        validation = validation,
        openingHours = openingHours,
        source = source,
        sourceConfidence = sourceConfidence,
        evaluatedAt = evaluatedAt,
        timezone = timezone,
        nextChangeAt = nextChangeAt,
        warnings = warnings,
    )

internal fun CngPriceDto.toApiCngPrice(): ApiCngPrice = ApiCngPrice(
    unitPrice = unitPrice,
    currency = currency,
    unit = unit,
    serviceMode = serviceMode,
    observedAt = observedAt,
    ingestedAt = ingestedAt,
    sourceName = sourceName,
    ageSeconds = ageSeconds,
    freshnessState = freshnessState,
)

private fun RouteWithCngStopResponseDto.toApiRouteWithCngStop(): ApiRouteWithCngStop {
    require(provider == "valhalla") { "unsupported routing provider" }
    require(distanceMeters >= 0 && durationSeconds >= 0) { "negative route cost" }
    require(legs.size == 2) { "selected-stop route must contain exactly two legs" }
    require(legs.map(RouteLegDto::kind) == EXPECTED_LEG_KINDS) { "unexpected route leg order" }
    return ApiRouteWithCngStop(
        selectedStop = ApiSelectedCngStop(
            mimitStationId = selectedStop.mimitStationId,
            name = selectedStop.name,
            municipality = selectedStop.municipality,
            province = selectedStop.province,
            latitude = selectedStop.location.latitude,
            longitude = selectedStop.location.longitude,
            expectedArrivalAt = selectedStop.expectedArrivalAt,
            dwellTimeSeconds = selectedStop.dwellTimeSeconds,
        ),
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        legs = legs.map { leg ->
            require(leg.geometry.format == "polyline6") { "unsupported route geometry format" }
            require(leg.distanceMeters >= 0 && leg.durationSeconds >= 0) { "negative route cost" }
            ApiRouteLeg(
                kind = leg.kind,
                originLatitude = leg.origin.latitude,
                originLongitude = leg.origin.longitude,
                destinationLatitude = leg.destination.latitude,
                destinationLongitude = leg.destination.longitude,
                distanceMeters = leg.distanceMeters,
                durationSeconds = leg.durationSeconds,
                encodedPolyline = leg.geometry.encodedPolyline,
                maneuvers = leg.maneuvers.map(ManeuverDto::toApiManeuver),
                speedLimits = leg.speedLimits.toApiRouteSpeedLimits(),
                speedLimitSource = leg.speedLimitSource.validatedSpeedLimitSource(),
                usesHighways = leg.usesHighways,
            )
        },
        provider = provider,
        navigation = navigation.toApiNavigationTiming(durationSeconds, refuelingStopCount = 1),
        usesHighways = usesHighways,
    )
}

private fun RouteWithIntermediateStopResponseDto.toApiRouteWithIntermediateStop():
    ApiRouteWithIntermediateStop {
    require(provider == "valhalla") { "unsupported routing provider" }
    require(distanceMeters >= 0 && durationSeconds >= 0) { "negative route cost" }
    require(legs.size == 2) { "intermediate-stop route must contain exactly two legs" }
    require(
        legs.map(RouteLegDto::kind) == listOf(
            "origin_to_intermediate_stop",
            "intermediate_stop_to_destination",
        ),
    ) { "unexpected intermediate-stop leg order" }
    return ApiRouteWithIntermediateStop(
        intermediateStop = Coordinate(intermediateStop.latitude, intermediateStop.longitude),
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        legs = legs.map { leg ->
            require(leg.geometry.format == "polyline6") { "unsupported route geometry format" }
            require(leg.distanceMeters >= 0 && leg.durationSeconds >= 0) {
                "negative route cost"
            }
            ApiRouteLeg(
                kind = leg.kind,
                originLatitude = leg.origin.latitude,
                originLongitude = leg.origin.longitude,
                destinationLatitude = leg.destination.latitude,
                destinationLongitude = leg.destination.longitude,
                distanceMeters = leg.distanceMeters,
                durationSeconds = leg.durationSeconds,
                encodedPolyline = leg.geometry.encodedPolyline,
                maneuvers = leg.maneuvers.map(ManeuverDto::toApiManeuver),
                speedLimits = leg.speedLimits.toApiRouteSpeedLimits(),
                speedLimitSource = leg.speedLimitSource.validatedSpeedLimitSource(),
                usesHighways = leg.usesHighways,
            )
        },
        provider = provider,
        navigation = navigation.toApiNavigationTiming(durationSeconds, refuelingStopCount = 0),
        usesHighways = usesHighways,
    )
}

private fun RouteWithIntermediateStopsResponseDto.toApiRouteWithIntermediateStops():
    ApiRouteWithIntermediateStops {
    require(provider == "valhalla") { "unsupported routing provider" }
    require(intermediateStops.size in 1..8) { "invalid intermediate-stop count" }
    require(legs.size == intermediateStops.size + 1) {
        "intermediate-stop route leg count does not reconcile"
    }
    require(legs.map(RouteLegDto::sequence) == (1..legs.size).toList()) {
        "intermediate-stop route leg sequence is not contiguous"
    }
    require(distanceMeters >= 0 && durationSeconds >= 0) { "negative route cost" }
    return ApiRouteWithIntermediateStops(
        intermediateStops = intermediateStops.map { Coordinate(it.latitude, it.longitude) },
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        legs = legs.map { leg ->
            require(leg.geometry.format == "polyline6") { "unsupported route geometry format" }
            require(leg.distanceMeters >= 0 && leg.durationSeconds >= 0) {
                "negative route cost"
            }
            ApiRouteLeg(
                kind = leg.kind,
                originLatitude = leg.origin.latitude,
                originLongitude = leg.origin.longitude,
                destinationLatitude = leg.destination.latitude,
                destinationLongitude = leg.destination.longitude,
                distanceMeters = leg.distanceMeters,
                durationSeconds = leg.durationSeconds,
                encodedPolyline = leg.geometry.encodedPolyline,
                maneuvers = leg.maneuvers.map(ManeuverDto::toApiManeuver),
                speedLimits = leg.speedLimits.toApiRouteSpeedLimits(),
                speedLimitSource = leg.speedLimitSource.validatedSpeedLimitSource(),
                usesHighways = leg.usesHighways,
            )
        },
        provider = provider,
        navigation = navigation.toApiNavigationTiming(durationSeconds, refuelingStopCount = 0),
        usesHighways = usesHighways,
    )
}

private fun RouteWithCngItineraryResponseDto.toApiRouteWithCngItinerary():
    ApiRouteWithCngItinerary {
    require(provider == "valhalla") { "unsupported routing provider" }
    require(rangeValidation == "all_legs_preserve_reserve") {
        "itinerary route has not preserved the reserve"
    }
    require(selectedStops.isNotEmpty() && legs.size == selectedStops.size + 1) {
        "itinerary route stop and leg counts do not reconcile"
    }
    require(selectedStops.map(CngItineraryStopDto::sequence) == (1..selectedStops.size).toList()) {
        "itinerary stop sequence is not contiguous"
    }
    require(legs.map(CngItineraryRouteLegDto::sequence) == (1..legs.size).toList()) {
        "itinerary leg sequence is not contiguous"
    }
    return ApiRouteWithCngItinerary(
        selectedStops = selectedStops.map { stop ->
            ApiSelectedCngStop(
                mimitStationId = stop.mimitStationId,
                name = stop.name,
                municipality = stop.municipality,
                province = stop.province,
                latitude = stop.location.latitude,
                longitude = stop.location.longitude,
                expectedArrivalAt = stop.expectedArrivalAt,
                dwellTimeSeconds = stop.dwellTimeSeconds,
            )
        },
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        legs = legs.map { leg ->
            require(leg.geometry.format == "polyline6") {
                "unsupported route geometry format"
            }
            ApiCngItineraryRouteLeg(
                sequence = leg.sequence,
                kind = leg.kind,
                originLatitude = leg.origin.latitude,
                originLongitude = leg.origin.longitude,
                destinationLatitude = leg.destination.latitude,
                destinationLongitude = leg.destination.longitude,
                distanceMeters = leg.distanceMeters,
                durationSeconds = leg.durationSeconds,
                encodedPolyline = leg.geometry.encodedPolyline,
                maneuvers = leg.maneuvers.map(ManeuverDto::toApiManeuver),
                availableRangeAtDepartureKm = leg.availableRangeAtDepartureKm,
                estimatedRemainingRangeAtArrivalKm = (
                    leg.estimatedRemainingRangeAtArrivalKm
                ),
                reserveMarginAtArrivalKm = leg.reserveMarginAtArrivalKm,
                speedLimits = leg.speedLimits.toApiRouteSpeedLimits(),
                speedLimitSource = leg.speedLimitSource.validatedSpeedLimitSource(),
                usesHighways = leg.usesHighways,
            )
        },
        provider = provider,
        rangeValidation = rangeValidation,
        navigation = navigation.toApiNavigationTiming(
            durationSeconds,
            refuelingStopCount = selectedStops.size,
        ),
        usesHighways = usesHighways,
    )
}

private fun List<RouteSpeedLimitDto>.toApiRouteSpeedLimits(): List<ApiRouteSpeedLimit> =
    map { value ->
        require(value.beginShapeIndex >= 0 && value.endShapeIndex > value.beginShapeIndex) {
            "speed-limit shape indexes are invalid"
        }
        require(value.speedLimitKph in 1..250) { "speed limit is invalid" }
        ApiRouteSpeedLimit(
            beginShapeIndex = value.beginShapeIndex,
            endShapeIndex = value.endShapeIndex,
            speedLimitKph = value.speedLimitKph,
        )
    }.also { profile ->
        require(profile.zipWithNext().all { (first, second) ->
            second.beginShapeIndex >= first.endShapeIndex
        }) { "speed-limit profile is not ordered or contains overlaps" }
    }

private fun String?.validatedSpeedLimitSource(): String? {
    require(this == null || this == "valhalla_graph") { "unsupported speed-limit source" }
    return this
}

private fun NavigationTimingDto?.toApiNavigationTiming(
    fallbackDrivingDurationSeconds: Double,
    refuelingStopCount: Int,
): ApiNavigationTiming {
    if (this == null) {
        val dwellSeconds =
            refuelingStopCount * DEFAULT_CNG_REFUEL_DWELL_SECONDS.toDouble()
        return ApiNavigationTiming(
            routeId = "route_00000000000000000000000000000000",
            drivingDurationSeconds = fallbackDrivingDurationSeconds,
            remainingDrivingDurationSeconds = fallbackDrivingDurationSeconds,
            refuelingStopCount = refuelingStopCount,
            dwellSecondsPerRefuelingStop = DEFAULT_CNG_REFUEL_DWELL_SECONDS,
            totalRefuelingDwellSeconds = dwellSeconds,
            totalTripDurationSeconds = fallbackDrivingDurationSeconds + dwellSeconds,
            departureAt = null,
            drivingArrivalAt = null,
            tripArrivalAt = null,
        )
    }
    require(routeId.matches(Regex("^route_[0-9a-f]{32}$"))) { "invalid route identity" }
    require(
        drivingDurationSeconds >= 0 &&
            remainingDrivingDurationSeconds >= 0 &&
            refuelingStopCount >= 0 &&
            dwellSecondsPerRefuelingStop >= 0 &&
            totalRefuelingDwellSeconds >= 0 &&
            totalTripDurationSeconds >= drivingDurationSeconds,
    ) { "invalid navigation timing" }
    require(
        kotlin.math.abs(
            totalRefuelingDwellSeconds -
                refuelingStopCount * dwellSecondsPerRefuelingStop,
        ) <= 0.001,
    ) { "navigation dwell total does not reconcile" }
    require(
        kotlin.math.abs(
            totalTripDurationSeconds -
                drivingDurationSeconds - totalRefuelingDwellSeconds,
        ) <= 0.001,
    ) { "navigation trip duration does not reconcile" }
    return ApiNavigationTiming(
        routeId = routeId,
        drivingDurationSeconds = drivingDurationSeconds,
        remainingDrivingDurationSeconds = remainingDrivingDurationSeconds,
        refuelingStopCount = refuelingStopCount,
        dwellSecondsPerRefuelingStop = dwellSecondsPerRefuelingStop,
        totalRefuelingDwellSeconds = totalRefuelingDwellSeconds,
        totalTripDurationSeconds = totalTripDurationSeconds,
        departureAt = departureAt,
        drivingArrivalAt = drivingArrivalAt,
        tripArrivalAt = tripArrivalAt,
    )
}

private val EXPECTED_LEG_KINDS = listOf(
    "origin_to_cng_station",
    "cng_station_to_destination",
)
