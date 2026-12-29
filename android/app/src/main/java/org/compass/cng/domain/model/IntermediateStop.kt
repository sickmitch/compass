package org.compass.cng.domain.model

data class RouteWithIntermediateStop(
    val stop: Coordinate,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val legs: List<RoutePreview>,
    val provider: String,
    val navigation: NavigationTiming,
) {
    init {
        require(legs.size == 2) { "an intermediate-stop route needs exactly two legs" }
        require(legs.first().origin != stop && legs.first().destination == stop)
        require(legs.last().origin == stop && legs.last().destination != stop)
    }

    fun asRoutePreview(): RoutePreview = RoutePreview(
        origin = legs.first().origin,
        destination = legs.last().destination,
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        geometry = legs.first().geometry + legs.last().geometry.drop(1),
        maneuvers = emptyList(),
        provider = provider,
        navigation = navigation,
        speedLimits = emptyList(),
        speedLimitSource = legs.mapNotNull(RoutePreview::speedLimitSource).firstOrNull(),
        usesHighways = legs.any(RoutePreview::usesHighways),
        allowsHighways = legs.all(RoutePreview::allowsHighways),
        travelMode = legs.first().travelMode,
        objective = legs.first().objective,
    )
}

data class RouteWithIntermediateStops(
    val stops: List<Coordinate>,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val legs: List<RoutePreview>,
    val provider: String,
    val navigation: NavigationTiming,
) {
    init {
        require(stops.isNotEmpty()) { "an intermediate-stops route needs at least one stop" }
        require(stops.size <= 8) { "an intermediate-stops route supports at most eight stops" }
        require(legs.size == stops.size + 1) {
            "an intermediate-stops route needs one more leg than stops"
        }
        val points = listOf(legs.first().origin) + stops + legs.last().destination
        legs.forEachIndexed { index, leg ->
            require(leg.origin == points[index] && leg.destination == points[index + 1]) {
                "intermediate-stop leg order does not match the stop order"
            }
        }
    }

    fun asRoutePreview(): RoutePreview = RoutePreview(
        origin = legs.first().origin,
        destination = legs.last().destination,
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        geometry = legs.flatMapIndexed { index, leg ->
            if (index == 0) leg.geometry else leg.geometry.drop(1)
        },
        maneuvers = emptyList(),
        provider = provider,
        navigation = navigation,
        speedLimits = emptyList(),
        speedLimitSource = legs.mapNotNull(RoutePreview::speedLimitSource).firstOrNull(),
        usesHighways = legs.any(RoutePreview::usesHighways),
        allowsHighways = legs.all(RoutePreview::allowsHighways),
        travelMode = legs.first().travelMode,
        objective = legs.first().objective,
    )
}

fun RouteWithIntermediateStop.asMultiple(): RouteWithIntermediateStops =
    RouteWithIntermediateStops(
        stops = listOf(stop),
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        legs = legs,
        provider = provider,
        navigation = navigation,
    )

/** Drops a stop that repeats the previous point, such as two fuels bought at one station. */
fun List<Coordinate>.withoutRepeatedPoints(): List<Coordinate> =
    filterIndexed { index, point -> index == 0 || point != this[index - 1] }

/**
 * Routing engines reject a leg between identical points. Route each point once, then restore
 * the repeated stops as zero-length legs so that every stop keeps its own place in the trip.
 */
suspend fun routeWithRepeatedPoints(
    points: List<Coordinate>,
    route: suspend (List<Coordinate>) -> List<RoutePreview>,
): List<RoutePreview> {
    val distinct = points.withoutRepeatedPoints()
    if (distinct.size == points.size || distinct.size < 2) return route(points)
    return restoreRepeatedPoints(points, route(distinct))
}

internal fun restoreRepeatedPoints(
    points: List<Coordinate>,
    legs: List<RoutePreview>,
): List<RoutePreview> {
    val routed = legs.iterator()
    val result = mutableListOf<RoutePreview>()
    points.zipWithNext { from, to ->
        result += if (from != to) {
            routed.next()
        } else {
            val previous = result.lastOrNull() ?: legs.first()
            // Stay on the snapped road point so that the joined geometry does not jump.
            val onRoad = if (result.isEmpty()) previous.geometry.first() else previous.geometry.last()
            RoutePreview(
                origin = from,
                destination = to,
                distanceMeters = 0.0,
                durationSeconds = 0.0,
                geometry = listOf(onRoad, onRoad),
                maneuvers = emptyList(),
                provider = previous.provider,
                navigation = NavigationTiming.legacy(0.0).copy(routeId = previous.navigation.routeId),
                allowsHighways = previous.allowsHighways,
                travelMode = previous.travelMode,
                objective = previous.objective,
            )
        }
    }
    return result
}
