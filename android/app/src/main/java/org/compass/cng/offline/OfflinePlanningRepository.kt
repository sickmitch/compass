package org.compass.cng.offline

import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.compass.cng.domain.fuel.routingFuel
import org.compass.cng.navigation.distanceMeters
import kotlinx.coroutines.withTimeoutOrNull
import org.compass.cng.domain.*
import org.compass.cng.domain.model.*

/** Online-first routing with regional graph and manual fuel-stop fallback. */
class OfflinePlanningRepository(
    private val remote: RoutingRepository,
    private val offline: OfflineRouter,
    private val availability: BackendAvailability,
    private val log: (String) -> Unit = {},
) : RoutingRepository by remote {
    override suspend fun previewRoute(origin: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?): RoutePreview =
        previewRoute(origin, destination, originDirection, true, RouteTravelMode.DRIVING)

    override suspend fun previewRoute(origin: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?, allowHighways: Boolean): RoutePreview =
        previewRoute(origin, destination, originDirection, allowHighways, RouteTravelMode.DRIVING)

    override suspend fun previewRoute(origin: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?, allowHighways: Boolean, travelMode: RouteTravelMode): RoutePreview =
        route(travelMode, online = { remote.previewRoute(origin, destination, originDirection, allowHighways, travelMode) }) {
            val legs = local(listOf(origin, destination), allowHighways, originDirection)
            legs.single()
        }

    override suspend fun routeWithIntermediateStop(origin: Coordinate, intermediateStop: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?): RouteWithIntermediateStop =
        routeWithIntermediateStop(origin, intermediateStop, destination, originDirection, true, RouteTravelMode.DRIVING)

    override suspend fun routeWithIntermediateStop(origin: Coordinate, intermediateStop: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?, allowHighways: Boolean): RouteWithIntermediateStop =
        routeWithIntermediateStop(origin, intermediateStop, destination, originDirection, allowHighways, RouteTravelMode.DRIVING)

    override suspend fun routeWithIntermediateStop(origin: Coordinate, intermediateStop: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?, allowHighways: Boolean, travelMode: RouteTravelMode): RouteWithIntermediateStop =
        route(travelMode, online = { remote.routeWithIntermediateStop(origin, intermediateStop, destination, originDirection, allowHighways, travelMode) }) {
            val legs = local(listOf(origin, intermediateStop, destination), allowHighways, originDirection)
            val duration = legs.sumOf { it.durationSeconds }
            val timing = NavigationTiming.legacy(duration).copy(routeId = legs.first().navigation.routeId)
            RouteWithIntermediateStop(intermediateStop, legs.sumOf { it.distanceMeters },
                duration, legs, OFFLINE_PROVIDER, timing)
        }

    override suspend fun routeWithIntermediateStops(origin: Coordinate, intermediateStops: List<Coordinate>, destination: Coordinate, originDirection: RouteOriginDirection?): RouteWithIntermediateStops =
        routeWithIntermediateStops(origin, intermediateStops, destination, originDirection, true, RouteTravelMode.DRIVING)

    override suspend fun routeWithIntermediateStops(origin: Coordinate, intermediateStops: List<Coordinate>, destination: Coordinate, originDirection: RouteOriginDirection?, allowHighways: Boolean): RouteWithIntermediateStops =
        routeWithIntermediateStops(origin, intermediateStops, destination, originDirection, allowHighways, RouteTravelMode.DRIVING)

    override suspend fun routeWithIntermediateStops(origin: Coordinate, intermediateStops: List<Coordinate>, destination: Coordinate, originDirection: RouteOriginDirection?, allowHighways: Boolean, travelMode: RouteTravelMode): RouteWithIntermediateStops =
        route(travelMode, online = {
            val distinct = intermediateStops.withoutRepeatedPoints()
            val routed = remote.routeWithIntermediateStops(origin, distinct, destination, originDirection, allowHighways, travelMode)
            if (distinct.size == intermediateStops.size) routed else routed.copy(
                stops = intermediateStops,
                legs = restoreRepeatedPoints(listOf(origin) + intermediateStops + destination, routed.legs),
            )
        }) {
            val legs = local(listOf(origin) + intermediateStops + destination, allowHighways, originDirection)
            val duration = legs.sumOf { it.durationSeconds }
            val timing = NavigationTiming.legacy(duration).copy(routeId = legs.first().navigation.routeId)
            RouteWithIntermediateStops(intermediateStops, legs.sumOf { it.distanceMeters },
                duration, legs, OFFLINE_PROVIDER, timing)
        }

    override suspend fun nearestFuelStations(position: Coordinate, allowHighways: Boolean, count: Int): List<NearbyFuelStation> =
        route(RouteTravelMode.DRIVING, online = { remote.nearestFuelStations(position, allowHighways, count) }) {
            val inventory = requireInventory(listOf(position))
            val product = routingFuel()
            withContext(Dispatchers.Default) {
                inventory.sortedByDescending { OffsetDateTime.parse(it.generatedAt) }.asSequence()
                    .flatMap { snapshot -> snapshot.stations.asSequence() }
                    .filter { product in it.fuels }.distinctBy { it.id }
                    // Package prices are snapshots, never live: offline results carry none.
                    .map { station ->
                        NearbyFuelStation(station.id, station.name, station.municipality, station.coordinate,
                            distanceMeters(position, station.coordinate), price = null)
                    }.filter { it.distanceMeters <= NEAREST_FUEL_STATION_RADIUS_METERS }
                    .sortedWith(compareBy<NearbyFuelStation> { it.distanceMeters }.thenBy { it.id })
                    .take(count).toList()
            }
        }

    override suspend fun rankedCngStations(
        origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double,
        maximumDetourMinutes: Double, departureAt: OffsetDateTime,
    ): RankedCngStations = rankedCngStations(
        origin, destination, effectiveCngRangeKm, maximumDetourMinutes, departureAt, true,
    )

    override suspend fun rankedCngStations(
        origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double,
        maximumDetourMinutes: Double, departureAt: OffsetDateTime, allowHighways: Boolean,
    ): RankedCngStations = rankedCngStationsAlongItinerary(
        origin, destination, emptyList(), effectiveCngRangeKm, maximumDetourMinutes, departureAt, allowHighways,
    )

    override suspend fun rankedCngStationsAlongItinerary(
        origin: Coordinate, destination: Coordinate, intermediateStops: List<Coordinate>,
        effectiveCngRangeKm: Double?, maximumDetourMinutes: Double, departureAt: OffsetDateTime,
        allowHighways: Boolean,
    ): RankedCngStations = route(RouteTravelMode.DRIVING, shortenOnlineTimeout = false, online = {
        remote.rankedCngStationsAlongItinerary(origin, destination, intermediateStops.withoutRepeatedPoints(),
            effectiveCngRangeKm, maximumDetourMinutes, departureAt, allowHighways)
    }) {
        val stops = intermediateStops.withoutRepeatedPoints()
        val points = listOf(origin) + stops + destination
        val inventory = requireInventory(points)
        val product = routingFuel()
        val legs = local(points, allowHighways, null)
        val base = if (stops.isEmpty()) legs.single() else RouteWithIntermediateStops(stops, legs.sumOf { it.distanceMeters },
            legs.sumOf { it.durationSeconds }, legs, OFFLINE_PROVIDER,
            NavigationTiming.legacy(legs.sumOf { it.durationSeconds })).asRoutePreview()
        // A gas search always states its range. The range for another fuel can be unknown: then no
        // station is excluded as unreachable, and the caller does not claim that it can be reached.
        if (product.isGas && effectiveCngRangeKm == null) throw RoutePreviewException(RoutePreviewFailure.NETWORK)
        val radius = ((effectiveCngRangeKm ?: Double.MAX_VALUE) * 200)
            .coerceIn(1_000.0, if (product.isGas) 40_000.0 else LIQUID_CORRIDOR_METERS)
        // Like the backend, a stop must be reachable by road from the previous waypoint within range.
        val reachableMeters = effectiveCngRangeKm?.times(1_000)
        val stations = withContext(Dispatchers.Default) {
            val matches = stationsAlongRoute(inventory.sortedByDescending { OffsetDateTime.parse(it.generatedAt) },
                product, legs, radius, reachableMeters)
            if (product.isGas) nearestToRoute(matches, MAX_CANDIDATES)
            else spreadAlongRoute(matches, bands = MAX_CANDIDATES, count = 2 * MAX_CANDIDATES)
        }
        val candidates = mutableListOf<RankedCngStation>()
        val completed = withTimeoutOrNull(120_000) {
            for (match in stations) {
                if (candidates.size == MAX_CANDIDATES) break
                val station = match.station
                val leg = legs[match.leg]
                val detour = try {
                    local(listOf(leg.origin, station.coordinate, leg.destination), allowHighways, null)
                } catch (error: RoutePreviewException) {
                    if (error.failure == RoutePreviewFailure.NO_ROUTE) continue else throw error
                }
                if (reachableMeters != null && detour.first().distanceMeters > reachableMeters) continue
                val extra = (detour.sumOf { it.durationSeconds } - leg.durationSeconds).coerceAtLeast(0.0) / 60
                if (extra > maximumDetourMinutes) continue
                val at = departureAt.plusSeconds((legs.take(match.leg).sumOf { it.durationSeconds } +
                    detour.first().durationSeconds).toLong())
                val opening = OpeningAtEta(OpeningState.UNKNOWN, OpeningValidation.MISSING,
                    station.openingHours, null, null, at, "Europe/Rome", null, emptyList())
                candidates += RankedCngStation(
                    station.id.toLongOrNull() ?: 0L, station.id, station.name, station.municipality, null,
                    station.coordinate, detour.first().distanceMeters, extra, at,
                    departureAt.plusSeconds((base.durationSeconds + extra * 60).toLong()), opening,
                    station.phone, station.brand, station.operator, null,
                    station.price(product, OffsetDateTime.parse(match.generatedAt)),
                    RankingBreakdown(0, 0.0, 0.0, 0.0, 0.0, 0.0),
                )
            }
            true
        }
        if (completed == null && candidates.isEmpty()) throw RoutePreviewException(RoutePreviewFailure.SERVER)
        RankedCngStations(departureAt, maximumDetourMinutes, base, candidates.sortedWith(
            compareBy<RankedCngStation> { it.detourMinutes }.thenBy { it.price?.unitPrice ?: Double.MAX_VALUE }
                .thenBy { it.mimitStationId },
        ).mapIndexed { index, item -> item.copy(ranking = item.ranking.copy(rank = index + 1)) },
            effectiveCngRangeKm)
    }

    override suspend fun routeWithCngStop(
        origin: Coordinate, destination: Coordinate, mimitStationId: String,
        originDirection: RouteOriginDirection?,
    ): RouteWithCngStop = routeWithCngStop(origin, destination, mimitStationId, originDirection, true)

    override suspend fun routeWithCngStop(
        origin: Coordinate, destination: Coordinate, mimitStationId: String,
        originDirection: RouteOriginDirection?, allowHighways: Boolean,
    ): RouteWithCngStop = route(RouteTravelMode.DRIVING, shortenOnlineTimeout = false, online = {
        remote.routeWithCngStop(origin, destination, mimitStationId, originDirection, allowHighways)
    }) {
        val product = routingFuel()
        val snapshot = requireInventory(listOf(origin, destination))
            .sortedByDescending { OffsetDateTime.parse(it.generatedAt) }
            .firstOrNull { data -> data.stations.any { it.id == mimitStationId && product in it.fuels } }
            ?: throw RoutePreviewException(RoutePreviewFailure.STATION_NOT_FOUND)
        val station = snapshot.stations.first { it.id == mimitStationId && product in it.fuels }
        val legs = local(listOf(origin, station.coordinate, destination), allowHighways, originDirection)
        val duration = legs.sumOf { it.durationSeconds }
        RouteWithCngStop(
            SelectedCngStop(station.id, station.name, station.municipality, null, station.coordinate,
                price = station.price(product, OffsetDateTime.parse(snapshot.generatedAt)),
                phone = station.phone, brand = station.brand, operator = station.operator),
            legs.sumOf { it.distanceMeters }, duration,
            listOf(CngRouteLeg(CngRouteLegKind.ORIGIN_TO_CNG_STATION, legs.first()),
                CngRouteLeg(CngRouteLegKind.CNG_STATION_TO_DESTINATION, legs.last())),
            OFFLINE_PROVIDER, NavigationTiming.legacy(duration, 1).copy(routeId = legs.first().navigation.routeId),
        )
    }

    private suspend fun requireInventory(points: List<Coordinate>): List<OfflineFuelInventory> =
        when (offline) {
            is OfflineRoutingController -> offline.inventory(routingFuel(), points)
            is OfflineFuelInventorySource -> offline.inventory(routingFuel(), points)
            else -> emptyList()
        }.ifEmpty {
            throw RoutePreviewException(RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED)
        }

    private suspend fun <T> route(
        mode: RouteTravelMode, shortenOnlineTimeout: Boolean = true,
        online: suspend () -> T, local: suspend () -> T,
    ): T {
        log("route_requested mode=$mode backend=${availability.available.value} local=${offline.available}")
        if (!availability.available.value) {
            if (mode == RouteTravelMode.DRIVING && offline.available) return local()
            throw RoutePreviewException(RoutePreviewFailure.NETWORK)
        }
        val canFallback = mode == RouteTravelMode.DRIVING && offline.available
        try {
            val result = if (canFallback && shortenOnlineTimeout) withTimeoutOrNull(8_000) { online() } else online()
            if (result != null) {
                availability.serverResponded(true)
                log("route_online_completed")
                return result
            }
        } catch (e: RoutePreviewException) {
            log("route_online_failed kind=${e.failure}")
            if (e.failure !in setOf(RoutePreviewFailure.NETWORK, RoutePreviewFailure.SERVER)) throw e
            availability.serverResponded(false)
            if (!canFallback) throw e
        }
        availability.serverResponded(false)
        return local()
    }

    private suspend fun local(points: List<Coordinate>, highways: Boolean, direction: RouteOriginDirection?): List<RoutePreview> =
        try { routeWithRepeatedPoints(points) { offline.route(it, highways, direction) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw RoutePreviewException(RoutePreviewFailure.NO_ROUTE, e) }
        catch (e: LinkageError) { throw RoutePreviewException(RoutePreviewFailure.SERVER, e) }

    private companion object {
        const val MAX_CANDIDATES = 8
        /** Same width as the backend corridor for gasoline and diesel. */
        const val LIQUID_CORRIDOR_METERS = 15_000.0
    }
}
