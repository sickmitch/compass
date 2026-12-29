package org.compass.cng.data.repository

import java.time.OffsetDateTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.compass.cng.data.api.CompassApiClient
import org.compass.cng.data.search.PlaceSearchCache
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.model.CngRouteLegKind
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.OpeningState
import org.compass.cng.domain.model.PriceFreshness
import org.compass.cng.domain.model.PlaceKind
import org.compass.cng.domain.model.PlaceSearchResult
import org.compass.cng.domain.model.PlaceSearchResults
import org.compass.cng.domain.model.PlaceSearchSource
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.RoutingObjective
import org.compass.cng.testing.predictiveResponseFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HttpRoutingRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: HttpRoutingRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repository = HttpRoutingRepository(
            CompassApiClient(
                baseUrl = server.url("/").toString(),
                httpClient = OkHttpClient(),
                json = Json { ignoreUnknownKeys = false },
            ),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun nearestStationsFallBackToStraightLineListOnBackendsWithoutTheEndpoint() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""
            [{"mimit_station_id":"7","fuel_type":"cng","name":"Old","municipality":null,
              "location":{"latitude":45.41,"longitude":11.0,"source":"mimit"},"distance_meters":900,
              "price":null}]
        """.trimIndent()))

        val station = repository.nearestFuelStations(Coordinate(45.4, 11.0), true, 5).single()

        assertEquals("7", station.id)
        assertEquals(null, station.durationSeconds)
        assertEquals("/api/v1/fuel/stations/nearest", server.takeRequest().requestUrl?.encodedPath)
        val legacy = server.takeRequest().requestUrl!!
        assertEquals("/api/v1/fuel/stations", legacy.encodedPath)
        assertEquals("5", legacy.queryParameter("limit"))
        assertEquals("50000", legacy.queryParameter("radius_meters"))
    }

    @Test
    fun fallsBackToExactCachedSearchWhenLiveProviderIsUnavailable() = runTest {
        val cached = PlaceSearchResults(
            query = "Duomo di Milano",
            results = listOf(
                PlaceSearchResult(
                    "cached:duomo", "Duomo di Milano", "Piazza del Duomo, Milano",
                    Coordinate(45.4641, 9.1919), PlaceKind.POI, "place_of_worship",
                    "Duomo di Milano", "nominatim",
                ),
            ),
            source = PlaceSearchSource.CACHE,
            cachedAtEpochMillis = 1234,
        )
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"down"}"""))
        val cachedRepository = HttpRoutingRepository(
            CompassApiClient(
                baseUrl = server.url("/").toString(),
                httpClient = OkHttpClient(),
                json = Json { ignoreUnknownKeys = false },
            ),
            placeSearchCache = object : PlaceSearchCache {
                override fun get(query: String) = if (query == cached.query) cached else null
                override fun put(results: PlaceSearchResults) = Unit
            },
        )

        val result = cachedRepository.searchPlaces("Duomo di Milano")

        assertEquals(PlaceSearchSource.CACHE, result.source)
        assertEquals("cached:duomo", result.results.single().id)
    }

    @Test
    fun doesNotPersistProviderResultsMarkedNonCacheable() = runTest {
        var cacheWrites = 0
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "query":"Via Roma 1, Milano",
                      "cacheable":false,
                      "results":[{
                        "result_id":"nominatim:1",
                        "display_name":"Via Roma 1, Milano",
                        "address":"Via Roma 1, Milano",
                        "location":{"latitude":45.46,"longitude":9.19},
                        "kind":"address",
                        "category":"house",
                        "poi_name":null,
                        "provider":"nominatim",
                        "provider_place_id":"node:1"
                      }]
                    }
                    """.trimIndent(),
                ),
        )
        val repository = HttpRoutingRepository(
            CompassApiClient(
                baseUrl = server.url("/").toString(),
                httpClient = OkHttpClient(),
                json = Json { ignoreUnknownKeys = false },
            ),
            placeSearchCache = object : PlaceSearchCache {
                override fun get(query: String): PlaceSearchResults? = null
                override fun put(results: PlaceSearchResults) {
                    cacheWrites += 1
                }
            },
        )

        val result = repository.searchPlaces("Via Roma 1, Milano")

        assertTrue(!result.cacheable)
        assertEquals(0, cacheWrites)
    }

    @Test
    fun addressSearchDistinguishesAuthorizationQuotaAndProviderFailures() = runTest {
        for ((status, expected) in listOf(
            401 to RoutePreviewFailure.AUTHENTICATION,
            403 to RoutePreviewFailure.FORBIDDEN,
            429 to RoutePreviewFailure.RATE_LIMITED,
            503 to RoutePreviewFailure.SERVER,
        )) {
            server.enqueue(MockResponse().setResponseCode(status))
            val failure = runCatching { repository.searchPlaces("Via Roma") }.exceptionOrNull()
            assertEquals(expected, (failure as RoutePreviewException).failure)
        }
    }

    @Test
    fun mapsInvalidApiCredentialsToAuthenticationFailure() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"code":"invalid_credentials","message":"credentials required"}""",
                ),
        )

        val error = runCatching {
            repository.previewRoute(MILAN, BOLOGNA)
        }.exceptionOrNull()

        assertTrue(error is RoutePreviewException)
        assertEquals(
            RoutePreviewFailure.AUTHENTICATION,
            (error as RoutePreviewException).failure,
        )
    }

    @Test
    fun mapsRankedCandidatesIntoDomainWithoutLosingExplainability() = runTest {
        enqueue("ranked-candidates-response.json")

        val result = repository.rankedCngStations(
            origin = MILAN,
            destination = BOLOGNA,
            effectiveCngRangeKm = 300.0,
            maximumDetourMinutes = 10.0,
            departureAt = OffsetDateTime.parse("2026-08-30T10:00:00+02:00"),
        )

        val station = result.candidates.single()
        assertEquals("43690", station.mimitStationId)
        assertEquals(OpeningState.OPEN, station.opening.state)
        assertEquals("24/7", station.opening.openingHours)
        assertEquals(PriceFreshness.FRESH, station.price?.freshness)
        assertEquals(1.599, station.price?.unitPrice ?: 0.0, 0.0)
        assertEquals(23_106.0, station.distanceFromPreviousWaypointMeters, 0.0)
        assertEquals(1, station.ranking.rank)
        assertTrue(result.baseRoute.geometry.size >= 2)
        assertEquals(
            "A1",
            result.baseRoute.maneuvers.single().sign?.exitBranchElements?.single()?.text,
        )
        assertEquals(2, result.baseRoute.maneuvers.single().roundaboutExitCount)
    }

    @Test
    fun mapsSelectedStopToTwoOrderedDomainLegsAndCombinedPreview() = runTest {
        enqueue("route-with-cng-stop-response.json")

        val result = repository.routeWithCngStop(
            origin = MILAN,
            destination = BOLOGNA,
            mimitStationId = "43690",
        )

        assertEquals("43690", result.selectedStop.mimitStationId)
        assertEquals(
            listOf(
                CngRouteLegKind.ORIGIN_TO_CNG_STATION,
                CngRouteLegKind.CNG_STATION_TO_DESTINATION,
            ),
            result.legs.map { it.kind },
        )
        assertEquals(2, result.asRoutePreview().maneuvers.size)
        assertEquals(MILAN, result.asRoutePreview().origin)
        assertEquals(BOLOGNA, result.asRoutePreview().destination)
    }

    @Test
    fun mapsPredictiveReachabilityWithoutLosingReserveMargins() = runTest {
        enqueueBody(predictiveResponseFixture(resource("ranked-candidates-response.json")))

        val result = repository.predictiveCngStations(
            origin = MILAN,
            destination = BOLOGNA,
            effectiveCngRangeKm = 300.0,
            estimatedRemainingCngRangeKm = 120.0,
            reserveCngRangeKm = 30.0,
            maximumDetourMinutes = 10.0,
            departureAt = OffsetDateTime.parse("2026-08-30T10:00:00+02:00"),
        )

        assertEquals(PredictiveSuggestionState.SUGGESTED, result.state)
        assertEquals(90.0, result.rangeBasis.usableRangeBeforeReserveKm, 0.0)
        assertEquals("caller_estimated_remaining_range", result.rangeBasis.consumptionModel)
        assertEquals("43690", result.candidates.single().station.mimitStationId)
        assertEquals(96.894, result.candidates.single().estimatedRemainingRangeAtArrivalKm, 0.0)
        assertEquals(66.894, result.candidates.single().reserveMarginAtArrivalKm, 0.0)
        assertEquals("43690", result.itinerary?.stops?.single()?.station?.mimitStationId)
        assertEquals(82.176, result.itinerary?.destinationLeg?.reserveMarginAtArrivalKm ?: 0.0, 0.0)
    }

    @Test
    fun mapsMultiStopRouteAndPreservesEveryRangeMargin() = runTest {
        enqueue("route-with-cng-itinerary-response.json")

        val result = repository.routeWithCngItinerary(
            origin = MILAN,
            destination = BOLOGNA,
            mimitStationIds = listOf("43690", "3473", "3618"),
            effectiveCngRangeKm = 100.0,
            estimatedRemainingCngRangeKm = 65.0,
            reserveCngRangeKm = 30.0,
        )

        assertEquals(listOf("43690", "3473", "3618"), result.selectedStops.map { it.mimitStationId })
        assertEquals(
            listOf(
                CngRouteLegKind.ORIGIN_TO_CNG_STATION,
                CngRouteLegKind.CNG_STATION_TO_CNG_STATION,
                CngRouteLegKind.CNG_STATION_TO_CNG_STATION,
                CngRouteLegKind.CNG_STATION_TO_DESTINATION,
            ),
            result.legs.map { it.kind },
        )
        assertEquals(listOf(15.0, 10.0, 10.0, 0.0), result.legs.map { it.reserveMarginAtArrivalKm })
        assertEquals(210_000.0, result.asRoutePreview().distanceMeters, 0.0)
    }

    @Test
    fun rejectsZeroPredictiveRemainingRangeBeforeNetworkRequest() = runTest {
        val error = runCatching {
            repository.predictiveCngStations(
                origin = MILAN,
                destination = BOLOGNA,
                effectiveCngRangeKm = 300.0,
                estimatedRemainingCngRangeKm = 0.0,
                reserveCngRangeKm = 0.0,
                maximumDetourMinutes = 10.0,
                departureAt = OffsetDateTime.parse("2026-08-30T10:00:00+02:00"),
            )
        }.exceptionOrNull()

        assertTrue(error is RoutePreviewException)
        assertEquals(RoutePreviewFailure.INVALID_RESPONSE, (error as RoutePreviewException).failure)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun rejectsSelectedStopTotalsOutsideValhallaSourcePrecision() = runTest {
        val body = resource("route-with-cng-stop-response.json")
            .replace("\"distance_meters\": 210931.0", "\"distance_meters\": 210933.0")
        enqueueBody(body)

        val error = runCatching {
            repository.routeWithCngStop(
                origin = MILAN,
                destination = BOLOGNA,
                mimitStationId = "43690",
            )
        }.exceptionOrNull()

        assertTrue(error is RoutePreviewException)
        assertEquals(RoutePreviewFailure.INVALID_RESPONSE, (error as RoutePreviewException).failure)
    }

    @Test
    fun olderBackendsRouteByTimeInsteadOfFailingOnTheObjective() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(422)
                .setBody("""{"code":"invalid_request","message":"The request payload is invalid."}"""),
        )
        enqueue("route-with-cng-stop-response.json")

        val result = withContext(RoutingObjective(RouteObjective.CONSUMPTION)) {
            repository.routeWithCngStop(MILAN, BOLOGNA, "43690")
        }

        assertEquals(RouteObjective.TIME, result.asRoutePreview().objective)
        assertTrue(server.takeRequest().body.readUtf8().contains("\"optimize_for\":\"consumption\""))
        assertTrue(!server.takeRequest().body.readUtf8().contains("optimize_for"))
    }

    private fun enqueue(resourceName: String) {
        enqueueBody(resource(resourceName))
    }

    private fun enqueueBody(body: String) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
    }

    private fun resource(resourceName: String): String =
        requireNotNull(javaClass.classLoader?.getResource(resourceName)).readText()

    private companion object {
        val MILAN = Coordinate(45.4642, 9.19)
        val BOLOGNA = Coordinate(44.4949, 11.3426)
    }
}
