"""Road costs and arrival policy shared by the refuelling itinerary searches."""

from dataclasses import dataclass
from datetime import datetime

from compass.candidates.domain import SpatialCandidate
from compass.detours.domain import EligibleDetourCandidate
from compass.ranking.domain import CandidateEnrichment, RankingPolicy
from compass.ranking.opening_hours import evaluate_opening_hours
from compass.routing.domain import (
    Coordinate,
    MatrixCost,
    MatrixLocationError,
    MatrixRequest,
    MatrixResult,
    RoutingProvider,
    RoutingProviderError,
    WaypointRoute,
)


@dataclass(frozen=True, slots=True)
class MatrixStats:
    calls: int = 0
    fallback_splits: int = 0
    location_failures: int = 0

    def __add__(self, other: "MatrixStats") -> "MatrixStats":
        return MatrixStats(
            calls=self.calls + other.calls,
            fallback_splits=self.fallback_splits + other.fallback_splits,
            location_failures=self.location_failures + other.location_failures,
        )


@dataclass(frozen=True, slots=True)
class ItineraryPath:
    candidate_indexes: tuple[int, ...]
    leg_costs: tuple[MatrixCost, ...]
    destination_cost: MatrixCost
    labels_explored: int


def station_is_allowed(
    station: SpatialCandidate,
    arrival_at: datetime,
    enrichments: dict[int, CandidateEnrichment],
    ranking_policy: RankingPolicy,
    *,
    include_closed: bool,
) -> bool:
    if include_closed:
        return True
    enrichment = enrichments.get(station.station_id, CandidateEnrichment())
    opening = evaluate_opening_hours(
        enrichment.opening_hours,
        eta=arrival_at,
        latitude=station.latitude,
        longitude=station.longitude,
        timezone_name=ranking_policy.opening_hours_timezone,
        country=ranking_policy.opening_hours_country,
        source_confidence=enrichment.osm_match_confidence,
    )
    return opening.state != "closed"


def follows_waypoint_order(
    source: EligibleDetourCandidate, target: EligibleDetourCandidate
) -> bool:
    """Whether target comes after source on an itinerary with mandatory waypoints."""
    return (target.itinerary_leg_index, target.station.route_fraction) > (
        source.itinerary_leg_index, source.station.route_fraction
    )


def cross_leg_cost(
    source: EligibleDetourCandidate,
    target: EligibleDetourCandidate,
    waypoint_route: WaypointRoute,
) -> MatrixCost:
    """Cost between stations on different legs, through every mandatory waypoint between them."""
    source_leg, target_leg = source.itinerary_leg_index, target.itinerary_leg_index
    after_source = waypoint_route.legs[source_leg + 1 :]
    before_target = waypoint_route.legs[:target_leg]
    between = waypoint_route.legs[source_leg + 1 : target_leg]
    return MatrixCost(
        distance_meters=(
            source.station_to_destination_distance_meters
            - sum(leg.distance_meters for leg in after_source)
            + sum(leg.distance_meters for leg in between)
            + target.distance_from_previous_waypoint_meters
            - sum(leg.distance_meters for leg in before_target)
        ),
        duration_seconds=(
            source.station_to_destination_duration_seconds
            - sum(leg.duration_seconds for leg in after_source)
            + sum(leg.duration_seconds for leg in between)
            + target.duration_from_previous_waypoint_seconds
            - sum(leg.duration_seconds for leg in before_target)
        ),
    )


async def matrix_block(
    provider: RoutingProvider,
    sources: tuple[Coordinate, ...],
    targets: tuple[Coordinate, ...],
    *,
    costing: str,
    departure_at: datetime,
    allow_highways: bool,
) -> tuple[tuple[tuple[MatrixCost | None, ...], ...], MatrixStats]:
    try:
        result = await provider.matrix(
            MatrixRequest(
                sources=sources,
                targets=targets,
                costing=costing,
                departure_at=departure_at,
                allow_highways=allow_highways,
            )
        )
    except MatrixLocationError:
        if len(sources) == 1 and len(targets) == 1:
            return ((None,),), MatrixStats(calls=1, location_failures=1)
        if len(sources) >= len(targets) and len(sources) > 1:
            split_at = len(sources) // 2
            left, left_stats = await matrix_block(
                provider,
                sources[:split_at],
                targets,
                costing=costing,
                departure_at=departure_at,
                allow_highways=allow_highways,
            )
            right, right_stats = await matrix_block(
                provider,
                sources[split_at:],
                targets,
                costing=costing,
                departure_at=departure_at,
                allow_highways=allow_highways,
            )
            return (
                left + right,
                MatrixStats(calls=1, fallback_splits=1) + left_stats + right_stats,
            )
        split_at = len(targets) // 2
        left, left_stats = await matrix_block(
            provider,
            sources,
            targets[:split_at],
            costing=costing,
            departure_at=departure_at,
            allow_highways=allow_highways,
        )
        right, right_stats = await matrix_block(
            provider,
            sources,
            targets[split_at:],
            costing=costing,
            departure_at=departure_at,
            allow_highways=allow_highways,
        )
        return (
            tuple(left_row + right_row for left_row, right_row in zip(left, right, strict=True)),
            MatrixStats(calls=1, fallback_splits=1) + left_stats + right_stats,
        )
    if not isinstance(result, MatrixResult):
        raise RoutingProviderError("Routing provider returned an invalid matrix result")
    if len(result.costs) != len(sources) or any(len(row) != len(targets) for row in result.costs):
        raise RoutingProviderError("Routing provider returned an invalid matrix shape")
    return result.costs, MatrixStats(calls=1)
