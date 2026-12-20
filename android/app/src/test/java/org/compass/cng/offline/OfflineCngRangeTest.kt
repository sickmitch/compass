package org.compass.cng.offline

import java.time.OffsetDateTime
import kotlinx.coroutines.test.runTest
import org.compass.cng.domain.*
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.*
import org.compass.cng.navigation.distanceMeters
import org.compass.cng.ui.route.rankedStationsLimits
import org.junit.Assert.*
import org.junit.Test

/** Offline CNG stop search must honour the configured range, as the backend does. */
class OfflineCngRangeTest {
    private val origin = Coordinate(45.0, 11.0)
    private val destination = Coordinate(43.2, 11.0) // ~200 km due south
    private fun along(km: Double) = Coordinate(45.0 - km / 111.195, 11.0)

    private val departure = OffsetDateTime.parse("2026-12-20T10:00:00+01:00")
    private val station50 = station("50", along(50.0))
    private val station150 = station("150", along(150.0))

    private fun station(id: String, at: Coordinate) = OfflineFuelStation(
        id, "Stazione $id", null, at.latitude, at.longitude, setOf(FuelType.CNG), emptyList(), null,
    )

    private val router = object : OfflineRouter, OfflineFuelInventorySource {
        override val available = true
        override suspend fun route(points: List<Coordinate>, allowHighways: Boolean, direction: RouteOriginDirection?) =
            points.zipWithNext { from, to ->
                val meters = distanceMeters(from, to)
                val steps = (meters / 500).toInt().coerceAtLeast(1)
                val geometry = (0..steps).map { i ->
                    Coordinate(from.latitude + (to.latitude - from.latitude) * i / steps,
                        from.longitude + (to.longitude - from.longitude) * i / steps)
                }
                RoutePreview(from, to, meters, meters / 25, geometry, emptyList(), OFFLINE_PROVIDER)
            }

        override suspend fun inventory(fuel: FuelType, points: List<Coordinate>) = listOf(
            OfflineFuelInventory(1, departure.toString(), setOf(FuelType.CNG), listOf(station50, station150)),
        )
    }

    private val offlineOnly = BackendAvailability().apply { networkChanged(false) }
    private val remote = object : RoutingRepository {
        override suspend fun previewRoute(origin: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?): RoutePreview = error("offline")
        override suspend fun rankedCngStations(origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double, maximumDetourMinutes: Double, departureAt: OffsetDateTime): RankedCngStations = error("offline")
        override suspend fun routeWithCngStop(origin: Coordinate, destination: Coordinate, mimitStationId: String, originDirection: RouteOriginDirection?): RouteWithCngStop = error("offline")
        override suspend fun predictiveCngStations(origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double, estimatedRemainingCngRangeKm: Double, reserveCngRangeKm: Double, maximumDetourMinutes: Double, departureAt: OffsetDateTime, excludedMimitStationIds: Set<String>, estimatedRemainingGasolineRangeKm: Double?, reserveGasolineRangeKm: Double?, originDirection: RouteOriginDirection?): PredictiveCngSuggestion = error("offline")
        override suspend fun routeWithCngItinerary(origin: Coordinate, destination: Coordinate, mimitStationIds: List<String>, effectiveCngRangeKm: Double, estimatedRemainingCngRangeKm: Double, reserveCngRangeKm: Double, originDirection: RouteOriginDirection?): RouteWithCngItinerary = error("offline")
    }

    private suspend fun search(rangeKm: Double) = OfflinePlanningRepository(remote, router, offlineOnly)
        .rankedCngStations(origin, destination, rangeKm, 10.0, departure, true)

    @Test fun stationsBeyondRangeAreExcludedEvenWithinDetourLimit() = runTest {
        val result = search(100.0)
        assertEquals(listOf("50"), result.candidates.map { it.mimitStationId })
        assertTrue(result.candidates.all { it.distanceFromPreviousWaypointMeters <= 100_000.0 })
        assertEquals(100.0, result.effectiveCngRangeKm!!, 0.0)
    }

    @Test fun widerRangeKeepsBothStationsOrderedByDetour() = runTest {
        assertEquals(setOf("50", "150"), search(300.0).candidates.map { it.mimitStationId }.toSet())
    }

    @Test fun summaryShowsDetourAndRange() = runTest {
        assertEquals("Deviazione ≤ 10 min · Autonomia 100,0 km", rankedStationsLimits(search(100.0)))
        assertEquals("Deviazione ≤ 10 min", rankedStationsLimits(search(100.0).copy(effectiveCngRangeKm = null)))
    }
}
