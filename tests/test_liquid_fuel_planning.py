"""Gasoline and diesel: distributed candidates and the bounded itinerary search."""

import asyncio
import random
from dataclasses import replace
from datetime import datetime, timedelta
from itertools import permutations
from types import SimpleNamespace
from unittest.mock import Mock

import httpx
import pytest

from compass.api.main import app
from compass.api.routes import corridor_policy_for
from compass.candidates.domain import (
    CandidateQueryResult,
    CorridorCandidateRequest,
    CorridorCandidateResult,
    CorridorPolicy,
    SpatialCandidate,
    SpatialPruningMetrics,
)
from compass.candidates.selection import great_circle_meters, select_along_route
from compass.candidates.service import find_corridor_candidates
from compass.config import Settings, get_api_settings
from compass.db import get_session
from compass.detours.domain import (
    EligibleDetourCandidate,
    NetworkCostBasis,
    NetworkDetourPolicy,
    NetworkDetourRequest,
    NetworkDetourResult,
    NetworkEvaluationMetrics,
)
from compass.fuels import FuelType
from compass.predictive.domain import PredictiveCandidatesRequest
from compass.predictive.itinerary_search import ItinerarySearchLimits, search_itinerary
from compass.predictive.service import evaluate_predictive_cng_candidates
from compass.ranking.domain import CandidateEnrichment, RankedCandidatesRequest, RankingPolicy
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import (
    BaseRoute,
    Coordinate,
    MatrixCost,
    MatrixResult,
    RouteRequest,
)

DEPARTURE = datetime.fromisoformat("2026-08-31T10:00:00+02:00")
ORIGIN = Coordinate(45.0, 9.0)
METERS_PER_DEGREE = great_circle_meters(ORIGIN, Coordinate(44.0, 9.0))


def _station(station_id: int, km: float, *, off_route_m: float = 0, length_km: float = 500):
    return SpatialCandidate(
        station_id=station_id, mimit_station_id=str(station_id), name=None, municipality=None,
        province=None, latitude=45.0 - km * 1_000 / METERS_PER_DEGREE, longitude=9.0,
        straight_line_distance_to_route_meters=off_route_m, route_fraction=km / length_km,
    )


def _candidate(station_id: int, km: float, *, length_km: float = 500, leg: int = 0,
               extra_seconds: float = 0):
    meters, total = km * 1_000, length_km * 1_000
    return EligibleDetourCandidate(
        station=_station(station_id, km, length_km=length_km),
        distance_from_previous_waypoint_meters=meters,
        duration_from_previous_waypoint_seconds=meters / 25,
        station_to_destination_distance_meters=total - meters,
        station_to_destination_duration_seconds=(total - meters) / 25 + extra_seconds,
        route_via_station_distance_meters=total,
        route_via_station_duration_seconds=total / 25 + extra_seconds,
        extra_distance_meters=0, detour_duration_seconds=extra_seconds,
        detour_minutes=extra_seconds / 60,
        station_eta=DEPARTURE + timedelta(seconds=meters / 25), destination_eta=DEPARTURE,
        itinerary_leg_index=leg,
    )


class LineProvider:
    """Road costs along one meridian, with optional extra time per pair."""

    def __init__(self, extra=None):
        self.calls = []
        self.extra = extra or {}

    def cost(self, source, target):
        meters = abs(source.latitude - target.latitude) * METERS_PER_DEGREE
        key = (round(source.latitude, 6), round(target.latitude, 6))
        return MatrixCost(meters, meters / 25 + self.extra.get(key, 0))

    async def matrix(self, request):
        self.calls.append(request)
        return MatrixResult(
            tuple(tuple(self.cost(s, t) for t in request.targets) for s in request.sources),
            "valhalla", "fixture",
        )


def _search(candidates, *, first_km: float, full_km: float, provider=None, hours=None,
            limits=None, include_closed=False, batch_size=40, waypoint_route=None,
            earliest_last_stop=False):
    provider = provider or LineProvider()
    result = asyncio.run(search_itinerary(
        provider, candidates=tuple(candidates),
        first_eligible=tuple(
            item for item in candidates
            if item.distance_from_previous_waypoint_meters <= first_km * 1_000
        ),
        departure_at=DEPARTURE, full_usable_range_km=full_km,
        enrichments={
            key: CandidateEnrichment(opening_hours=value) for key, value in (hours or {}).items()
        },
        ranking_policy=RankingPolicy(), include_closed=include_closed,
        dwell_seconds_per_refueling_stop=600, costing="auto", batch_size=batch_size,
        allow_highways=True, waypoint_route=waypoint_route,
        limits=limits or ItinerarySearchLimits(),
        earliest_last_stop=earliest_last_stop,
    ))
    assert result.matrix_stats.calls == len(provider.calls)
    return result, provider


def _stops(result, candidates):
    return result.path and [candidates[i].station.station_id for i in result.path.candidate_indexes]


def test_selection_covers_the_whole_route_when_one_city_dominates():
    city = [_station(i, 200 + i / 100, off_route_m=i / 10) for i in range(1, 1_001)]
    rural = [_station(2_000 + i, 10 * i, off_route_m=5_000) for i in range(1, 50)]
    selected, complete = select_along_route(
        tuple(city + rural), limit=100, origin=ORIGIN, first_leg_range_km=None,
    )
    assert len(selected) == len({item.station_id for item in selected}) == 100
    assert not complete
    # Every 50 km stretch keeps stations, although the 100 nearest to the line are all in town.
    assert {int(item.route_fraction * 10) for item in selected} == set(range(10))
    assert list(selected) == sorted(selected, key=lambda x: (x.route_fraction, x.station_id))


def test_selection_keeps_every_station_of_a_short_first_leg():
    near = [_station(i, i / 10, off_route_m=14_000) for i in range(1, 31)]
    rest = [_station(100 + i, 5 + i, off_route_m=0) for i in range(1, 400)]
    selected, complete = select_along_route(
        tuple(near + rest), limit=200, origin=ORIGIN, first_leg_range_km=4,
    )
    assert complete
    assert {item.station_id for item in near} <= {item.station_id for item in selected}
    assert len(selected) == 200


def test_selection_reports_a_truncated_first_leg_and_keeps_small_corridors_whole():
    many = tuple(_station(i, i / 10) for i in range(1, 400))
    _, complete = select_along_route(many, limit=100, origin=ORIGIN, first_leg_range_km=39)
    assert not complete
    assert select_along_route(many[:5], limit=5, origin=ORIGIN) == (many[:5], True)


def test_one_stop_plan_minimises_total_time_without_pairwise_costs():
    candidates = [_candidate(1, 100, extra_seconds=900), _candidate(2, 150), _candidate(3, 160)]
    result, provider = _search(candidates, first_km=200, full_km=450)
    assert _stops(result, candidates) == [2]
    assert provider.calls == []


def test_search_matches_exhaustive_enumeration():
    generator = random.Random(7)
    planned = impossible = 0
    for _ in range(60):
        length = generator.uniform(150, 400)
        kms = sorted(generator.uniform(5, length - 5) for _ in range(7))
        candidates = [
            _candidate(i, km, length_km=length, extra_seconds=generator.uniform(0, 600))
            for i, km in enumerate(kms, start=1)
        ]
        first, full = generator.uniform(20, 80), generator.uniform(40, 120)
        best = None
        for size in range(1, 8):
            for chain in permutations(candidates, size):
                points = [item.distance_from_previous_waypoint_meters for item in chain]
                if points != sorted(points) or points[0] > first * 1_000:
                    continue
                if any(b - a > full * 1_000 for a, b in zip(points, points[1:], strict=False)):
                    continue
                if chain[-1].station_to_destination_distance_meters > full * 1_000:
                    continue
                total = points[-1] / 25 + chain[-1].station_to_destination_duration_seconds
                best = min(best or (size, total), (size, total))
            if best:
                break
        result, _ = _search(candidates, first_km=first, full_km=full, batch_size=3)
        assert result.exhausted
        if best is None:
            impossible += 1
            assert result.path is None
        else:
            planned += 1
            assert len(result.path.candidate_indexes) == best[0]
            total = (sum(cost.duration_seconds for cost in result.path.leg_costs)
                     + result.path.destination_cost.duration_seconds)
            assert total == pytest.approx(best[1], abs=0.01)
    assert planned > 10 and impossible > 10


def test_far_blocks_are_never_costed():
    candidates = [_candidate(i, i * 5, length_km=1_000) for i in range(1, 200)]
    result, provider = _search(candidates, first_km=50, full_km=100, batch_size=20)
    assert result.exhausted and len(result.path.candidate_indexes) == 10
    # 200 stations in blocks of 20 would need 100 calls when every pair is costed.
    assert len(provider.calls) <= 25


def test_later_arrival_survives_when_it_finds_the_next_station_open():
    # Station 3 opens at 13:00. The quicker first stop arrives there at 12:50 and is turned away.
    candidates = [
        _candidate(1, 90, length_km=400), _candidate(2, 95, length_km=400),
        _candidate(3, 240, length_km=400),
    ]
    slow = {(round(candidates[1].station.latitude, 6), round(candidates[2].station.latitude, 6)):
            1_800}
    hours = {3: "Mo-Su 13:00-22:00"}
    result, _ = _search(candidates, first_km=100, full_km=165, hours=hours,
                        provider=LineProvider(slow))
    assert _stops(result, candidates) == [2, 3]
    unknown, _ = _search(candidates, first_km=100, full_km=165, provider=LineProvider(slow))
    assert _stops(unknown, candidates) == [1, 3]
    ignored, _ = _search(candidates, first_km=100, full_km=165, hours=hours,
                         include_closed=True, provider=LineProvider(slow))
    assert _stops(ignored, candidates) == [1, 3]


@pytest.mark.parametrize("limits", [
    ItinerarySearchLimits(matrix_calls=1), ItinerarySearchLimits(labels=5),
])
def test_reached_limit_is_not_reported_as_exhausted(limits):
    candidates = [_candidate(i, i * 5, length_km=1_000) for i in range(1, 200)]
    result, _ = _search(candidates, first_km=50, full_km=60, batch_size=20, limits=limits)
    assert result.path is None and not result.exhausted


def test_merged_arrivals_do_not_prove_a_failure_caused_by_opening_hours():
    # Both first stops reach station 3 within 15 minutes, so only the earlier arrival is kept.
    # It reaches station 4 at 13:06, before it opens; the other one would arrive at 13:10.
    candidates = [_candidate(i, km, length_km=350) for i, km in enumerate((50, 50, 150, 250), 1)]
    candidates[1] = replace(candidates[1], duration_from_previous_waypoint_seconds=2_240)
    result, _ = _search(candidates, first_km=70, full_km=110, hours={4: "Mo-Su 13:09-22:00"})
    assert result.path is None and not result.exhausted
    # With a single way to reach station 4 nothing was merged: the failure is a fact.
    alone, _ = _search([candidates[0], *candidates[2:]], first_km=70, full_km=110,
                       hours={4: "Mo-Su 13:09-22:00"})
    assert alone.path is None and alone.exhausted


def test_search_passes_mandatory_waypoints_in_order():
    # Two 100 km legs. The way back to a station of the first leg is never an option.
    leg = SimpleNamespace(distance_meters=100_000.0, duration_seconds=4_000.0)
    route = SimpleNamespace(legs=(leg, leg))
    candidates = [
        _candidate(1, 60, length_km=200), _candidate(2, 140, length_km=200, leg=1),
    ]
    result, provider = _search(candidates, first_km=70, full_km=80, waypoint_route=route)
    assert _stops(result, candidates) == [1, 2]
    assert result.path.leg_costs[1].distance_meters == pytest.approx(80_000)
    assert provider.calls == []


def _evaluate(monkeypatch, kms, *, remaining_km, full_km=130, reserve_km=30, truncated=False,
              first_leg_complete=False, hours=None, limits=None, fuel_type=FuelType.GASOLINE,
              optimize_for="time", calls=None):
    candidates = tuple(_candidate(i, km) for i, km in enumerate(kms, start=1))
    base = BaseRoute(500_000, 20_000, "encoded", (), "valhalla")
    spatial = CorridorCandidateResult(
        base_route=base, corridor=CorridorPolicy().radius_for(full_km),
        metrics=SpatialPruningMetrics(9, 9, 0, 9, len(candidates), 0, 0, truncated),
        candidates=tuple(item.station for item in candidates),
        first_leg_complete=first_leg_complete,
    )
    network = NetworkDetourResult(
        spatial_result=spatial, maximum_detour_seconds=600, departure_at=DEPARTURE,
        cost_basis=NetworkCostBasis(),
        metrics=NetworkEvaluationMetrics(9, 9, 9, 0, len(candidates), 0, 40, 2, 0, 0),
        candidates=candidates,
    )

    async def fake_network(*args, **kwargs):
        return network

    monkeypatch.setattr("compass.predictive.service.evaluate_cng_detours", fake_network)
    monkeypatch.setattr(
        "compass.predictive.service.load_candidate_enrichments",
        lambda session, ids, *, fuel_type: {
            key: CandidateEnrichment(opening_hours=hours) for key in ids
        },
    )
    provider = LineProvider()
    if calls is not None:
        provider.calls = calls

    async def route(request):
        return base

    provider.route = route
    return asyncio.run(evaluate_predictive_cng_candidates(
        Mock(), provider,
        PredictiveCandidatesRequest(
            ranked_request=RankedCandidatesRequest(network_request=NetworkDetourRequest(
                corridor_request=CorridorCandidateRequest(
                    route=RouteRequest(
                        ORIGIN, Coordinate(40.5, 9.0), optimize_for=optimize_for,
                    ),
                    effective_cng_range_km=full_km, fuel_type=fuel_type,
                ),
                maximum_detour_seconds=600, departure_at=DEPARTURE,
            )),
            estimated_remaining_cng_range_km=remaining_km, reserve_cng_range_km=reserve_km,
        ),
        corridor_policy=CorridorPolicy(), detour_policy=NetworkDetourPolicy(),
        ranking_policy=RankingPolicy(), max_route_geometry_points=100,
        search_limits=limits,
    ))


def test_stop_costs_follow_the_objective_of_the_route(monkeypatch):
    calls = []
    _evaluate(monkeypatch, [80, 170, 260, 350, 440], remaining_km=130, optimize_for="distance",
              calls=calls)
    assert calls and {request.optimize_for for request in calls} == {"distance"}


def test_single_fuel_plan_preserves_reserve_on_every_leg(monkeypatch):
    # The first and last legs use the usable range exactly: the reserve boundary is inclusive.
    result = _evaluate(monkeypatch, (90, 189.9, 289.8, 389.7, 400), remaining_km=120)
    assert result.suggestion_state == "suggested"
    assert [stop.station.station_id for stop in result.itinerary.stops] == [1, 2, 3, 4, 5]
    margins = [stop.reserve_margin_at_arrival_km for stop in result.itinerary.stops]
    assert min(margins) == 0
    assert result.itinerary.destination_leg.reserve_margin_at_arrival_km == 0


@pytest.mark.parametrize(("options", "expected"), [
    # The whole corridor was evaluated: the failure is a fact.
    ({"kms": (200,), "remaining_km": 60}, "no_reachable_station"),
    ({"kms": (20, 300), "remaining_km": 60}, "no_complete_itinerary"),
    # Stations were left out: only a complete first leg proves anything.
    ({"kms": (200,), "remaining_km": 60, "truncated": True}, "search_incomplete"),
    ({"kms": (200,), "remaining_km": 60, "truncated": True, "first_leg_complete": True},
     "no_reachable_station"),
    ({"kms": (20,), "remaining_km": 60, "truncated": True, "first_leg_complete": True,
      "hours": "off"}, "no_eligible_station"),
    ({"kms": (20, 300), "remaining_km": 60, "truncated": True, "first_leg_complete": True},
     "search_incomplete"),
    ({"kms": (20, 90, 180, 270, 360, 450), "remaining_km": 60,
      "limits": ItinerarySearchLimits(labels=2)}, "search_incomplete"),
])
def test_failure_state_distinguishes_limits_from_facts(monkeypatch, options, expected):
    result = _evaluate(monkeypatch, options.pop("kms"), **options)
    assert result.suggestion_state == expected
    assert result.itinerary is None and result.candidates == ()


def test_corridor_service_keeps_the_gas_query_and_spreads_liquid_candidates(monkeypatch):
    used = []
    stations = tuple(_station(i, i) for i in range(1, 400))

    class Repository:
        def __init__(self, session):
            pass

        def within_corridor(self, *, limit, **kwargs):
            used.append("gas")
            return CandidateQueryResult(399, 399, 399, stations[:limit])

        def along_route(self, **kwargs):
            used.append("liquid")
            return CandidateQueryResult(399, 399, 399, stations)

    monkeypatch.setattr("compass.candidates.service.PostgisCandidateRepository", Repository)
    monkeypatch.setattr("compass.candidates.service.decode_polyline6",
                        lambda *args, **kwargs: (ORIGIN, Coordinate(40.5, 9.0)))
    for fuel_type in FuelType:
        result = asyncio.run(find_corridor_candidates(
            Mock(), None,
            CorridorCandidateRequest(RouteRequest(ORIGIN, Coordinate(40.5, 9.0)), 100,
                                     fuel_type=fuel_type),
            policy=CorridorPolicy(candidate_limit=50), max_route_geometry_points=100,
            base_route=BaseRoute(1, 1, "encoded", (), "valhalla"),
        ))
        assert len(result.candidates) == 50 and result.metrics.candidate_limit_applied
        furthest = max(item.route_fraction for item in result.candidates)
        assert (furthest < 0.2) == (fuel_type in (FuelType.CNG, FuelType.LPG))
    assert used == ["gas", "gas", "liquid", "liquid"]


def test_liquid_corridor_is_narrower_and_gas_policy_is_unchanged():
    settings = Settings(_env_file=None)
    assert corridor_policy_for(settings, FuelType.CNG) == CorridorPolicy()
    assert corridor_policy_for(settings, FuelType.LPG) == CorridorPolicy()
    assert corridor_policy_for(settings, FuelType.DIESEL).maximum_radius_km == 15
    assert corridor_policy_for(settings, FuelType.DIESEL).radius_for(None).radius_km == 15
    # An operator who raised the minimum radius must still be able to start the service.
    raised = Settings(_env_file=None, cng_corridor_minimum_radius_km=20)
    assert corridor_policy_for(raised, FuelType.GASOLINE).maximum_radius_km == 20


ROUTE = {
    "origin": {"latitude": 45.4642, "longitude": 9.19},
    "destination": {"latitude": 44.4949, "longitude": 11.3426},
    "maximum_detour_minutes": 10, "departure_at": "2026-08-30T10:00:00+02:00",
}


def _post(path, payload):
    async def send():
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            return await client.post(path, json=payload)

    return asyncio.run(send())


@pytest.mark.parametrize(("path", "payload"), [
    ("/api/v1/cng/ranked-candidates", {}),
    ("/api/v1/cng/ranked-candidates", {"fuel_type": "lpg"}),
    ("/api/v1/cng/predictive-candidates",
     {"fuel_type": "diesel", "estimated_remaining_cng_range_km": 100, "reserve_cng_range_km": 10}),
    ("/api/v1/cng/predictive-candidates",
     {"fuel_type": "gasoline", "effective_cng_range_km": 500,
      "estimated_remaining_cng_range_km": 100, "reserve_cng_range_km": 10,
      "estimated_remaining_gasoline_range_km": 100, "reserve_gasoline_range_km": 10}),
])
def test_invalid_range_combinations_are_rejected(path, payload):
    overrides = {get_api_settings: lambda: Settings(_env_file=None),
                 get_session: lambda: Mock(), get_routing_provider: lambda: None}
    app.dependency_overrides.update(overrides)
    try:
        assert _post(path, ROUTE | payload).status_code == 422
    finally:
        for dependency in overrides:
            app.dependency_overrides.pop(dependency)


def test_liquid_ranked_request_works_without_any_range(monkeypatch):
    from compass.candidates.geometry import encode_polyline6

    captured = {}

    class Repository:
        def __init__(self, session):
            pass

        def along_route(self, **kwargs):
            captured.update(kwargs)
            return CandidateQueryResult(2, 2, 0, ())

    class Provider:
        async def route(self, request):
            shape = encode_polyline6((Coordinate(45.4642, 9.19), Coordinate(44.4949, 11.3426)))
            return BaseRoute(200_000, 7_200, shape, (), "valhalla")

    monkeypatch.setattr("compass.candidates.service.PostgisCandidateRepository", Repository)
    overrides = {get_api_settings: lambda: Settings(_env_file=None),
                 get_session: lambda: Mock(), get_routing_provider: lambda: Provider()}
    app.dependency_overrides.update(overrides)
    try:
        response = _post("/api/v1/cng/ranked-candidates", ROUTE | {"fuel_type": "gasoline"})
    finally:
        for dependency in overrides:
            app.dependency_overrides.pop(dependency)
    assert response.status_code == 200
    body = response.json()
    assert body["corridor"]["effective_cng_range_km"] is None
    assert body["corridor"]["radius_km"] == 15
    assert body["ranking_policy"]["price_selection"] == "lowest_current_gasoline_unit_price"
    assert captured["fuel_type"] == "gasoline" and captured["radius_meters"] == 15_000

