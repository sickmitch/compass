package org.compass.cng.offline

import java.time.OffsetDateTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.fuel.RoutingFuel
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.OpeningState
import org.compass.cng.domain.model.PriceFreshness
import org.compass.cng.testing.StraightRoadRepository
import org.compass.cng.testing.StraightRoadRepository.Companion.at
import org.junit.Assert.*
import org.junit.Test

class OfflineLiquidFuelSearchTest {
    private val departure = OffsetDateTime.parse("2026-12-26T10:00:00+01:00")
    private fun station(id: Int, km: Double, vararg fuels: FuelType, east: Double = 0.0) = OfflineFuelStation(
        "$id", "S$id", null, at(km).latitude, 9.0 + east, fuels.toSet(),
        fuels.map { OfflineFuelPrice(it, 1.7, "2026-12-25T08:00:00Z", "self") }, "24/7",
    )

    private inner class Areas(private val stations: List<OfflineFuelStation>) : OfflineRouter, OfflineFuelInventorySource {
        override val available = true
        override suspend fun route(points: List<Coordinate>, allowHighways: Boolean, direction: RouteOriginDirection?) =
            points.zipWithNext { from, to ->
                val leg = StraightRoadRepository.leg(from, to)
                leg.copy(geometry = (0..400).map { i ->
                    Coordinate(from.latitude + (to.latitude - from.latitude) * i / 400,
                        from.longitude + (to.longitude - from.longitude) * i / 400)
                }, durationSeconds = leg.durationSeconds.coerceAtLeast(1.0))
            }
        override suspend fun inventory(fuel: FuelType, points: List<Coordinate>) =
            if (stations.none { fuel in it.fuels }) emptyList() else listOf(
                OfflineFuelInventory(1, departure.toString(), setOf(FuelType.GASOLINE, FuelType.DIESEL), stations))
    }

    private fun repository(stations: List<OfflineFuelStation>) = OfflinePlanningRepository(
        StraightRoadRepository(), Areas(stations), BackendAvailability().apply { networkChanged(false) })

    private suspend fun search(fuel: FuelType, rangeKm: Double?, stations: List<OfflineFuelStation>) =
        withContext(RoutingFuel(fuel)) {
            repository(stations).rankedCngStationsAlongItinerary(at(0), at(400), emptyList(), rangeKm, 10.0, departure, true)
        }

    @Test fun commonFuelsAreOfferedAlongTheWholeRoute() = runTest {
        // Twenty stations on the road in the first 20 km, then one every 50 km slightly off it.
        val stations = (1..20).map { station(it, it.toDouble(), FuelType.DIESEL) } +
            (1..7).map { station(100 + it, it * 50.0, FuelType.DIESEL, east = 0.01) }
        val found = search(FuelType.DIESEL, null, stations)
        assertNull(found.effectiveCngRangeKm)
        assertEquals(8, found.candidates.size)
        assertTrue(found.candidates.map { it.mimitStationId }.containsAll((101..107).map(Int::toString)))
    }

    @Test fun aKnownRangeStillExcludesStationsBeyondIt() = runTest {
        val stations = listOf(50, 150, 300).map { station(it, it.toDouble(), FuelType.GASOLINE) }
        assertEquals(setOf("50", "150"),
            search(FuelType.GASOLINE, 200.0, stations).candidates.map { it.mimitStationId }.toSet())
    }

    @Test fun gasolineAndDieselAreNeverExchangedAndDataAreNotCurrent() = runTest {
        val stations = listOf(station(1, 100.0, FuelType.GASOLINE), station(2, 200.0, FuelType.DIESEL))
        val gasoline = search(FuelType.GASOLINE, null, stations).candidates.single()
        assertEquals("1", gasoline.mimitStationId)
        assertEquals(PriceFreshness.STALE, gasoline.price?.freshness)
        assertEquals(OpeningState.UNKNOWN, gasoline.opening.state)
        assertEquals("2", search(FuelType.DIESEL, null, stations).candidates.single().mimitStationId)
        val nearest = withContext(RoutingFuel(FuelType.DIESEL)) {
            repository(stations).nearestFuelStations(at(195), true, 5)
        }.single()
        assertEquals("2", nearest.id)
        assertNull(nearest.price)
    }

    @Test fun areasWithoutTheDataAskForAnUpdate() = runTest {
        val gasOnly = listOf(station(1, 100.0, FuelType.CNG))
        val error = runCatching { search(FuelType.DIESEL, null, gasOnly) }.exceptionOrNull()
        assertEquals(RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED, (error as RoutePreviewException).failure)
    }

    @Test fun bandsFillFromTheirSecondChoiceWhenOthersAreEmpty() {
        fun match(id: Int, km: Double, off: Double) =
            OfflineStationMatch(station(id, km, FuelType.DIESEL), departure.toString(), 0, off, km * 1_000)
        val matches = listOf(match(1, 0.0, 5.0), match(2, 1.0, 1.0), match(3, 2.0, 3.0), match(4, 100.0, 900.0))
        assertEquals(listOf("2", "4", "3"), spreadAlongRoute(matches, bands = 8, count = 3).map { it.station.id })
        assertEquals(listOf("2", "3", "1"), nearestToRoute(matches, 3).map { it.station.id })
        assertTrue(spreadAlongRoute(emptyList(), 8, 8).isEmpty())
    }
}
