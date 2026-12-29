package org.compass.cng.navigation

import kotlinx.coroutines.withContext
import org.compass.cng.domain.fuel.RoutingFuel
import java.time.Clock
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.compass.cng.offline.OfflineRouter
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.RoutePreviewException
import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.ReserveFuelRequest
import org.compass.cng.domain.model.mergePlannedFuelStops
import org.compass.cng.domain.model.plannedFuelStops
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.routeWithRepeatedPoints
import org.compass.cng.domain.model.withNavigationDetailsFrom
import org.compass.cng.domain.model.RoutingObjective

sealed interface FuelStopReplacementResult {
    data class Replaced(
        val route: NavigationRoute,
        val excludedMimitStationId: String,
    ) : FuelStopReplacementResult

    data object NoSafeAlternative : FuelStopReplacementResult
    data object RangePlanRequired : FuelStopReplacementResult
}

interface NavigationRouteRecalculator {
    suspend fun recalculate(
        state: NavigationState,
        reason: RouteUpdateReason,
    ): NavigationRoute

    suspend fun replaceUnavailableFuelStop(
        state: NavigationState,
    ): FuelStopReplacementResult

    suspend fun removeNextStop(state: NavigationState): NavigationRoute
}

data class NavigationRerouteDirectionPolicy(
    val minimumSpeedMetersPerSecond: Double = 4.0,
    val headingToleranceDegrees: Int = 45,
) {
    init {
        require(minimumSpeedMetersPerSecond.isFinite() && minimumSpeedMetersPerSecond >= 0.0)
        require(headingToleranceDegrees in 0..180)
    }
}

/** Re-enters Compass for every reroute so Valhalla and the CNG plan stay authoritative. */
class CompassNavigationRouteRecalculator(
    private val routingRepository: RoutingRepository,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val directionPolicy: NavigationRerouteDirectionPolicy = NavigationRerouteDirectionPolicy(),
    private val offlineRouter: OfflineRouter? = null,
) : NavigationRouteRecalculator {
    override suspend fun recalculate(
        state: NavigationState,
        reason: RouteUpdateReason,
    ): NavigationRoute {
        val route = requireNotNull(state.route)
        return withContext(RoutingFuel(route.fuelType) + RoutingObjective(route.objective)) {
            recalculateForFuel(state, reason).withPrimaryFuel(route.fuelType)
        }
    }

    private suspend fun recalculateForFuel(
        state: NavigationState,
        reason: RouteUpdateReason,
    ): NavigationRoute {
        val route = requireNotNull(state.route)
        val origin = when (reason) {
            RouteUpdateReason.OFF_ROUTE,
            RouteUpdateReason.MANUAL_DEBUG,
            -> state.rawLocation?.coordinate ?: state.snappedLocation
            RouteUpdateReason.CONNECTIVITY_RECOVERY,
            RouteUpdateReason.FUEL_STOP_UNAVAILABLE,
            -> state.snappedLocation ?: state.rawLocation?.coordinate
        } ?: route.origin
        val originDirection = state.originDirectionFor(reason)
        val remainingStops = remainingFuelStops(state)
        val canRouteOffline = offlineRouter?.available == true && route.travelMode == RouteTravelMode.DRIVING
        if (canRouteOffline && state.connectivity == NavigationConnectivity.OFFLINE) {
            return recalculateOffline(state, origin, originDirection)
        }
        val recalculated = try {
            if (canRouteOffline) {
                withTimeoutOrNull(8_000) {
                    preserveRemainingPlan(route, state, origin, remainingStops, originDirection)
                } ?: return recalculateOffline(state, origin, originDirection)
            } else {
                preserveRemainingPlan(route, state, origin, remainingStops, originDirection)
            }
        } catch (error: RoutePreviewException) {
            if (canRouteOffline && error.failure in setOf(RoutePreviewFailure.NETWORK, RoutePreviewFailure.SERVER)) {
                return recalculateOffline(state, origin, originDirection)
            }
            if (error.failure !in FUEL_PLAN_INVALIDATING_FAILURES || route.fuelPlan == null) throw error
            if (route.fuelPlan.reserveTank != null) {
                // The driver already accepted a trip on both fuels: keep it going with new stops.
                return replanWithReserveFuel(state, origin, originDirection)
                    ?.withFuelStopDetailsFrom(route) ?: throw error
            }
            if (route.hasOtherFuelStops) throw error
            replanInvalidFuelStops(route, state, origin, remainingStops, originDirection)
        }
        return recalculated.withFuelStopDetailsFrom(route)
    }

    private suspend fun recalculateOffline(
        state: NavigationState, origin: Coordinate, direction: RouteOriginDirection?,
    ): NavigationRoute {
        val previous = requireNotNull(state.route)
        val stops = (remainingIntermediateStops(state).map {
            RerouteStop(it.stop.sequence, it.stop.location, NavigationOrderedStop(label = it.stop.mapLabel))
        } + remainingFuelStops(state).map {
            RerouteStop(it.sequence, it.location, NavigationOrderedStop(
                label = it.name ?: "Sosta ${previous.fuelOf(it).abbreviation}", cngStop = it.toSelectedCngStop(),
            ))
        }).sortedBy { it.sequence }
        val points = listOf(origin) + stops.map { it.location } + previous.destination
        val legs = try {
            routeWithRepeatedPoints(points) {
                requireNotNull(offlineRouter).route(it, previous.allowsHighways, direction)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw RoutePreviewException(RoutePreviewFailure.NO_ROUTE, error)
        } catch (error: LinkageError) {
            throw RoutePreviewException(RoutePreviewFailure.SERVER, error)
        }
        require(legs.size == points.size - 1)
        var result = if (stops.isEmpty()) {
            legs.single().toNavigationRoute(gasolineFallback = previous.gasolineFallback)
        } else {
            val duration = legs.sumOf { it.durationSeconds }
            RouteWithIntermediateStops(stops.map { it.location }, legs.sumOf { it.distanceMeters },
                duration, legs, org.compass.cng.offline.OFFLINE_PROVIDER,
                org.compass.cng.domain.model.NavigationTiming.legacy(duration).copy(routeId = legs.first().navigation.routeId),
            ).toNavigationRoute(stops.map { it.metadata })
        }
        val previousPlan = previous.fuelPlan
        if (previousPlan?.reserveTank != null) {
            result = result.withPrimaryFuel(previous.fuelType)
                .withFuelTanks(state.fuelTanksAtProgress(previousPlan))
                ?: throw RoutePreviewException(RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE)
        } else previousPlan?.let { plan ->
            val initial = remainingRangeAtProgress(previous, state, plan)
            var available = initial
            val rangeLegs = result.legs.mapIndexed { index, leg ->
                val remaining = available - leg.distanceMeters / 1000
                if (remaining < plan.reserveCngRangeKm) {
                    throw RoutePreviewException(RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE)
                }
                leg.copy(availableRangeAtDepartureKm = available,
                    estimatedRemainingRangeAtArrivalKm = remaining,
                    reserveMarginAtArrivalKm = remaining - plan.reserveCngRangeKm).also {
                    val stop = stops.getOrNull(index)?.metadata?.cngStop
                    val refilled = stop != null && (stop.fuelType ?: previous.fuelType) == previous.fuelType
                    available = if (refilled) plan.effectiveCngRangeKm else remaining
                }
            }
            result = result.copy(legs = rangeLegs, fuelPlan = plan.copy(initialRemainingCngRangeKm = initial))
        }
        return result.withFuelStopDetailsFrom(previous)
    }

    override suspend fun removeNextStop(state: NavigationState): NavigationRoute {
        val route = requireNotNull(state.route)
        return withContext(RoutingFuel(route.fuelType) + RoutingObjective(route.objective)) {
            removeNextStopForFuel(state).withPrimaryFuel(route.fuelType)
        }
    }

    private suspend fun removeNextStopForFuel(state: NavigationState): NavigationRoute {
        val route = requireNotNull(state.route)
        val nextFuelSequence = state.nextFuelStop?.stop?.sequence
        val nextIntermediateSequence = state.nextIntermediateStop?.stop?.sequence
        require(nextFuelSequence != null || nextIntermediateSequence != null) {
            "navigation route has no removable stop"
        }
        val removeFuel = when {
            nextFuelSequence == null -> false
            nextIntermediateSequence == null -> true
            else -> nextFuelSequence < nextIntermediateSequence
        }
        val remainingFuelStops = remainingFuelStops(state).filterNot {
            removeFuel && it.sequence == nextFuelSequence
        }
        val remainingIntermediateStops = remainingIntermediateStops(state).filterNot {
            !removeFuel && it.stop.sequence == nextIntermediateSequence
        }
        val origin = state.rawLocation?.coordinate ?: state.snappedLocation ?: route.origin
        return preserveRemainingPlan(
            route = route,
            state = state,
            origin = origin,
            remainingStops = remainingFuelStops,
            originDirection = null,
            remainingIntermediateStops = remainingIntermediateStops,
        ).withFuelStopDetailsFrom(route)
    }

    private suspend fun preserveRemainingPlan(
        route: NavigationRoute,
        state: NavigationState,
        origin: Coordinate,
        remainingStops: List<NavigationFuelStop>,
        originDirection: RouteOriginDirection?,
        remainingIntermediateStops: List<NavigationIntermediateStopProgress> =
            remainingIntermediateStops(state),
    ): NavigationRoute {
        val twoTankPlan = route.fuelPlan?.takeIf { it.reserveTank != null }
        if (twoTankPlan != null) {
            // The server checks one fuel: route the stops as waypoints and check both tanks here.
            return routeThrough(route, origin, originDirection, orderedStops(route, remainingStops, remainingIntermediateStops))
                .withFuelTanks(state.fuelTanksAtProgress(twoTankPlan))
                ?: throw RoutePreviewException(RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE)
        }
        val needsOrderedWaypoints = remainingIntermediateStops.isNotEmpty() ||
            // The fuel endpoints accept one product and need a range plan for several stops.
            remainingStops.any { route.fuelOf(it) != route.fuelType } ||
            (remainingStops.size > 1 && route.fuelPlan == null)
        if (needsOrderedWaypoints) {
            return routeThrough(route, origin, originDirection, orderedStops(route, remainingStops, remainingIntermediateStops))
        }
        return when (remainingStops.size) {
            0 -> routingRepository.previewRoute(
                origin = origin,
                destination = route.destination,
                originDirection = originDirection,
                allowHighways = route.allowsHighways,
                travelMode = route.travelMode,
            ).toNavigationRoute(
                gasolineFallback = route.gasolineFallback,
            )
            1 -> route.fuelPlan?.let { plan ->
                val remainingRange = remainingRangeAtProgress(route, state, plan)
                routingRepository.routeWithCngItinerary(
                    origin = origin,
                    destination = route.destination,
                    mimitStationIds = listOf(remainingStops.single().mimitStationId),
                    effectiveCngRangeKm = plan.effectiveCngRangeKm,
                    estimatedRemainingCngRangeKm = remainingRange,
                    reserveCngRangeKm = plan.reserveCngRangeKm,
                    originDirection = originDirection,
                    allowHighways = route.allowsHighways,
                ).toNavigationRoute(
                    maximumDetourMinutes = plan.maximumDetourMinutes,
                    excludedMimitStationIds = plan.excludedMimitStationIds,
                )
            } ?: routingRepository.routeWithCngStop(
                    origin = origin,
                    destination = route.destination,
                    mimitStationId = remainingStops.single().mimitStationId,
                    originDirection = originDirection,
                    allowHighways = route.allowsHighways,
                ).toNavigationRoute()
            else -> {
                val plan = requireNotNull(route.fuelPlan) {
                    "multi-stop rerouting requires the original fuel range plan"
                }
                val remainingRange = remainingRangeAtProgress(route, state, plan)
                routingRepository.routeWithCngItinerary(
                    origin = origin,
                    destination = route.destination,
                    mimitStationIds = remainingStops.map(NavigationFuelStop::mimitStationId),
                    effectiveCngRangeKm = plan.effectiveCngRangeKm,
                    estimatedRemainingCngRangeKm = remainingRange,
                    reserveCngRangeKm = plan.reserveCngRangeKm,
                    originDirection = originDirection,
                    allowHighways = route.allowsHighways,
                ).toNavigationRoute(
                    maximumDetourMinutes = plan.maximumDetourMinutes,
                    excludedMimitStationIds = plan.excludedMimitStationIds,
                )
            }
        }
    }

    private fun orderedStops(
        route: NavigationRoute,
        fuelStops: List<NavigationFuelStop>,
        intermediateStops: List<NavigationIntermediateStopProgress>,
    ): List<RerouteStop> = (
        intermediateStops.map { progress ->
            RerouteStop(
                sequence = progress.stop.sequence,
                location = progress.stop.location,
                metadata = NavigationOrderedStop(label = progress.stop.mapLabel),
            )
        } + fuelStops.map { stop ->
            RerouteStop(
                sequence = stop.sequence,
                location = stop.location,
                metadata = NavigationOrderedStop(
                    label = stop.name ?: "Sosta ${route.fuelOf(stop).abbreviation}",
                    cngStop = stop.toSelectedCngStop(),
                ),
            )
        }
    ).sortedBy(RerouteStop::sequence)

    /** Routes the stops as plain waypoints, or directly when none is left. */
    private suspend fun routeThrough(
        route: NavigationRoute,
        origin: Coordinate,
        originDirection: RouteOriginDirection?,
        stops: List<RerouteStop>,
    ): NavigationRoute = if (stops.isEmpty()) {
        routingRepository.previewRoute(
            origin = origin,
            destination = route.destination,
            originDirection = originDirection,
            allowHighways = route.allowsHighways,
            travelMode = route.travelMode,
        ).toNavigationRoute()
    } else {
        routingRepository.routeWithIntermediateStops(
            origin = origin,
            intermediateStops = stops.map(RerouteStop::location),
            destination = route.destination,
            originDirection = originDirection,
            allowHighways = route.allowsHighways,
            travelMode = route.travelMode,
        ).toNavigationRoute(stops.map(RerouteStop::metadata))
    }.withPrimaryFuel(route.fuelType)

    /**
     * Plans the rest of an accepted two-fuel trip again. The stops placed by the driver stay, except
     * [unavailable]; the planner's own stops are replaced. Null when no plan keeps both reserves.
     */
    private suspend fun replanWithReserveFuel(
        state: NavigationState,
        origin: Coordinate,
        originDirection: RouteOriginDirection?,
        unavailable: NavigationFuelStop? = null,
    ): NavigationRoute? {
        val route = requireNotNull(state.route)
        val plan = state.fuelTanksAtProgress(requireNotNull(route.fuelPlan))
        val tank = requireNotNull(plan.reserveTank)
        val maximumDetourMinutes = plan.maximumDetourMinutes ?: return null
        val kept = orderedStops(
            route,
            remainingFuelStops(state).filter { it.chosenByDriver && it != unavailable },
            remainingIntermediateStops(state),
        )
        val excludedIds = plan.excludedMimitStationIds + listOfNotNull(unavailable?.mimitStationId)
        val refuelIndexes = kept.indices.filter { kept[it].metadata.cngStop?.fuelType == tank.fuelType }
        val suggestion = routingRepository.planWithReserveFuel(
            origin = origin,
            destination = route.destination,
            intermediateStops = kept.map(RerouteStop::location),
            effectiveCngRangeKm = plan.effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = plan.initialRemainingCngRangeKm
                .coerceAtLeast(plan.reserveCngRangeKm),
            reserveCngRangeKm = plan.reserveCngRangeKm,
            reserveFuel = ReserveFuelRequest(
                fuelType = tank.fuelType,
                estimatedRemainingRangeKm = tank.initialRemainingRangeKm,
                reserveRangeKm = tank.reserveRangeKm,
                fullRangeKm = tank.fullRangeKm,
                refuelStopIndexes = if (tank.fullRangeKm == null) emptySet() else refuelIndexes.toSet(),
            ),
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = OffsetDateTime.now(clock),
            excludedMimitStationIds = excludedIds,
            originDirection = originDirection,
            allowHighways = route.allowsHighways,
        )
        if (suggestion.state !in setOf(
                PredictiveSuggestionState.NOT_NEEDED,
                PredictiveSuggestionState.SUGGESTED,
                PredictiveSuggestionState.MIXED_FUEL,
            )
        ) return null
        val stops = kept.mergePlannedFuelStops(suggestion.plannedFuelStops(route.fuelType)) { stop ->
            RerouteStop(0, stop.location, NavigationOrderedStop(
                label = stop.name ?: "Sosta ${(stop.fuelType ?: route.fuelType).abbreviation}", cngStop = stop,
            ))
        }
        if (stops.size > MAXIMUM_ORDERED_STOPS) return null
        return routeThrough(route, origin, originDirection, stops)
            .withFuelTanks(plan.copy(excludedMimitStationIds = excludedIds))
    }

    private fun remainingIntermediateStops(
        state: NavigationState,
    ): List<NavigationIntermediateStopProgress> = if (state.intermediateStopProgress.isNotEmpty()) {
        state.intermediateStopProgress
            .filter { it.lifecycle != NavigationIntermediateStopLifecycle.COMPLETED }
            .sortedBy { it.stop.sequence }
    } else {
        listOfNotNull(state.nextIntermediateStop)
    }

    private fun NavigationFuelStop.toSelectedCngStop(): SelectedCngStop = SelectedCngStop(
        mimitStationId = mimitStationId,
        name = name,
        municipality = municipality,
        province = province,
        location = location,
        expectedArrivalAt = expectedArrivalAt,
        dwellTimeSeconds = dwellTimeSeconds,
        opening = opening,
        phone = phone,
        brand = brand,
        operator = operator,
        price = price,
        fuelType = fuelType,
        chosenByDriver = chosenByDriver,
    )

    private suspend fun replanInvalidFuelStops(
        route: NavigationRoute,
        state: NavigationState,
        origin: Coordinate,
        invalidStops: List<NavigationFuelStop>,
        originDirection: RouteOriginDirection?,
    ): NavigationRoute {
        val plan = requireNotNull(route.fuelPlan)
        val maximumDetourMinutes = requireNotNull(plan.maximumDetourMinutes) {
            "automatic fuel replanning requires the original detour policy"
        }
        val remainingRange = remainingRangeAtProgress(route, state, plan)
        val excludedIds = plan.excludedMimitStationIds +
            invalidStops.map(NavigationFuelStop::mimitStationId)
        val suggestion = routingRepository.predictiveCngStations(
            origin = origin,
            destination = route.destination,
            effectiveCngRangeKm = plan.effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = remainingRange,
            reserveCngRangeKm = plan.reserveCngRangeKm,
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = OffsetDateTime.now(clock),
            excludedMimitStationIds = excludedIds,
            originDirection = originDirection,
            allowHighways = route.allowsHighways,
        )
        return when (suggestion.state) {
            PredictiveSuggestionState.NOT_NEEDED -> routingRepository.previewRoute(
                origin = origin,
                destination = route.destination,
                originDirection = originDirection,
                allowHighways = route.allowsHighways,
            ).toNavigationRoute()
            PredictiveSuggestionState.SUGGESTED -> {
                val itinerary = requireNotNull(suggestion.itinerary)
                val routed = routingRepository.routeWithCngItinerary(
                    origin = origin,
                    destination = route.destination,
                    mimitStationIds = itinerary.stops.map { it.station.mimitStationId },
                    effectiveCngRangeKm = plan.effectiveCngRangeKm,
                    estimatedRemainingCngRangeKm = remainingRange,
                    reserveCngRangeKm = plan.reserveCngRangeKm,
                    originDirection = originDirection,
                    allowHighways = route.allowsHighways,
                )
                routed.copy(
                    selectedStops = routed.selectedStops.map { selectedStop ->
                        itinerary.stops.firstOrNull {
                            it.station.mimitStationId == selectedStop.mimitStationId
                        }?.let(selectedStop::withNavigationDetailsFrom) ?: selectedStop
                    },
                ).toNavigationRoute(
                    maximumDetourMinutes = maximumDetourMinutes,
                    excludedMimitStationIds = excludedIds,
                )
            }
            else -> throw RoutePreviewException(RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE)
        }
    }

    private fun NavigationState.originDirectionFor(
        reason: RouteUpdateReason,
    ): RouteOriginDirection? {
        if (reason != RouteUpdateReason.OFF_ROUTE) return null
        val location = rawLocation ?: return null
        val speed = location.speedMetersPerSecond ?: return null
        val bearing = location.bearingDegrees ?: return null
        val minimumSpeed = when (route?.travelMode) {
            RouteTravelMode.WALKING -> 0.8
            RouteTravelMode.CYCLING -> 1.5
            else -> directionPolicy.minimumSpeedMetersPerSecond
        }
        if (speed < minimumSpeed || !bearing.isFinite()) return null
        val normalizedBearing = ((bearing % 360.0) + 360.0) % 360.0
        return RouteOriginDirection(
            headingDegrees = normalizedBearing,
            headingToleranceDegrees = directionPolicy.headingToleranceDegrees,
        )
    }

    override suspend fun replaceUnavailableFuelStop(
        state: NavigationState,
    ): FuelStopReplacementResult {
        val route = requireNotNull(state.route)
        return withContext(RoutingFuel(route.fuelType) + RoutingObjective(route.objective)) {
            replaceUnavailableForFuel(state)
        }
    }

    private suspend fun replaceUnavailableForFuel(
        state: NavigationState,
    ): FuelStopReplacementResult {
        val route = requireNotNull(state.route)
        val plan = route.fuelPlan
        val maximumDetourMinutes = plan?.maximumDetourMinutes
        if (plan == null || maximumDetourMinutes == null) {
            return FuelStopReplacementResult.RangePlanRequired
        }
        val unavailableStop = state.nextFuelStop?.stop
            ?: return FuelStopReplacementResult.NoSafeAlternative
        if (plan.reserveTank != null) {
            val replacement = replanWithReserveFuel(
                state,
                origin = state.snappedLocation ?: state.rawLocation?.coordinate ?: route.origin,
                originDirection = null,
                unavailable = unavailableStop,
            ) ?: return FuelStopReplacementResult.NoSafeAlternative
            return FuelStopReplacementResult.Replaced(
                route = replacement.withFuelStopDetailsFrom(route),
                excludedMimitStationId = unavailableStop.mimitStationId,
            )
        }
        // The replacement search plans one fuel and would drop the other fuel's stops.
        if (route.hasOtherFuelStops) return FuelStopReplacementResult.NoSafeAlternative
        val origin = state.snappedLocation ?: state.rawLocation?.coordinate ?: route.origin
        val remainingRange = remainingRangeAtProgress(route, state, plan)
        val excludedIds = plan.excludedMimitStationIds + unavailableStop.mimitStationId
        val suggestion = routingRepository.predictiveCngStations(
            origin = origin,
            destination = route.destination,
            effectiveCngRangeKm = plan.effectiveCngRangeKm,
            estimatedRemainingCngRangeKm = remainingRange,
            reserveCngRangeKm = plan.reserveCngRangeKm,
            maximumDetourMinutes = maximumDetourMinutes,
            departureAt = OffsetDateTime.now(clock),
            excludedMimitStationIds = excludedIds,
            allowHighways = route.allowsHighways,
        )
        val replacement = when (suggestion.state) {
            PredictiveSuggestionState.NOT_NEEDED -> routingRepository.previewRoute(
                origin,
                route.destination,
                allowHighways = route.allowsHighways,
            ).toNavigationRoute()
            PredictiveSuggestionState.SUGGESTED -> {
                val itinerary = requireNotNull(suggestion.itinerary)
                val routed = routingRepository.routeWithCngItinerary(
                    origin = origin,
                    destination = route.destination,
                    mimitStationIds = itinerary.stops.map { it.station.mimitStationId },
                    effectiveCngRangeKm = plan.effectiveCngRangeKm,
                    estimatedRemainingCngRangeKm = remainingRange,
                    reserveCngRangeKm = plan.reserveCngRangeKm,
                    allowHighways = route.allowsHighways,
                )
                routed.copy(
                    selectedStops = routed.selectedStops.map { selectedStop ->
                        itinerary.stops.firstOrNull {
                            it.station.mimitStationId == selectedStop.mimitStationId
                        }?.let(selectedStop::withNavigationDetailsFrom) ?: selectedStop
                    },
                ).toNavigationRoute(
                    maximumDetourMinutes = maximumDetourMinutes,
                    excludedMimitStationIds = excludedIds,
                )
            }
            PredictiveSuggestionState.NO_REACHABLE_STATION,
            PredictiveSuggestionState.NO_ELIGIBLE_STATION,
            PredictiveSuggestionState.NO_COMPLETE_ITINERARY,
            PredictiveSuggestionState.SEARCH_INCOMPLETE,
            PredictiveSuggestionState.GASOLINE_FALLBACK,
            PredictiveSuggestionState.MIXED_FUEL,
            -> return FuelStopReplacementResult.NoSafeAlternative
        }
        return FuelStopReplacementResult.Replaced(
            route = replacement.withFuelStopDetailsFrom(route).withPrimaryFuel(route.fuelType),
            excludedMimitStationId = unavailableStop.mimitStationId,
        )
    }

    private fun NavigationRoute.withFuelStopDetailsFrom(
        previousRoute: NavigationRoute,
    ): NavigationRoute {
        // The same station can appear twice with two fuels, each with its own price.
        fun key(stop: NavigationFuelStop) = stop.mimitStationId to previousRoute.fuelOf(stop)
        val previousByKey = previousRoute.fuelStops.associateBy(::key)
        return copy(
            fuelStops = fuelStops.map { stop ->
                val previous = previousByKey[key(stop)] ?: return@map stop
                stop.copy(
                    opening = stop.opening ?: previous.opening,
                    phone = stop.phone ?: previous.phone,
                    brand = stop.brand ?: previous.brand,
                    operator = stop.operator ?: previous.operator,
                    price = stop.price ?: previous.price,
                )
            },
        )
    }

    private fun remainingFuelStops(state: NavigationState): List<NavigationFuelStop> {
        val route = requireNotNull(state.route)
        val next = state.nextFuelStop?.stop ?: return emptyList()
        val index = route.fuelStops.indexOfFirst {
            it.sequence == next.sequence && it.mimitStationId == next.mimitStationId
        }
        return if (index < 0) emptyList() else route.fuelStops.drop(index)
    }

    private fun remainingRangeAtProgress(
        route: NavigationRoute,
        state: NavigationState,
        plan: NavigationFuelPlan,
    ): Double {
        val drivenMeters = route.totalDistanceMeters * state.routeProgressFraction
        var beforeLegMeters = 0.0
        val leg = route.legs.firstOrNull {
            val contains = drivenMeters <= beforeLegMeters + it.distanceMeters
            if (!contains) beforeLegMeters += it.distanceMeters
            contains
        } ?: route.legs.last()
        val available = leg.availableRangeAtDepartureKm ?: plan.initialRemainingCngRangeKm
        val consumedKm = ((drivenMeters - beforeLegMeters) / 1_000).coerceAtLeast(0.0)
        return (available - consumedKm).coerceIn(
            plan.reserveCngRangeKm + MINIMUM_RANGE_MARGIN_KM,
            plan.effectiveCngRangeKm,
        )
    }

    private data class RerouteStop(
        val sequence: Int,
        val location: Coordinate,
        val metadata: NavigationOrderedStop,
    )

    private companion object {
        const val MINIMUM_RANGE_MARGIN_KM = 0.1
        const val MAXIMUM_ORDERED_STOPS = 8
        val FUEL_PLAN_INVALIDATING_FAILURES = setOf(
            RoutePreviewFailure.STATION_NOT_FOUND,
            RoutePreviewFailure.STATION_UNAVAILABLE,
            RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE,
        )
    }
}
