package org.compass.cng.testing

import java.time.OffsetDateTime
import kotlin.math.abs
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.MixedFuelLeg
import org.compass.cng.domain.model.MixedFuelPlan
import org.compass.cng.domain.model.MixedFuelStop
import org.compass.cng.domain.model.NavigationTiming
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveRangeBasis
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.ReserveFuelRequest
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.model.RouteWithIntermediateStop
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.SelectedCngStop

/** A single north-south road where [at] gives the point at a kilometre and distances are exact. */
internal open class StraightRoadRepository : RoutingRepository {
    data class PlanCall(
        val stops: List<Coordinate>,
        val gasKm: Double,
        val gasReserveKm: Double,
        val reserveFuel: ReserveFuelRequest,
        val excluded: Set<String>,
    )

    val planCalls = mutableListOf<PlanCall>()
    var routedStops: List<Coordinate>? = null

    /** Extra kilometres on every routed leg, to simulate a road longer than planned. */
    var extraKm = 0.0
    var plan: (PlanCall) -> PredictiveCngSuggestion = { error("no plan expected") }

    override suspend fun previewRoute(
        origin: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?,
    ): RoutePreview {
        routedStops = emptyList()
        return leg(origin, destination, extraKm)
    }

    override suspend fun routeWithIntermediateStop(
        origin: Coordinate, intermediateStop: Coordinate, destination: Coordinate,
        originDirection: RouteOriginDirection?,
    ): RouteWithIntermediateStop = error("not expected")

    override suspend fun routeWithIntermediateStops(
        origin: Coordinate, intermediateStops: List<Coordinate>, destination: Coordinate,
        originDirection: RouteOriginDirection?,
    ): RouteWithIntermediateStops {
        routedStops = intermediateStops
        return through(listOf(origin) + intermediateStops + destination, extraKm)
    }

    override suspend fun rankedCngStations(
        origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double,
        maximumDetourMinutes: Double, departureAt: OffsetDateTime,
    ): RankedCngStations = error("not expected")

    override suspend fun routeWithCngStop(
        origin: Coordinate, destination: Coordinate, mimitStationId: String,
        originDirection: RouteOriginDirection?,
    ): RouteWithCngStop = error("not expected")

    override suspend fun predictiveCngStations(
        origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double,
        estimatedRemainingCngRangeKm: Double, reserveCngRangeKm: Double, maximumDetourMinutes: Double,
        departureAt: OffsetDateTime, excludedMimitStationIds: Set<String>,
        estimatedRemainingGasolineRangeKm: Double?, reserveGasolineRangeKm: Double?,
        originDirection: RouteOriginDirection?,
    ): PredictiveCngSuggestion = suggestion(
        PredictiveSuggestionState.NO_COMPLETE_ITINERARY, effectiveCngRangeKm,
        estimatedRemainingCngRangeKm, reserveCngRangeKm,
    )

    override suspend fun planWithReserveFuel(
        origin: Coordinate, destination: Coordinate, intermediateStops: List<Coordinate>,
        effectiveCngRangeKm: Double, estimatedRemainingCngRangeKm: Double, reserveCngRangeKm: Double,
        reserveFuel: ReserveFuelRequest, maximumDetourMinutes: Double, departureAt: OffsetDateTime,
        excludedMimitStationIds: Set<String>, originDirection: RouteOriginDirection?, allowHighways: Boolean,
    ): PredictiveCngSuggestion {
        val call = PlanCall(intermediateStops, estimatedRemainingCngRangeKm, reserveCngRangeKm,
            reserveFuel, excludedMimitStationIds)
        planCalls += call
        return plan(call)
    }

    override suspend fun routeWithCngItinerary(
        origin: Coordinate, destination: Coordinate, mimitStationIds: List<String>,
        effectiveCngRangeKm: Double, estimatedRemainingCngRangeKm: Double, reserveCngRangeKm: Double,
        originDirection: RouteOriginDirection?,
    ): RouteWithCngItinerary = error("a two-tank trip must not use the one-fuel endpoint")

    companion object {
        fun at(km: Double) = Coordinate(45.0 - km / 100, 9.0)
        fun at(km: Int) = at(km.toDouble())

        fun leg(from: Coordinate, to: Coordinate, extraKm: Double = 0.0): RoutePreview {
            val meters = (abs(from.latitude - to.latitude) * 100 + extraKm) * 1_000
            return RoutePreview(from, to, meters, meters / 25, listOf(from, to), emptyList(), "valhalla")
        }

        fun through(points: List<Coordinate>, extraKm: Double = 0.0): RouteWithIntermediateStops {
            val legs = points.zipWithNext { from, to -> leg(from, to, extraKm) }
            val seconds = legs.sumOf { it.durationSeconds }
            return RouteWithIntermediateStops(points.drop(1).dropLast(1), legs.sumOf { it.distanceMeters },
                seconds, legs, "valhalla", NavigationTiming.legacy(seconds))
        }

        fun suggestion(
            state: PredictiveSuggestionState, fullKm: Double, gasKm: Double, gasReserveKm: Double,
            mixed: MixedFuelPlan? = null, tripKm: Double = 500.0, reserveFuel: ReserveFuelRequest? = null,
        ) = PredictiveCngSuggestion(
            state = state,
            departureAt = OffsetDateTime.parse("2026-12-26T10:00:00+01:00"),
            maximumDetourMinutes = 10.0,
            baseRoute = leg(at(0), at(tripKm)),
            rangeBasis = PredictiveRangeBasis(fullKm, gasKm, gasReserveKm, gasKm - gasReserveKm, tripKm,
                (tripKm - gasKm + gasReserveKm).coerceAtLeast(0.0), tripKm <= gasKm - gasReserveKm,
                "caller_estimated_remaining_range"),
            candidates = emptyList(), itinerary = null, mixedFuelPlan = mixed, reserveFuel = reserveFuel,
        )

        /** A proposal with the given stops; the ranges on its legs are not what the app relies on. */
        fun mixedPlan(reserveFuel: ReserveFuelRequest, vararg stops: Pair<SelectedCngStop, Int>): MixedFuelPlan {
            val leg = MixedFuelLeg(1_000.0, 60.0, 0.0, 50.0, 49.0, 50.0, 50.0)
            return MixedFuelPlan(
                reserveFuel = reserveFuel,
                stops = stops.mapIndexed { index, (stop, insertionLeg) ->
                    MixedFuelStop(index + 1, stop, leg, insertionLeg)
                },
                destinationLeg = leg,
                destinationEta = OffsetDateTime.parse("2026-12-26T15:00:00+01:00"),
                reserveFuelDistanceMeters = 0.0,
                totalDistanceMeters = 1_000.0 * (stops.size + 1),
                totalDurationSeconds = 60.0 * (stops.size + 1),
                totalTripDurationSeconds = 60.0 * (stops.size + 1),
            )
        }
    }
}
