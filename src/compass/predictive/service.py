import heapq
from dataclasses import dataclass, replace
from datetime import datetime, timedelta
from itertools import count

from sqlalchemy.orm import Session
from starlette.concurrency import run_in_threadpool

from compass.candidates.domain import (
    CorridorCandidateResult,
    CorridorPolicy,
    SpatialCandidate,
    SpatialPruningMetrics,
)
from compass.detours.domain import (
    EligibleDetourCandidate,
    NetworkCostBasis,
    NetworkDetourPolicy,
    NetworkDetourResult,
    NetworkEvaluationMetrics,
)
from compass.detours.service import evaluate_cng_detours
from compass.navigation.domain import DEFAULT_CNG_REFUEL_DWELL_SECONDS
from compass.predictive.domain import (
    MAX_CNG_ITINERARY_STOPS,
    GasolineFallback,
    PredictiveCandidatesRequest,
    PredictiveCandidatesResult,
    PredictiveDestinationLeg,
    PredictiveItinerary,
    PredictiveItineraryStop,
    PredictiveRangeBasis,
    PredictiveRankedCandidate,
    PredictiveReachabilityMetrics,
    PredictiveSuggestionState,
)
from compass.ranking.domain import CandidateEnrichment, RankingPolicy
from compass.ranking.opening_hours import evaluate_opening_hours
from compass.ranking.service import (
    evaluate_price,
    load_candidate_enrichments,
    rank_network_candidates,
)
from compass.routing.domain import (
    BaseRoute,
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
class _MatrixStats:
    calls: int = 0
    fallback_splits: int = 0
    location_failures: int = 0

    def __add__(self, other: "_MatrixStats") -> "_MatrixStats":
        return _MatrixStats(
            calls=self.calls + other.calls,
            fallback_splits=self.fallback_splits + other.fallback_splits,
            location_failures=self.location_failures + other.location_failures,
        )


@dataclass(frozen=True, slots=True)
class _Path:
    candidate_indexes: tuple[int, ...]
    leg_costs: tuple[MatrixCost, ...]
    destination_cost: MatrixCost
    labels_explored: int


async def evaluate_predictive_cng_candidates(
    session: Session,
    provider: RoutingProvider,
    request: PredictiveCandidatesRequest,
    *,
    corridor_policy: CorridorPolicy,
    detour_policy: NetworkDetourPolicy,
    ranking_policy: RankingPolicy,
    max_route_geometry_points: int,
    cost_basis: NetworkCostBasis | None = None,
    dwell_seconds_per_refueling_stop: int = DEFAULT_CNG_REFUEL_DWELL_SECONDS,
    base_route: BaseRoute | None = None,
    waypoint_route: WaypointRoute | None = None,
    mandatory_waypoints: tuple[Coordinate, ...] = (),
) -> PredictiveCandidatesResult:
    if dwell_seconds_per_refueling_stop < 0:
        raise ValueError("refuelling dwell must not be negative")
    remaining_range_km = request.estimated_remaining_cng_range_km
    reserve_range_km = request.reserve_cng_range_km
    effective_range_km = (
        request.ranked_request.network_request.corridor_request.effective_cng_range_km
    )
    first_usable_range_km = remaining_range_km - reserve_range_km
    full_usable_range_km = effective_range_km - reserve_range_km
    network_request = request.ranked_request.network_request
    configured_cost_basis = cost_basis or NetworkCostBasis()
    if base_route is None:
        base_route = await provider.route(network_request.corridor_request.route)
    remaining_route_km = base_route.distance_meters / 1_000
    destination_reachable = remaining_route_km <= first_usable_range_km

    if destination_reachable:
        network = _skipped_network_result(
            base_route=base_route,
            request=request,
            corridor_policy=corridor_policy,
            detour_policy=detour_policy,
            cost_basis=configured_cost_basis,
        )
        enrichments: dict[int, CandidateEnrichment] = {}
    else:
        network = await evaluate_cng_detours(
            session,
            provider,
            network_request,
            corridor_policy=corridor_policy,
            detour_policy=detour_policy,
            max_route_geometry_points=max_route_geometry_points,
            base_route=base_route,
            cost_basis=configured_cost_basis,
            waypoint_route=waypoint_route,
            mandatory_waypoints=mandatory_waypoints,
        )
        enrichments = {}

    first_reachable = tuple(
        candidate
        for candidate in network.candidates
        if candidate.distance_from_previous_waypoint_meters <= first_usable_range_km * 1_000
    )
    if first_reachable:
        enrichments = await run_in_threadpool(
            load_candidate_enrichments,
            session,
            (candidate.station.station_id for candidate in network.candidates),
            fuel_type=network_request.corridor_request.fuel_type,
        )
    first_eligible = tuple(
        candidate
        for candidate in first_reachable
        if _station_is_allowed(
            candidate.station,
            candidate.station_eta,
            enrichments,
            ranking_policy,
            include_closed=request.ranked_request.include_closed,
        )
    )

    path: _Path | None = None
    matrix_stats = _MatrixStats()
    if not destination_reachable and first_eligible:
        path = _one_stop_path(first_eligible, network.candidates, full_usable_range_km)
        if path is None and len(network.candidates) > 1:
            pairwise_costs, matrix_stats = await _pairwise_candidate_costs(
                provider,
                network.candidates,
                costing=network_request.corridor_request.route.costing,
                batch_size=detour_policy.matrix_batch_size,
                departure_at=network_request.departure_at,
                allow_highways=network_request.corridor_request.route.allow_highways,
                waypoint_route=waypoint_route,
            )
            path = _search_complete_itinerary(
                candidates=network.candidates,
                first_eligible=first_eligible,
                pairwise_costs=pairwise_costs,
                departure_at=network_request.departure_at,
                full_usable_range_km=full_usable_range_km,
                enrichments=enrichments,
                ranking_policy=ranking_policy,
                include_closed=request.ranked_request.include_closed,
                dwell_seconds_per_refueling_stop=dwell_seconds_per_refueling_stop,
                waypoint_route=waypoint_route,
            )

    selected_first = network.candidates[path.candidate_indexes[0]] if path is not None else None
    ranking_candidates = (
        (selected_first,)
        if selected_first is not None
        else (first_reachable if first_reachable and not first_eligible else ())
    )
    exposed_network = replace(
        network,
        candidates=ranking_candidates,
    )
    ranking = rank_network_candidates(
        session,
        exposed_network,
        include_closed=request.ranked_request.include_closed,
        ranking_policy=ranking_policy,
        enrichments=enrichments,
        enrichment_queries=(1 if first_reachable else 0),
    )
    candidates = tuple(
        PredictiveRankedCandidate(
            ranked=candidate,
            estimated_remaining_range_at_arrival_km=(
                remaining_range_km - candidate.detour.distance_from_previous_waypoint_meters / 1_000
            ),
            reserve_margin_at_arrival_km=(
                first_usable_range_km
                - candidate.detour.distance_from_previous_waypoint_meters / 1_000
            ),
        )
        for candidate in ranking.candidates
    )
    itinerary = (
        _build_itinerary(
            path,
            network.candidates,
            request,
            enrichments,
            ranking_policy,
            dwell_seconds_per_refueling_stop,
        )
        if path is not None
        else None
    )
    gasoline_fallback = (
        _build_gasoline_fallback(
            request=request,
            remaining_route_km=remaining_route_km,
            usable_cng_range_km=first_usable_range_km,
        )
        if not destination_reachable and itinerary is None
        else None
    )

    suggestion_state: PredictiveSuggestionState
    if destination_reachable:
        suggestion_state = "not_needed"
    elif gasoline_fallback is not None:
        suggestion_state = "gasoline_fallback"
    elif not first_reachable:
        suggestion_state = "no_reachable_station"
    elif not first_eligible:
        suggestion_state = "no_eligible_station"
    elif itinerary is None:
        suggestion_state = "no_complete_itinerary"
    else:
        suggestion_state = "suggested"

    return PredictiveCandidatesResult(
        suggestion_state=suggestion_state,
        range_basis=PredictiveRangeBasis(
            effective_cng_range_km=effective_range_km,
            estimated_remaining_cng_range_km=remaining_range_km,
            reserve_cng_range_km=reserve_range_km,
            usable_range_before_reserve_km=first_usable_range_km,
            remaining_route_distance_km=remaining_route_km,
            range_shortfall_to_destination_km=max(0.0, remaining_route_km - first_usable_range_km),
            destination_reachable_with_reserve=destination_reachable,
        ),
        reachability=PredictiveReachabilityMetrics(
            detour_eligible_candidate_count=len(network.candidates),
            reachable_before_reserve_count=len(first_reachable),
            excluded_unreachable_before_reserve_count=(
                0 if destination_reachable else len(network.candidates) - len(first_reachable)
            ),
            ranked_reachable_candidate_count=len(candidates),
            furthest_reachable_route_fraction=(
                max(candidate.station.route_fraction for candidate in first_reachable)
                if first_reachable
                else None
            ),
            evaluation_skipped_destination_reachable=destination_reachable,
            pairwise_matrix_calls=matrix_stats.calls,
            pairwise_matrix_fallback_splits=matrix_stats.fallback_splits,
            pairwise_matrix_location_failures=matrix_stats.location_failures,
            itinerary_search_labels=(path.labels_explored if path is not None else 0),
        ),
        ranking_result=ranking,
        candidates=candidates,
        itinerary=itinerary,
        gasoline_fallback=gasoline_fallback,
    )


def _build_gasoline_fallback(
    *,
    request: PredictiveCandidatesRequest,
    remaining_route_km: float,
    usable_cng_range_km: float,
) -> GasolineFallback | None:
    remaining_gasoline_km = request.estimated_remaining_gasoline_range_km
    reserve_gasoline_km = request.reserve_gasoline_range_km
    if remaining_gasoline_km is None or reserve_gasoline_km is None:
        return None
    usable_gasoline_km = remaining_gasoline_km - reserve_gasoline_km
    required_gasoline_km = max(0.0, remaining_route_km - usable_cng_range_km)
    if required_gasoline_km > usable_gasoline_km:
        return None
    return GasolineFallback(
        estimated_remaining_gasoline_range_km=remaining_gasoline_km,
        reserve_gasoline_range_km=reserve_gasoline_km,
        usable_gasoline_range_km=usable_gasoline_km,
        cng_range_used_before_switch_km=min(remaining_route_km, usable_cng_range_km),
        required_gasoline_range_km=required_gasoline_km,
        gasoline_margin_at_destination_km=usable_gasoline_km - required_gasoline_km,
    )


def _station_is_allowed(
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


def _one_stop_path(
    first_eligible: tuple[EligibleDetourCandidate, ...],
    all_candidates: tuple[EligibleDetourCandidate, ...],
    full_usable_range_km: float,
) -> _Path | None:
    index_by_station = {
        candidate.station.station_id: index for index, candidate in enumerate(all_candidates)
    }
    viable = [
        candidate
        for candidate in first_eligible
        if candidate.station_to_destination_distance_meters <= full_usable_range_km * 1_000
    ]
    if not viable:
        return None
    selected = min(
        viable,
        key=lambda candidate: (
            candidate.route_via_station_duration_seconds,
            candidate.detour_duration_seconds,
            candidate.station.station_id,
        ),
    )
    return _Path(
        candidate_indexes=(index_by_station[selected.station.station_id],),
        leg_costs=(
            MatrixCost(
                selected.distance_from_previous_waypoint_meters,
                selected.duration_from_previous_waypoint_seconds,
            ),
        ),
        destination_cost=MatrixCost(
            selected.station_to_destination_distance_meters,
            selected.station_to_destination_duration_seconds,
        ),
        labels_explored=len(viable),
    )


def _search_complete_itinerary(
    *,
    candidates: tuple[EligibleDetourCandidate, ...],
    first_eligible: tuple[EligibleDetourCandidate, ...],
    pairwise_costs: tuple[tuple[MatrixCost | None, ...], ...],
    departure_at: datetime,
    full_usable_range_km: float,
    enrichments: dict[int, CandidateEnrichment],
    ranking_policy: RankingPolicy,
    include_closed: bool,
    dwell_seconds_per_refueling_stop: int,
    waypoint_route: WaypointRoute | None = None,
) -> _Path | None:
    index_by_station = {
        candidate.station.station_id: index for index, candidate in enumerate(candidates)
    }
    serial = count()
    queue: list[tuple[int, float, int, tuple[int, ...], tuple[MatrixCost, ...]]] = []
    for candidate in first_eligible:
        index = index_by_station[candidate.station.station_id]
        edge = MatrixCost(
            candidate.distance_from_previous_waypoint_meters,
            candidate.duration_from_previous_waypoint_seconds,
        )
        heapq.heappush(queue, (1, edge.duration_seconds, next(serial), (index,), (edge,)))

    labels_explored = 0
    full_usable_meters = full_usable_range_km * 1_000
    while queue:
        stop_count, elapsed_seconds, _, path, leg_costs = heapq.heappop(queue)
        labels_explored += 1
        current_index = path[-1]
        current = candidates[current_index]
        destination_cost = MatrixCost(
            current.station_to_destination_distance_meters,
            current.station_to_destination_duration_seconds,
        )
        if destination_cost.distance_meters <= full_usable_meters:
            return _Path(path, leg_costs, destination_cost, labels_explored)
        if stop_count >= MAX_CNG_ITINERARY_STOPS:
            continue

        current_remaining_distance = current.station_to_destination_distance_meters
        for next_index, edge in enumerate(pairwise_costs[current_index]):
            if edge is None or edge.distance_meters > full_usable_meters:
                continue
            if next_index in path:
                continue
            next_candidate = candidates[next_index]
            # A refuelling chain must make real road-network progress toward the
            # destination.  Route projection fractions are retained only as a
            # spatial diagnostic; they are not a reachability decision input.
            if waypoint_route is not None and (
                next_candidate.itinerary_leg_index
                < current.itinerary_leg_index
                or (
                    next_candidate.itinerary_leg_index
                    == current.itinerary_leg_index
                    and next_candidate.station.route_fraction
                    <= current.station.route_fraction
                )
            ):
                continue
            if (
                next_candidate.station_to_destination_distance_meters
                >= current_remaining_distance - 1.0
            ):
                continue
            next_elapsed = (
                elapsed_seconds + dwell_seconds_per_refueling_stop + edge.duration_seconds
            )
            arrival_at = departure_at + timedelta(seconds=next_elapsed)
            if not _station_is_allowed(
                next_candidate.station,
                arrival_at,
                enrichments,
                ranking_policy,
                include_closed=include_closed,
            ):
                continue
            heapq.heappush(
                queue,
                (
                    stop_count + 1,
                    next_elapsed,
                    next(serial),
                    (*path, next_index),
                    (*leg_costs, edge),
                ),
            )
    return None


def _build_itinerary(
    path: _Path,
    candidates: tuple[EligibleDetourCandidate, ...],
    request: PredictiveCandidatesRequest,
    enrichments: dict[int, CandidateEnrichment],
    ranking_policy: RankingPolicy,
    dwell_seconds_per_refueling_stop: int,
) -> PredictiveItinerary:
    departure_at = request.ranked_request.network_request.departure_at
    remaining_range_km = request.estimated_remaining_cng_range_km
    reserve_range_km = request.reserve_cng_range_km
    effective_range_km = (
        request.ranked_request.network_request.corridor_request.effective_cng_range_km
    )
    elapsed_seconds = 0.0
    stops: list[PredictiveItineraryStop] = []
    for position, (candidate_index, leg_cost) in enumerate(
        zip(path.candidate_indexes, path.leg_costs, strict=True),
        start=1,
    ):
        candidate = candidates[candidate_index]
        available_range_km = remaining_range_km if position == 1 else effective_range_km
        remaining_at_arrival = available_range_km - leg_cost.distance_meters / 1_000
        elapsed_seconds += leg_cost.duration_seconds
        arrival_at = departure_at + timedelta(seconds=elapsed_seconds)
        enrichment = enrichments.get(candidate.station.station_id, CandidateEnrichment())
        opening = evaluate_opening_hours(
            enrichment.opening_hours,
            eta=arrival_at,
            latitude=candidate.station.latitude,
            longitude=candidate.station.longitude,
            timezone_name=ranking_policy.opening_hours_timezone,
            country=ranking_policy.opening_hours_country,
            source_confidence=enrichment.osm_match_confidence,
        )
        stops.append(
            PredictiveItineraryStop(
                sequence=position,
                station=candidate.station,
                arrival_at=arrival_at,
                leg_distance_meters=leg_cost.distance_meters,
                leg_duration_seconds=leg_cost.duration_seconds,
                available_range_at_departure_km=available_range_km,
                estimated_remaining_range_at_arrival_km=remaining_at_arrival,
                reserve_margin_at_arrival_km=remaining_at_arrival - reserve_range_km,
                opening=opening,
                phone=enrichment.phone,
                brand=enrichment.brand,
                operator=enrichment.operator,
                osm_match_confidence=enrichment.osm_match_confidence,
                price=evaluate_price(
                    enrichment.current_price,
                    eta=arrival_at,
                    freshness_seconds=ranking_policy.price_freshness_seconds,
                ),
                insertion_leg_index=candidate.itinerary_leg_index,
                dwell_time_seconds=dwell_seconds_per_refueling_stop,
            )
        )
        elapsed_seconds += dwell_seconds_per_refueling_stop

    destination_remaining = effective_range_km - path.destination_cost.distance_meters / 1_000
    total_duration = (
        sum(cost.duration_seconds for cost in path.leg_costs)
        + path.destination_cost.duration_seconds
    )
    total_dwell = len(stops) * dwell_seconds_per_refueling_stop
    destination_leg = PredictiveDestinationLeg(
        distance_meters=path.destination_cost.distance_meters,
        duration_seconds=path.destination_cost.duration_seconds,
        available_range_at_departure_km=effective_range_km,
        estimated_remaining_range_at_arrival_km=destination_remaining,
        reserve_margin_at_arrival_km=destination_remaining - reserve_range_km,
        destination_eta=departure_at + timedelta(seconds=total_duration + total_dwell),
    )
    return PredictiveItinerary(
        stops=tuple(stops),
        destination_leg=destination_leg,
        total_distance_meters=(
            sum(cost.distance_meters for cost in path.leg_costs)
            + path.destination_cost.distance_meters
        ),
        total_duration_seconds=total_duration,
        total_refueling_dwell_seconds=total_dwell,
        total_trip_duration_seconds=total_duration + total_dwell,
    )


async def _pairwise_candidate_costs(
    provider: RoutingProvider,
    candidates: tuple[EligibleDetourCandidate, ...],
    *,
    costing: str,
    batch_size: int,
    departure_at: datetime,
    allow_highways: bool,
    waypoint_route: WaypointRoute | None = None,
) -> tuple[tuple[tuple[MatrixCost | None, ...], ...], _MatrixStats]:
    coordinates = tuple(
        Coordinate(candidate.station.latitude, candidate.station.longitude)
        for candidate in candidates
    )
    rows: list[list[MatrixCost | None]] = [[None for _ in candidates] for _ in candidates]
    stats = _MatrixStats()
    for source_start in range(0, len(candidates), batch_size):
        source_end = min(source_start + batch_size, len(candidates))
        for target_start in range(0, len(candidates), batch_size):
            target_end = min(target_start + batch_size, len(candidates))
            block, block_stats = await _matrix_block(
                provider,
                coordinates[source_start:source_end],
                coordinates[target_start:target_end],
                costing=costing,
                departure_at=departure_at,
                allow_highways=allow_highways,
            )
            stats += block_stats
            for relative_source, block_row in enumerate(block):
                rows[source_start + relative_source][target_start:target_end] = block_row
    if waypoint_route is not None:
        for source_index, source in enumerate(candidates):
            source_leg = source.itinerary_leg_index
            source_to_leg_end_distance = (
                source.station_to_destination_distance_meters
                - sum(
                    leg.distance_meters
                    for leg in waypoint_route.legs[source_leg + 1 :]
                )
            )
            source_to_leg_end_duration = (
                source.station_to_destination_duration_seconds
                - sum(
                    leg.duration_seconds
                    for leg in waypoint_route.legs[source_leg + 1 :]
                )
            )
            for target_index, target in enumerate(candidates):
                target_leg = target.itinerary_leg_index
                if target_leg < source_leg or (
                    target_leg == source_leg
                    and target.station.route_fraction <= source.station.route_fraction
                ):
                    rows[source_index][target_index] = None
                    continue
                if target_leg == source_leg:
                    continue
                target_prefix_distance = sum(
                    leg.distance_meters for leg in waypoint_route.legs[:target_leg]
                )
                target_prefix_duration = sum(
                    leg.duration_seconds for leg in waypoint_route.legs[:target_leg]
                )
                target_from_leg_start_distance = (
                    target.distance_from_previous_waypoint_meters - target_prefix_distance
                )
                target_from_leg_start_duration = (
                    target.duration_from_previous_waypoint_seconds - target_prefix_duration
                )
                between_distance = sum(
                    leg.distance_meters
                    for leg in waypoint_route.legs[source_leg + 1 : target_leg]
                )
                between_duration = sum(
                    leg.duration_seconds
                    for leg in waypoint_route.legs[source_leg + 1 : target_leg]
                )
                rows[source_index][target_index] = MatrixCost(
                    distance_meters=(
                        source_to_leg_end_distance
                        + between_distance
                        + target_from_leg_start_distance
                    ),
                    duration_seconds=(
                        source_to_leg_end_duration
                        + between_duration
                        + target_from_leg_start_duration
                    ),
                )
    return tuple(tuple(row) for row in rows), stats


async def _matrix_block(
    provider: RoutingProvider,
    sources: tuple[Coordinate, ...],
    targets: tuple[Coordinate, ...],
    *,
    costing: str,
    departure_at: datetime,
    allow_highways: bool,
) -> tuple[tuple[tuple[MatrixCost | None, ...], ...], _MatrixStats]:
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
            return ((None,),), _MatrixStats(calls=1, location_failures=1)
        if len(sources) >= len(targets) and len(sources) > 1:
            split_at = len(sources) // 2
            left, left_stats = await _matrix_block(
                provider,
                sources[:split_at],
                targets,
                costing=costing,
                departure_at=departure_at,
                allow_highways=allow_highways,
            )
            right, right_stats = await _matrix_block(
                provider,
                sources[split_at:],
                targets,
                costing=costing,
                departure_at=departure_at,
                allow_highways=allow_highways,
            )
            return (
                left + right,
                _MatrixStats(calls=1, fallback_splits=1) + left_stats + right_stats,
            )
        split_at = len(targets) // 2
        left, left_stats = await _matrix_block(
            provider,
            sources,
            targets[:split_at],
            costing=costing,
            departure_at=departure_at,
            allow_highways=allow_highways,
        )
        right, right_stats = await _matrix_block(
            provider,
            sources,
            targets[split_at:],
            costing=costing,
            departure_at=departure_at,
            allow_highways=allow_highways,
        )
        return (
            tuple(left_row + right_row for left_row, right_row in zip(left, right, strict=True)),
            _MatrixStats(calls=1, fallback_splits=1) + left_stats + right_stats,
        )
    if not isinstance(result, MatrixResult):
        raise RoutingProviderError("Routing provider returned an invalid matrix result")
    if len(result.costs) != len(sources) or any(len(row) != len(targets) for row in result.costs):
        raise RoutingProviderError("Routing provider returned an invalid matrix shape")
    return result.costs, _MatrixStats(calls=1)


def _skipped_network_result(
    *,
    base_route: BaseRoute,
    request: PredictiveCandidatesRequest,
    corridor_policy: CorridorPolicy,
    detour_policy: NetworkDetourPolicy,
    cost_basis: NetworkCostBasis | None = None,
) -> NetworkDetourResult:
    network_request = request.ranked_request.network_request
    corridor_request = network_request.corridor_request
    # The early not-needed decision deliberately avoids querying station inventory. Zero
    # counts below mean "not evaluated" and are paired with the explicit reachability flag.
    spatial = CorridorCandidateResult(
        base_route=base_route,
        corridor=corridor_policy.radius_for(corridor_request.effective_cng_range_km),
        metrics=SpatialPruningMetrics(
            active_station_count=0,
            active_station_with_location_count=0,
            excluded_missing_location_count=0,
            corridor_candidate_count=0,
            returned_candidate_count=0,
            pruned_with_location_count=0,
            reduction_ratio=0,
            candidate_limit_applied=False,
        ),
        candidates=(),
    )
    return NetworkDetourResult(
        spatial_result=spatial,
        maximum_detour_seconds=network_request.maximum_detour_seconds,
        departure_at=network_request.departure_at,
        cost_basis=cost_basis or NetworkCostBasis(),
        metrics=NetworkEvaluationMetrics(
            spatial_candidate_count=0,
            matrix_candidate_count=0,
            reachable_candidate_count=0,
            unreachable_candidate_count=0,
            eligible_candidate_count=0,
            excluded_by_detour_count=0,
            matrix_batch_size=detour_policy.matrix_batch_size,
            matrix_calls=0,
            matrix_fallback_splits=0,
            matrix_location_failures=0,
        ),
        candidates=(),
    )
