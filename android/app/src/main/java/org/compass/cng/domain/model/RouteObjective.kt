package org.compass.cng.domain.model

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext

/** What a car route minimizes. Walking and cycling routes always use [TIME]. */
enum class RouteObjective(val apiValue: String) {
    TIME("time"),
    DISTANCE("distance"),
    CONSUMPTION("consumption"),
}

/** Holds the objective for the lifetime of a planning or navigation request, like RoutingFuel. */
class RoutingObjective(val objective: RouteObjective) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RoutingObjective>
}

suspend fun routingObjective(travelMode: RouteTravelMode = RouteTravelMode.DRIVING): RouteObjective =
    currentCoroutineContext()[RoutingObjective]?.objective
        ?.takeIf { travelMode == RouteTravelMode.DRIVING } ?: RouteObjective.TIME
