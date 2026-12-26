package org.compass.cng.offline

import kotlin.math.abs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.navigation.distanceMeters

/** A station near [leg]; [routeMeters] is where the route passes closest, from the trip start. */
internal class OfflineStationMatch(
    val station: OfflineFuelStation,
    val generatedAt: String,
    val leg: Int,
    val distanceMeters: Double,
    val routeMeters: Double,
)

/** Straight-line prefilter; the caller confirms every match on the road network. */
internal suspend fun stationsAlongRoute(
    inventory: List<OfflineFuelInventory>,
    product: FuelType,
    legs: List<RoutePreview>,
    radiusMeters: Double,
    reachableMeters: Double?,
): List<OfflineStationMatch> {
    var travelled = 0.0
    val samples = legs.map { leg ->
        var length = 0.0
        var previous = leg.geometry.first()
        buildList {
            add(previous to travelled)
            leg.geometry.drop(1).forEach { point ->
                val step = distanceMeters(previous, point)
                length += step
                travelled += step
                if (length >= 1_000.0) { add(point to travelled); length = 0.0 }
                previous = point
            }
            add(previous to travelled)
        }
    }
    val request = currentCoroutineContext()
    return inventory.asSequence()
        .flatMap { snapshot -> snapshot.stations.asSequence().map { it to snapshot.generatedAt } }
        .filter { product in it.first.fuels }.distinctBy { it.first.id }.mapNotNull { (station, generatedAt) ->
            request.ensureActive()
            val point = station.coordinate
            var best: OfflineStationMatch? = null
            for ((index, leg) in legs.withIndex()) {
                // Straight-line distance is a lower bound of road distance: a safe prefilter.
                if (reachableMeters != null && distanceMeters(leg.origin, point) > reachableMeters) continue
                for ((sample, position) in samples[index]) {
                    if (isFarther(point, sample, radiusMeters)) continue
                    val distance = distanceMeters(point, sample)
                    if (distance <= radiusMeters && distance < (best?.distanceMeters ?: Double.MAX_VALUE)) {
                        best = OfflineStationMatch(station, generatedAt, index, distance, position)
                    }
                }
            }
            best
        }.toList()
}

/** Cheap rejection on latitude alone: one degree is always longer than 110 km. */
private fun isFarther(a: Coordinate, b: Coordinate, meters: Double): Boolean =
    abs(a.latitude - b.latitude) * 110_000.0 > meters

/** Scarce fuels: the stations nearest to the route. */
internal fun nearestToRoute(matches: List<OfflineStationMatch>, count: Int): List<OfflineStationMatch> =
    matches.sortedWith(NEAREST).take(count)

/**
 * Common fuels: stations are everywhere, so the nearest ones could all lie on the first kilometres.
 * Takes the best of each stretch of route, then the second best, until [count] is reached.
 */
internal fun spreadAlongRoute(
    matches: List<OfflineStationMatch>, bands: Int, count: Int,
): List<OfflineStationMatch> {
    if (matches.isEmpty()) return emptyList()
    val start = matches.minOf { it.routeMeters }
    val width = ((matches.maxOf { it.routeMeters } - start) / bands).coerceAtLeast(1.0)
    val stretches = matches.groupBy { ((it.routeMeters - start) / width).toInt().coerceAtMost(bands - 1) }
        .toSortedMap().values.map { it.sortedWith(NEAREST) }
    return (0 until stretches.maxOf { it.size }).asSequence()
        .flatMap { rank -> stretches.asSequence().mapNotNull { it.getOrNull(rank) } }
        .take(count).toList()
}

private val NEAREST = compareBy<OfflineStationMatch>({ it.distanceMeters }, { it.station.id })
