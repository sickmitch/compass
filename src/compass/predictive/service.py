import logging
import time
from dataclasses import replace
from datetime import timedelta

from sqlalchemy.orm import Session

from compass.candidates.domain import (
    CorridorCandidateResult,
    CorridorPolicy,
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
from compass.fuels import GAS_FUELS
from compass.navigation.domain import DEFAULT_CNG_REFUEL_DWELL_SECONDS
from compass.predictive.domain import (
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
from compass.predictive.itinerary_search import (
    ItinerarySearchLimits,
    LegCosts,
    search_itinerary,
)
from compass.predictive.legs import (
    ItineraryPath,
    MatrixStats,
    station_is_allowed,
)
from compass.predictive.mixed_domain import ReserveFuel
from compass.predictive.mixed_fuel import (
    MixedFuelOutcome,
    MixedFuelPolicy,
    PrimaryFuel,
    plan_mixed_fuel_trip,
)
from compass.queries import run_query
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
    RoutingProvider,
    WaypointRoute,
)

LOGGER = logging.getLogger("compass.predictive")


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
    search_limits: ItinerarySearchLimits | None = None,
    mixed_fuel_policy: MixedFuelPolicy | None = None,
) -> PredictiveCandidatesResult:
    if dwell_seconds_per_refueling_stop < 0:
        raise ValueError("refuelling dwell must not be negative")
    started = time.perf_counter()
    reserve_fuel = request.reserve_fuel
    if reserve_fuel is not None and mixed_fuel_policy is None:
        raise ValueError("a reserve fuel requires its policy")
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
    routed = time.perf_counter()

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
    detoured = time.perf_counter()
    waypoint_dwell: tuple[float, ...] = ()
    if reserve_fuel is not None and reserve_fuel.refuel_waypoint_indexes:
        network, waypoint_dwell = _with_waypoint_dwell(
            network, reserve_fuel, len(mandatory_waypoints), dwell_seconds_per_refueling_stop
        )

    first_reachable = tuple(
        candidate
        for candidate in network.candidates
        if candidate.distance_from_previous_waypoint_meters <= first_usable_range_km * 1_000
    )
    needs_enrichments = bool(first_reachable) or (
        reserve_fuel is not None and bool(network.candidates)
    )
    if needs_enrichments:
        enrichments = await run_query(
            session,
            load_candidate_enrichments,
            (candidate.station.station_id for candidate in network.candidates),
            fuel_type=network_request.corridor_request.fuel_type,
        )
    first_eligible = tuple(
        candidate
        for candidate in first_reachable
        if station_is_allowed(
            candidate.station,
            candidate.station_eta,
            enrichments,
            ranking_policy,
            include_closed=request.ranked_request.include_closed,
        )
    )

    path: ItineraryPath | None = None
    matrix_stats = MatrixStats()
    liquid_fuel = network_request.corridor_request.fuel_type not in GAS_FUELS
    search_exhausted = True
    labels_explored = 0
    costs: LegCosts | None = None
    if reserve_fuel is not None and not destination_reachable:
        # Both searches share these costs, so the range covers the longest leg of either.
        costs = LegCosts(
            provider,
            network.candidates,
            range_meters=1_000 * (full_usable_range_km + max(
                reserve_fuel.usable_range_km, reserve_fuel.full_usable_range_km or 0.0
            )),
            closing_meters=1_000 * full_usable_range_km,
            costing=network_request.corridor_request.route.costing,
            batch_size=detour_policy.matrix_batch_size,
            departure_at=network_request.departure_at,
            allow_highways=network_request.corridor_request.route.allow_highways,
            optimize_for=network_request.corridor_request.route.optimize_for,
            waypoint_route=waypoint_route,
            refuelling_waypoints=frozenset(reserve_fuel.refuel_waypoint_indexes),
        )
    if not destination_reachable and first_eligible:
        if not liquid_fuel:
            path = _one_stop_path(first_eligible, network.candidates, full_usable_range_km)
        if path is None:
            limits = search_limits or ItinerarySearchLimits()
            search = await search_itinerary(
                provider,
                candidates=network.candidates,
                first_eligible=first_eligible,
                departure_at=network_request.departure_at,
                full_usable_range_km=full_usable_range_km,
                enrichments=enrichments,
                ranking_policy=ranking_policy,
                include_closed=request.ranked_request.include_closed,
                dwell_seconds_per_refueling_stop=dwell_seconds_per_refueling_stop,
                costing=network_request.corridor_request.route.costing,
                batch_size=detour_policy.matrix_batch_size,
                allow_highways=network_request.corridor_request.route.allow_highways,
                optimize_for=network_request.corridor_request.route.optimize_for,
                waypoint_route=waypoint_route,
                limits=limits if liquid_fuel else replace(limits, matrix_calls=None),
                earliest_last_stop=not liquid_fuel,
                costs=costs,
                waypoint_dwell_seconds=waypoint_dwell,
            )
            path, matrix_stats = search.path, search.matrix_stats
            search_exhausted, labels_explored = search.exhausted, search.labels_explored

    mixed: MixedFuelOutcome | None = None
    if costs is not None and path is None:
        assert reserve_fuel is not None and mixed_fuel_policy is not None
        mixed = await plan_mixed_fuel_trip(
            session,
            provider,
            primary=PrimaryFuel(remaining_range_km, reserve_range_km, effective_range_km),
            reserve=reserve_fuel,
            network_request=network_request,
            network=network,
            costs=costs,
            enrichments=enrichments,
            primary_ranking_policy=ranking_policy,
            policy=mixed_fuel_policy,
            detour_policy=detour_policy,
            max_route_geometry_points=max_route_geometry_points,
            include_closed=request.ranked_request.include_closed,
            dwell_seconds_per_refueling_stop=dwell_seconds_per_refueling_stop,
            base_route=base_route,
            waypoint_route=waypoint_route,
            mandatory_waypoints=mandatory_waypoints,
        )
        matrix_stats = costs.stats
        labels_explored += mixed.labels_explored
    has_mixed_plan = mixed is not None and mixed.plan is not None

    selected_first = network.candidates[path.candidate_indexes[0]] if path is not None else None
    ranking_candidates = (
        (selected_first,)
        if selected_first is not None
        else (
            first_reachable
            if first_reachable and not first_eligible and not has_mixed_plan
            else ()
        )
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
        enrichment_queries=(1 if needs_enrichments else 0),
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
            waypoint_dwell,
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
    elif itinerary is not None:
        suggestion_state = "suggested"
    elif has_mixed_plan:
        suggestion_state = "mixed_fuel"
    elif (mixed is not None and not mixed.failure_proven) or (
        liquid_fuel
        and not _failure_is_proven(
            network, first_leg_only=not first_eligible, search_exhausted=search_exhausted
        )
    ):
        suggestion_state = "search_incomplete"
    elif not first_reachable:
        suggestion_state = "no_reachable_station"
    elif not first_eligible:
        suggestion_state = "no_eligible_station"
    else:
        suggestion_state = "no_complete_itinerary"

    LOGGER.info(
        "plan computed: %s %s in %.2f s, route %.2f s, detours of %d stations %.2f s with "
        "%d matrices, stops among %d stations %.2f s with %d matrices",
        network_request.corridor_request.fuel_type.value,
        suggestion_state,
        time.perf_counter() - started,
        routed - started,
        network.metrics.matrix_candidate_count,
        detoured - routed,
        network.metrics.matrix_calls,
        len(network.candidates),
        time.perf_counter() - detoured,
        matrix_stats.calls,
    )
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
            itinerary_search_labels=(
                path.labels_explored if path is not None else labels_explored
            ),
        ),
        ranking_result=ranking,
        candidates=candidates,
        itinerary=itinerary,
        gasoline_fallback=gasoline_fallback,
        mixed_fuel_plan=mixed.plan if mixed is not None else None,
    )


def _with_waypoint_dwell(
    network: NetworkDetourResult,
    reserve_fuel: ReserveFuel,
    waypoint_count: int,
    dwell_seconds: int,
) -> tuple[NetworkDetourResult, tuple[float, ...]]:
    """Delay arrivals by the time the driver spends filling the reserve tank at waypoints."""
    before_leg = tuple(
        float(dwell_seconds * sum(index < leg for index in reserve_fuel.refuel_waypoint_indexes))
        for leg in range(waypoint_count + 1)
    )
    return replace(network, candidates=tuple(
        replace(
            candidate,
            station_eta=candidate.station_eta
            + timedelta(seconds=before_leg[candidate.itinerary_leg_index]),
            destination_eta=candidate.destination_eta + timedelta(seconds=before_leg[-1]),
        )
        for candidate in network.candidates
    )), before_leg


def _failure_is_proven(
    network: NetworkDetourResult, *, first_leg_only: bool, search_exhausted: bool
) -> bool:
    """Whether a missing plan reflects the station inventory and not a search limit."""
    spatial = network.spatial_result
    if not spatial.metrics.candidate_limit_applied:
        return search_exhausted
    return first_leg_only and spatial.first_leg_complete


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


def _one_stop_path(
    first_eligible: tuple[EligibleDetourCandidate, ...],
    all_candidates: tuple[EligibleDetourCandidate, ...],
    full_usable_range_km: float,
) -> ItineraryPath | None:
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
    return ItineraryPath(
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


def _build_itinerary(
    path: ItineraryPath,
    candidates: tuple[EligibleDetourCandidate, ...],
    request: PredictiveCandidatesRequest,
    enrichments: dict[int, CandidateEnrichment],
    ranking_policy: RankingPolicy,
    dwell_seconds_per_refueling_stop: int,
    waypoint_dwell: tuple[float, ...] = (),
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
        arrival_at = departure_at + timedelta(seconds=elapsed_seconds + (
            waypoint_dwell[candidate.itinerary_leg_index] if waypoint_dwell else 0.0
        ))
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
    total_waypoint_dwell = waypoint_dwell[-1] if waypoint_dwell else 0
    total_dwell = len(stops) * dwell_seconds_per_refueling_stop + total_waypoint_dwell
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
        waypoint_dwell_seconds=total_waypoint_dwell,
    )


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
