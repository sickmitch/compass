"""Propose a mixed trip when the primary gas alone cannot reach the destination."""

from dataclasses import dataclass, replace
from datetime import timedelta
from itertools import pairwise

from sqlalchemy.orm import Session
from starlette.concurrency import run_in_threadpool

from compass.candidates.domain import CorridorPolicy
from compass.detours.domain import (
    EligibleDetourCandidate,
    NetworkDetourPolicy,
    NetworkDetourRequest,
    NetworkDetourResult,
)
from compass.detours.service import evaluate_cng_detours
from compass.predictive.itinerary_search import LegCosts
from compass.predictive.legs import station_is_allowed
from compass.predictive.mixed_domain import (
    MixedFuelLeg,
    MixedFuelPlan,
    MixedFuelStop,
    ReserveFuel,
)
from compass.predictive.mixed_search import (
    Tanks,
    TripLegs,
    search_mixed_itinerary,
)
from compass.ranking.domain import CandidateEnrichment, RankingPolicy
from compass.ranking.opening_hours import evaluate_opening_hours
from compass.ranking.service import evaluate_price, load_candidate_enrichments
from compass.routing.domain import (
    BaseRoute,
    Coordinate,
    MatrixCost,
    RoutingProvider,
    WaypointRoute,
    with_waypoints,
)


@dataclass(frozen=True, slots=True)
class MixedFuelPolicy:
    """Limits and data rules that apply to the reserve fuel."""

    corridor: CorridorPolicy
    ranking: RankingPolicy
    label_limit: int = 20_000
    matrix_call_limit: int = 60


@dataclass(frozen=True, slots=True)
class MixedFuelOutcome:
    plan: MixedFuelPlan | None
    # Whether a missing plan reflects the station inventory and not a search limit.
    failure_proven: bool
    labels_explored: int


@dataclass(frozen=True, slots=True)
class PrimaryFuel:
    remaining_range_km: float
    reserve_range_km: float
    full_range_km: float


async def plan_mixed_fuel_trip(
    session: Session,
    provider: RoutingProvider,
    *,
    primary: PrimaryFuel,
    reserve: ReserveFuel,
    network_request: NetworkDetourRequest,
    network: NetworkDetourResult,
    costs: LegCosts,
    enrichments: dict[int, CandidateEnrichment],
    primary_ranking_policy: RankingPolicy,
    policy: MixedFuelPolicy,
    detour_policy: NetworkDetourPolicy,
    max_route_geometry_points: int,
    include_closed: bool,
    dwell_seconds_per_refueling_stop: int,
    base_route: BaseRoute,
    waypoint_route: WaypointRoute | None,
    mandatory_waypoints: tuple[Coordinate, ...],
) -> MixedFuelOutcome:
    start = Tanks(
        (primary.remaining_range_km - primary.reserve_range_km) * 1_000,
        reserve.usable_range_km * 1_000,
    )
    if start.primary + start.reserve <= 0:
        # Both tanks are at their reserve: no station inventory can change the outcome.
        return MixedFuelOutcome(None, True, 0)
    reserve_enrichments: dict[int, CandidateEnrichment] = {}
    reserve_limited = False

    async def load_reserve_stations() -> tuple[EligibleDetourCandidate, ...]:
        nonlocal reserve_limited
        result = await evaluate_cng_detours(
            session,
            provider,
            replace(network_request, corridor_request=replace(
                network_request.corridor_request,
                fuel_type=reserve.fuel_type,
                effective_cng_range_km=reserve.full_range_km,
                first_leg_range_km=(start.primary + start.reserve) / 1_000,
            )),
            corridor_policy=policy.corridor,
            detour_policy=detour_policy,
            max_route_geometry_points=max_route_geometry_points,
            base_route=base_route,
            waypoint_route=waypoint_route,
            mandatory_waypoints=mandatory_waypoints,
        )
        reserve_limited = result.spatial_result.metrics.candidate_limit_applied
        reserve_enrichments.update(await run_in_threadpool(
            load_candidate_enrichments,
            session,
            [candidate.station.station_id for candidate in result.candidates],
            fuel_type=reserve.fuel_type,
        ))
        return result.candidates

    full_reserve_km = reserve.full_usable_range_km
    costs.call_limit = costs.stats.calls + policy.matrix_call_limit
    search = await search_mixed_itinerary(
        costs,
        TripLegs(
            waypoint_route,
            total=MatrixCost(base_route.distance_meters, base_route.duration_seconds),
            refuel_waypoint_indexes=reserve.refuel_waypoint_indexes,
        ),
        start=start,
        full=Tanks(
            (primary.full_range_km - primary.reserve_range_km) * 1_000,
            (full_reserve_km or 0.0) * 1_000,
        ),
        enrichments=(enrichments, reserve_enrichments),
        load_reserve_stations=load_reserve_stations if full_reserve_km is not None else None,
        departure_at=network_request.departure_at,
        ranking_policy=primary_ranking_policy,
        include_closed=include_closed,
        dwell_seconds_per_refueling_stop=dwell_seconds_per_refueling_stop,
        label_limit=policy.label_limit,
    )
    if search.path is None:
        limited = network.spatial_result.metrics.candidate_limit_applied or reserve_limited
        return MixedFuelOutcome(None, search.exhausted and not limited, search.labels_explored)

    first_reserve_index = len(network.candidates)
    visits = tuple(
        _Visit(costs.candidates[index], index >= first_reserve_index) for index in search.path
    )
    legs = await _route_legs(
        provider, network_request, visits, base_route, waypoint_route, mandatory_waypoints
    )
    plan = _build_plan(
        visits,
        legs,
        primary=primary,
        reserve=reserve,
        network_request=network_request,
        waypoint_count=len(mandatory_waypoints),
        enrichments=(enrichments, reserve_enrichments),
        ranking_policies=(primary_ranking_policy, policy.ranking),
        include_closed=include_closed,
        dwell_seconds=dwell_seconds_per_refueling_stop,
    )
    # The routed trip contradicts the estimated costs: neither a plan nor its absence is proven.
    return MixedFuelOutcome(plan, plan is not None, search.labels_explored)


@dataclass(frozen=True, slots=True)
class _Visit:
    candidate: EligibleDetourCandidate
    is_reserve: bool


def _in_travel_order(
    visits: tuple[_Visit, ...], waypoint_count: int
) -> list[tuple[_Visit | None, int]]:
    """Proposed stops and mandatory waypoints in order; a waypoint has no visit."""
    return [
        item
        for leg in range(waypoint_count + 1)
        for item in (
            *((visit, leg) for visit in visits if visit.candidate.itinerary_leg_index == leg),
            *(((None, leg),) if leg < waypoint_count else ()),
        )
    ]


async def _route_legs(
    provider: RoutingProvider,
    network_request: NetworkDetourRequest,
    visits: tuple[_Visit, ...],
    base_route: BaseRoute,
    waypoint_route: WaypointRoute | None,
    mandatory_waypoints: tuple[Coordinate, ...],
) -> list[MatrixCost]:
    """Real costs between consecutive points of the whole trip."""
    if not visits:
        source = waypoint_route.legs if waypoint_route is not None else (base_route,)
        return [MatrixCost(leg.distance_meters, leg.duration_seconds) for leg in source]
    route_request = network_request.corridor_request.route
    points = [
        route_request.origin,
        *(
            mandatory_waypoints[leg] if visit is None else Coordinate(
                visit.candidate.station.latitude, visit.candidate.station.longitude
            )
            for visit, leg in _in_travel_order(visits, len(mandatory_waypoints))
        ),
        route_request.destination,
    ]
    # The routing engine rejects a leg between identical points, such as two fuels at one station.
    distinct = [
        point for index, point in enumerate(points) if index == 0 or point != points[index - 1]
    ]
    routed = iter((await provider.route_with_waypoints(
        with_waypoints(route_request, distinct[1:-1])
    )).legs if len(distinct) > 2 else (base_route,))
    result = []
    for first, second in pairwise(points):
        if first == second:
            result.append(MatrixCost(0.0, 0.0))
        else:
            leg = next(routed)
            result.append(MatrixCost(leg.distance_meters, leg.duration_seconds))
    return result


def _build_plan(
    visits: tuple[_Visit, ...],
    legs: list[MatrixCost],
    *,
    primary: PrimaryFuel,
    reserve: ReserveFuel,
    network_request: NetworkDetourRequest,
    waypoint_count: int,
    enrichments: tuple[dict[int, CandidateEnrichment], dict[int, CandidateEnrichment]],
    ranking_policies: tuple[RankingPolicy, RankingPolicy],
    include_closed: bool,
    dwell_seconds: int,
) -> MixedFuelPlan | None:
    """Drive the routed trip again, leg by leg; None when it breaks a reserve or a closing time."""
    gas_km = primary.remaining_range_km
    reserve_km = reserve.estimated_remaining_range_km
    elapsed = 0.0
    dwell = 0
    stops: list[MixedFuelStop] = []
    departure = (gas_km, reserve_km)
    distance = duration = on_reserve = 0.0

    def drive(cost: MatrixCost) -> bool:
        nonlocal gas_km, reserve_km, elapsed, distance, duration, on_reserve
        usable = Tanks(
            max(0.0, gas_km - primary.reserve_range_km) * 1_000,
            max(0.0, reserve_km - reserve.reserve_range_km) * 1_000,
        )
        outcome = usable.drive(cost.distance_meters)
        if outcome is None:
            return False
        left, used = outcome
        gas_km -= (usable.primary - left.primary) / 1_000
        reserve_km -= (usable.reserve - left.reserve) / 1_000
        elapsed += cost.duration_seconds
        distance += cost.distance_meters
        duration += cost.duration_seconds
        on_reserve += used
        return True

    def close_leg() -> MixedFuelLeg:
        nonlocal departure, distance, duration, on_reserve
        leg = MixedFuelLeg(
            distance_meters=distance,
            duration_seconds=duration,
            reserve_fuel_distance_meters=on_reserve,
            primary_range_at_departure_km=departure[0],
            primary_range_at_arrival_km=gas_km,
            reserve_fuel_range_at_departure_km=departure[1],
            reserve_fuel_range_at_arrival_km=reserve_km,
        )
        distance = duration = on_reserve = 0.0
        return leg

    for (visit, leg_index), cost in zip(
        _in_travel_order(visits, waypoint_count), legs[:-1], strict=True
    ):
        if not drive(cost):
            return None
        if visit is None:
            if leg_index in reserve.refuel_waypoint_indexes:
                assert reserve.full_range_km is not None
                reserve_km = reserve.full_range_km
                elapsed += dwell_seconds
                dwell += dwell_seconds
            continue
        station = visit.candidate.station
        arrival_at = network_request.departure_at + timedelta(seconds=elapsed)
        fuel_enrichments = enrichments[visit.is_reserve]
        ranking_policy = ranking_policies[visit.is_reserve]
        if not station_is_allowed(
            station, arrival_at, fuel_enrichments, ranking_policy, include_closed=include_closed
        ):
            return None
        enrichment = fuel_enrichments.get(station.station_id, CandidateEnrichment())
        stops.append(MixedFuelStop(
            sequence=len(stops) + 1,
            fuel_type=(
                reserve.fuel_type if visit.is_reserve
                else network_request.corridor_request.fuel_type
            ),
            station=station,
            arrival_at=arrival_at,
            leg=close_leg(),
            opening=evaluate_opening_hours(
                enrichment.opening_hours,
                eta=arrival_at,
                latitude=station.latitude,
                longitude=station.longitude,
                timezone_name=ranking_policy.opening_hours_timezone,
                country=ranking_policy.opening_hours_country,
                source_confidence=enrichment.osm_match_confidence,
            ),
            phone=enrichment.phone,
            brand=enrichment.brand,
            operator=enrichment.operator,
            osm_match_confidence=enrichment.osm_match_confidence,
            price=evaluate_price(
                enrichment.current_price,
                eta=arrival_at,
                freshness_seconds=ranking_policy.price_freshness_seconds,
            ),
            insertion_leg_index=leg_index,
            dwell_time_seconds=dwell_seconds,
        ))
        if visit.is_reserve:
            assert reserve.full_range_km is not None
            reserve_km = reserve.full_range_km
        else:
            gas_km = primary.full_range_km
        departure = (gas_km, reserve_km)
        elapsed += dwell_seconds
        dwell += dwell_seconds
    if not drive(legs[-1]):
        return None
    destination_leg = close_leg()
    all_legs = (*(stop.leg for stop in stops), destination_leg)
    return MixedFuelPlan(
        reserve_fuel_type=reserve.fuel_type,
        stops=tuple(stops),
        destination_leg=destination_leg,
        destination_eta=network_request.departure_at + timedelta(seconds=elapsed),
        total_distance_meters=sum(leg.distance_meters for leg in all_legs),
        total_duration_seconds=sum(leg.duration_seconds for leg in all_legs),
        total_refueling_dwell_seconds=dwell,
    )
