package org.compass.cng.data.repository

import java.time.OffsetDateTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.compass.cng.data.api.CompassApiClient
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.fuel.RoutingFuel
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.ReserveFuelRequest
import org.compass.cng.domain.model.plannedFuelStops
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** `mixed-fuel-response.json` is a backend 0.9.0 answer for a synthetic trip; only its base route is replaced. */
class MixedFuelRepositoryTest {
    private val server = MockWebServer()
    private val json = Json { ignoreUnknownKeys = false }
    private val response = requireNotNull(javaClass.classLoader!!.getResource("mixed-fuel-response.json")).readText()
    private val diesel = ReserveFuelRequest(FuelType.DIESEL, 0.0, 30.0, 280.0)
    private lateinit var repository: HttpRoutingRepository

    @Before
    fun setUp() {
        server.start()
        repository = HttpRoutingRepository(
            CompassApiClient(baseUrl = server.url("/").toString(), httpClient = OkHttpClient(), json = json),
        )
    }

    @After
    fun tearDown() = server.shutdown()

    private fun enqueue(body: String) {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body))
    }

    private fun sentBody(): JsonObject = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

    private suspend fun plan(
        reserveFuel: ReserveFuelRequest = diesel,
        stops: List<Coordinate> = emptyList(),
        gasKm: Double = 150.0,
    ): PredictiveCngSuggestion = withContext(RoutingFuel(FuelType.CNG)) {
        repository.planWithReserveFuel(
            Coordinate(45.0, 9.0), Coordinate(40.5, 9.0), stops, 230.0, gasKm, 30.0, reserveFuel, 10.0,
            OffsetDateTime.parse("2026-08-31T10:00:00+02:00"),
        )
    }

    @Test
    fun mapsTheBackendProposal() = runTest {
        enqueue(response)
        val suggestion = plan()
        assertEquals(PredictiveSuggestionState.MIXED_FUEL, suggestion.state)
        assertNull(suggestion.itinerary)
        val mixed = requireNotNull(suggestion.mixedFuelPlan)
        assertEquals(listOf(FuelType.CNG, FuelType.DIESEL), mixed.stops.map { it.fuelType })
        assertEquals(200_377.86, mixed.reserveFuelDistanceMeters, 0.01)
        assertEquals(79.62, mixed.destinationLeg.reserveFuelRangeAtArrivalKm, 0.01)
        assertEquals(listOf("1" to FuelType.CNG, "9" to FuelType.DIESEL),
            suggestion.plannedFuelStops(FuelType.CNG).map { it.stop.mimitStationId to it.stop.fuelType })

        val sent = sentBody().getValue("mixed_fuel").jsonObject
        assertEquals("diesel", sent.getValue("fuel_type").jsonPrimitive.content)
        assertEquals("0.0", sent.getValue("estimated_remaining_range_km").jsonPrimitive.content)
        assertEquals("280.0", sent.getValue("full_range_km").jsonPrimitive.content)
        assertTrue(sent.getValue("refuel_intermediate_stop_indexes").jsonArray.isEmpty())
    }

    @Test
    fun refuelIndexesFollowTheCollapsedStops() = runTest {
        enqueue(response)
        val a = Coordinate(44.5, 9.0)
        val b = Coordinate(44.0, 9.0)
        plan(diesel.copy(refuelStopIndexes = setOf(2)), listOf(a, a, b))
        val body = sentBody()
        assertEquals(2, body.getValue("intermediate_stops").jsonArray.size)
        assertEquals(listOf(1), body.getValue("mixed_fuel").jsonObject
            .getValue("refuel_intermediate_stop_indexes").jsonArray.map { it.jsonPrimitive.int })
        assertEquals(1, listOf(a, a, b).stopIndexAfterCollapse(2))
        assertEquals(0, listOf(a, a, b).stopIndexAfterCollapse(1))
    }

    @Test
    fun aTripWithoutUsableGasIsSentAndAnsweredWithTheReserveFuel() = runTest {
        enqueue(response.replace("\"estimated_remaining_cng_range_km\": 150.0", "\"estimated_remaining_cng_range_km\": 30.0")
            .replace("\"usable_range_before_reserve_km\": 120.0", "\"usable_range_before_reserve_km\": 0.0"))
        assertEquals(PredictiveSuggestionState.MIXED_FUEL, plan(gasKm = 30.0).state)
    }

    @Test
    fun theOrdinaryRequestNeverMentionsMixedFuel() = runTest {
        enqueue(response)
        val error = runCatching {
            repository.predictiveCngStations(Coordinate(45.0, 9.0), Coordinate(40.5, 9.0), 230.0, 150.0, 30.0,
                10.0, OffsetDateTime.parse("2026-08-31T10:00:00+02:00"))
        }.exceptionOrNull()
        assertFalse("mixed_fuel" in sentBody())
        // A plan nobody asked for is not shown.
        assertEquals(RoutePreviewFailure.INVALID_RESPONSE, (error as RoutePreviewException).failure)
    }

    @Test
    fun rejectsAPlanForAnotherReserveFuel() = runTest {
        enqueue(response)
        val error = runCatching { plan(diesel.copy(fuelType = FuelType.GASOLINE)) }.exceptionOrNull()
        assertEquals(RoutePreviewFailure.INVALID_RESPONSE, (error as RoutePreviewException).failure)
    }
}
