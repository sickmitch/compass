"""CNG and LPG vehicles that finish a trip on gasoline or diesel."""

import asyncio
import random
from itertools import combinations
from unittest.mock import Mock

import httpx
import pytest
from test_liquid_fuel_planning import (
    DEPARTURE,
    METERS_PER_DEGREE,
    ORIGIN,
    LineProvider,
    _candidate,
)

from compass.api.main import app
from compass.candidates.domain import (
    CorridorCandidateRequest,
    CorridorCandidateResult,
    CorridorPolicy,
    SpatialPruningMetrics,
)
from compass.config import Settings, get_api_settings
from compass.db import get_session
from compass.detours.domain import (
    NetworkCostBasis,
    NetworkDetourPolicy,
    NetworkDetourRequest,
    NetworkDetourResult,
    NetworkEvaluationMetrics,
)
from compass.fuels import FuelType
from compass.predictive.domain import PredictiveCandidatesRequest
from compass.predictive.mixed_domain import ReserveFuel
from compass.predictive.mixed_fuel import MixedFuelPolicy
from compass.predictive.service import evaluate_predictive_cng_candidates
from compass.ranking.domain import CandidateEnrichment, RankedCandidatesRequest, RankingPolicy
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import BaseRoute, Coordinate, RouteLeg, RouteRequest, WaypointRoute

LENGTH_KM = 500
DWELL = 600
SPEED = 25


def _at(km):
    return Coordinate(ORIGIN.latitude - km * 1_000 / METERS_PER_DEGREE, ORIGIN.longitude)


class Trip:
    """A straight 500 km trip with the stations of each fuel at given kilometres."""

    def __init__(self, monkeypatch, *, gas=(), liquid=(), hours=None, truncated=(), waypoints=(),
                 stretch=1.0):
        self.waypoints = waypoints
        self.hours = hours or {}
        self.requested = []
        self.provider = LineProvider()
        self.routes = []
        self.base = BaseRoute(LENGTH_KM * 1_000, LENGTH_KM * 1_000 / SPEED, "x", (), "valhalla")
        stations = {FuelType.CNG: gas, FuelType.GASOLINE: liquid, FuelType.DIESEL: liquid}

        async def detours(session, provider, request, **kwargs):
            fuel = request.corridor_request.fuel_type
            self.requested.append(request.corridor_request)
            found = tuple(
                _candidate(station_id, km, leg=sum(km > w for w in waypoints))
                for station_id, km in stations[fuel]
            )
            return NetworkDetourResult(
                spatial_result=CorridorCandidateResult(
                    base_route=self.base, corridor=CorridorPolicy().radius_for(100),
                    metrics=SpatialPruningMetrics(
                        9, 9, 0, 9, len(found), 0, 0, fuel in truncated,
                    ),
                    candidates=tuple(item.station for item in found),
                ),
                maximum_detour_seconds=600, departure_at=DEPARTURE,
                cost_basis=NetworkCostBasis(),
                metrics=NetworkEvaluationMetrics(9, 9, 9, 0, len(found), 0, 40, 2, 0, 0),
                candidates=found,
            )

        def enrich(session, ids, *, fuel_type):
            return {key: CandidateEnrichment(opening_hours=self.hours.get(key)) for key in ids}

        async def route_with_waypoints(request):
            self.routes.append(request)
            points = (request.origin, *request.waypoints, request.destination)
            assert all(a != b for a, b in zip(points, points[1:], strict=False))
            return self._waypoint_route(points, stretch)

        async def route(request):
            return self.base

        for module in ("service", "mixed_fuel"):
            monkeypatch.setattr(f"compass.predictive.{module}.evaluate_cng_detours", detours)
            monkeypatch.setattr(
                f"compass.predictive.{module}.load_candidate_enrichments", enrich
            )
        self.provider.route_with_waypoints = route_with_waypoints
        self.provider.route = route

    def _waypoint_route(self, points, stretch=1.0):
        costs = [
            self.provider.cost(a, b) for a, b in zip(points, points[1:], strict=False)
        ]
        return WaypointRoute(
            LENGTH_KM * 1_000, LENGTH_KM * 1_000 / SPEED,
            tuple(RouteLeg(c.distance_meters * stretch, c.duration_seconds, "x", ())
                  for c in costs), "valhalla",
        )

    def plan(self, *, gas=(150, 30, 230), residual=0, reserve=0, full=None, fuel=FuelType.GASOLINE,
             refuel_at=(), policy=None, include_closed=False, optimize_for="time"):
        """``gas`` is remaining, reserve and full range; the others describe the second tank."""
        remaining, gas_reserve, gas_full = gas
        points = tuple(_at(km) for km in self.waypoints)
        destination = _at(LENGTH_KM)
        policy = policy or {}
        return asyncio.run(evaluate_predictive_cng_candidates(
            Mock(), self.provider,
            PredictiveCandidatesRequest(
                ranked_request=RankedCandidatesRequest(
                    network_request=NetworkDetourRequest(
                        corridor_request=CorridorCandidateRequest(
                            route=RouteRequest(
                                ORIGIN, destination, optimize_for=optimize_for,
                            ),
                            effective_cng_range_km=gas_full, fuel_type=FuelType.CNG,
                        ),
                        maximum_detour_seconds=600, departure_at=DEPARTURE,
                    ),
                    include_closed=include_closed,
                ),
                estimated_remaining_cng_range_km=remaining, reserve_cng_range_km=gas_reserve,
                reserve_fuel=ReserveFuel(fuel, residual, reserve, full, refuel_at),
            ),
            corridor_policy=CorridorPolicy(), detour_policy=NetworkDetourPolicy(),
            ranking_policy=RankingPolicy(), max_route_geometry_points=100,
            dwell_seconds_per_refueling_stop=DWELL,
            base_route=self.base,
            waypoint_route=(
                self._waypoint_route((ORIGIN, *points, destination)) if points else None
            ),
            mandatory_waypoints=points,
            mixed_fuel_policy=MixedFuelPolicy(CorridorPolicy(), RankingPolicy(), **policy),
        ))


def _stops(result):
    plan = result.mixed_fuel_plan
    return plan and [(stop.station.station_id, str(stop.fuel_type)) for stop in plan.stops]


def test_residual_reserve_alone_completes_the_trip(monkeypatch):
    trip = Trip(monkeypatch)
    result = trip.plan(gas=(150, 30, 230), residual=420, reserve=40)
    assert result.suggestion_state == "mixed_fuel"
    assert _stops(result) == []
    leg = result.mixed_fuel_plan.destination_leg
    assert leg.reserve_fuel_distance_meters == pytest.approx(380_000)
    # Both tanks end exactly on their reserve, gas first.
    assert (leg.primary_range_at_arrival_km, leg.reserve_fuel_range_at_arrival_km) == (30, 40)
    assert [str(item.fuel_type) for item in trip.requested] == ["cng"]


def test_every_cost_of_a_mixed_plan_follows_the_objective_of_the_route(monkeypatch):
    trip = Trip(monkeypatch, gas=((1, 100), (2, 250)), liquid=((11, 400),))
    result = trip.plan(residual=60, full=200, optimize_for="consumption")
    assert result.mixed_fuel_plan is not None and trip.provider.calls and trip.routes
    requests = [*trip.provider.calls, *trip.routes, *(item.route for item in trip.requested)]
    assert {request.optimize_for for request in requests} == {"consumption"}


def test_one_kilometre_less_is_not_enough(monkeypatch):
    result = Trip(monkeypatch).plan(gas=(150, 30, 230), residual=419, reserve=40)
    assert result.suggestion_state == "no_reachable_station"
    assert result.mixed_fuel_plan is None


def test_gas_alone_never_becomes_a_mixed_plan(monkeypatch):
    trip = Trip(monkeypatch, gas=((1, 100), (2, 290)), liquid=((9, 100),))
    result = trip.plan(gas=(150, 30, 260), residual=300, reserve=0, full=600)
    assert result.suggestion_state == "suggested"
    assert [stop.station.station_id for stop in result.itinerary.stops] == [1, 2]
    assert result.mixed_fuel_plan is None
    assert len(trip.requested) == 1


def test_gas_stops_come_before_reserve_stops(monkeypatch):
    # The residual gasoline bridges the 60 km beyond the gas range, so no gasoline is bought.
    trip = Trip(monkeypatch, gas=((1, 100), (2, 360)), liquid=((9, 200),))
    result = trip.plan(gas=(150, 30, 230), residual=90, reserve=30, full=600)
    assert _stops(result) == [(1, "cng"), (2, "cng")]
    assert result.mixed_fuel_plan.reserve_fuel_distance_meters == pytest.approx(60_000)
    assert len(trip.requested) == 1


@pytest.mark.parametrize("fuel", [FuelType.GASOLINE, FuelType.DIESEL])
def test_reserve_stop_only_with_a_known_full_range(monkeypatch, fuel):
    trip = Trip(monkeypatch, gas=((1, 100),), liquid=((9, 250),))
    unknown = trip.plan(gas=(150, 30, 230), residual=0, reserve=30, fuel=fuel)
    assert unknown.suggestion_state == "no_complete_itinerary"
    assert len(trip.requested) == 1

    known = trip.plan(gas=(150, 30, 230), residual=0, reserve=30, full=280, fuel=fuel)
    assert _stops(known) == [(1, "cng"), (9, str(fuel))]
    plan = known.mixed_fuel_plan
    assert plan.reserve_fuel_stop_count == 1
    # Gas left after 150 km is used before the new gasoline.
    assert plan.stops[1].leg.primary_range_at_arrival_km == pytest.approx(80)
    assert plan.destination_leg.reserve_fuel_distance_meters == pytest.approx(200_000)
    assert plan.destination_leg.primary_range_at_arrival_km == pytest.approx(30)
    # The first plan loaded gas again; the second one asked only for the vehicle's own fuel.
    assert [item.fuel_type for item in trip.requested] == [FuelType.CNG, FuelType.CNG, fuel]


def test_a_reserve_stop_does_not_refill_gas(monkeypatch):
    # 200 km of gasoline and no gas station after it: 300 km cannot be covered.
    trip = Trip(monkeypatch, liquid=((9, 120),))
    result = trip.plan(gas=(150, 30, 530), residual=0, reserve=0, full=200)
    assert result.suggestion_state == "no_reachable_station"


def test_residual_within_its_reserve_counts_as_empty(monkeypatch):
    trip = Trip(monkeypatch, gas=((1, 130),))
    assert trip.plan(gas=(150, 30, 500), residual=20, reserve=30).mixed_fuel_plan is None
    result = trip.plan(gas=(150, 30, 500), residual=40, reserve=30)
    assert _stops(result) == [(1, "cng")]
    assert result.mixed_fuel_plan.stops[0].leg.reserve_fuel_range_at_arrival_km == 30


def test_trip_can_start_without_usable_gas(monkeypatch):
    trip = Trip(monkeypatch, gas=((1, 50),))
    result = trip.plan(gas=(30, 30, 500), residual=80, reserve=20)
    assert _stops(result) == [(1, "cng")]
    assert result.mixed_fuel_plan.stops[0].leg.reserve_fuel_distance_meters == pytest.approx(50_000)


def test_two_empty_tanks_fail_without_searching(monkeypatch):
    trip = Trip(monkeypatch, gas=((1, 50),), liquid=((9, 5),), truncated=(FuelType.CNG,))
    result = trip.plan(gas=(30, 30, 500), residual=20, reserve=20, full=600)
    assert result.suggestion_state == "no_reachable_station"
    assert len(trip.requested) == 1


def test_both_fuels_at_one_station_are_two_consecutive_stops(monkeypatch):
    trip = Trip(monkeypatch, gas=((7, 110),), liquid=((7, 110),))
    result = trip.plan(gas=(150, 30, 230), residual=0, reserve=0, full=200)
    assert _stops(result) == [(7, "cng"), (7, "gasoline")]
    first, second = result.mixed_fuel_plan.stops
    assert second.leg.distance_meters == 0
    assert (second.arrival_at - first.arrival_at).total_seconds() == DWELL
    # The routing engine receives the station once.
    assert len(trip.routes[0].waypoints) == 1


def test_only_the_vehicles_own_fuel_refills_at_a_mandatory_stop(monkeypatch):
    trip = Trip(monkeypatch, waypoints=(100, 200))
    ranges = {"gas": (150, 30, 230), "residual": 90, "reserve": 10, "full": 390}
    # Gasoline bought at the second waypoint lasts for the remaining 300 km.
    assert _stops(trip.plan(**ranges, refuel_at=(1,))) == []
    # The same stop for another fuel is an ordinary waypoint.
    assert trip.plan(**ranges).mixed_fuel_plan is None
    # The first one is too early: 380 km of gasoline cannot reach the destination.
    assert trip.plan(**{**ranges, "full": 380}, refuel_at=(0,)).mixed_fuel_plan is None


def test_refuelling_at_a_mandatory_stop_delays_later_arrivals(monkeypatch):
    trip = Trip(monkeypatch, gas=((1, 90), (2, 250)), waypoints=(200,))
    ranges = {"gas": (150, 30, 330), "residual": 50, "reserve": 10, "full": 390}
    plain = trip.plan(**ranges).itinerary
    delayed = trip.plan(**ranges, refuel_at=(0,)).itinerary
    assert [stop.station.station_id for stop in plain.stops] == [1, 2] or len(plain.stops) == 1
    assert (
        delayed.destination_leg.destination_eta - plain.destination_leg.destination_eta
    ).total_seconds() == DWELL
    assert delayed.total_refueling_dwell_seconds == plain.total_refueling_dwell_seconds + DWELL
    after_waypoint = [stop.insertion_leg_index for stop in plain.stops]
    for before, after, leg in zip(plain.stops, delayed.stops, after_waypoint, strict=True):
        assert (after.arrival_at - before.arrival_at).total_seconds() == DWELL * leg


def test_closed_and_unknown_hours(monkeypatch):
    stations = {"gas": ((1, 100), (2, 110)), "liquid": ()}
    trip = Trip(monkeypatch, **stations, hours={2: "off"})
    ranges = {"gas": (150, 30, 230), "residual": 230, "reserve": 0}
    # The later station would save gasoline, but it is closed. Missing hours stay acceptable.
    assert _stops(trip.plan(**ranges)) == [(1, "cng")]
    assert trip.plan(**ranges).mixed_fuel_plan.stops[0].opening.state == "unknown"
    assert _stops(trip.plan(**ranges, include_closed=True)) == [(2, "cng")]


@pytest.mark.parametrize(("policy", "stretch", "expected"), [
    ({}, 1, "mixed_fuel"),
    ({"label_limit": 2}, 1, "search_incomplete"),
    ({"matrix_call_limit": 1}, 1, "search_incomplete"),
    # The routed trip is longer than the matrix estimate and would break a reserve.
    ({}, 1.02, "search_incomplete"),
])
def test_uncertain_outcomes_never_claim_an_impossible_trip(
    monkeypatch, policy, stretch, expected
):
    trip = Trip(
        monkeypatch, gas=((1, 100), (2, 200)), liquid=((9, 300), (10, 499)), stretch=stretch,
    )
    result = trip.plan(gas=(150, 30, 230), residual=0, reserve=0, full=101, policy=policy)
    assert result.suggestion_state == expected


@pytest.mark.parametrize("truncated", [(FuelType.CNG,), (FuelType.GASOLINE,)])
def test_partial_corridors_do_not_prove_a_failure(monkeypatch, truncated):
    trip = Trip(monkeypatch, gas=((1, 100),), liquid=((9, 120),), truncated=truncated)
    result = trip.plan(gas=(150, 30, 150), residual=0, reserve=0, full=100)
    assert result.suggestion_state == "search_incomplete"


def _enumerate(gas, liquid, start, full):
    """Best (reserve stops, reserve km, stops) over every ordered subset of stations."""
    stations = sorted([(km, 0) for _, km in gas] + [(km, 1) for _, km in liquid])
    best = None
    for size in range(len(stations) + 1):
        for chosen in combinations(stations, size):
            tanks, position, used, bought, feasible = list(start), 0, 0.0, 0, True
            for km, kind in (*chosen, (LENGTH_KM, None)):
                on_reserve = max(0.0, km - position - tanks[0])
                if on_reserve > tanks[1] + 1e-9:
                    feasible = False
                    break
                tanks = [max(0.0, tanks[0] - (km - position)), tanks[1] - on_reserve]
                used, position = used + on_reserve, km
                if kind is not None:
                    tanks[kind] = full[kind]
                    bought += kind
            if feasible:
                score = (bought, round(used, 6), size)
                best = score if best is None else min(best, score)
    return best


def test_search_matches_exhaustive_enumeration(monkeypatch):
    rng = random.Random(40)
    solved = with_reserve_stops = 0
    for _ in range(250):
        kms = rng.sample(range(10, 490, 5), 9)
        gas = tuple(enumerate(sorted(kms[:4]), start=1))
        liquid = tuple(enumerate(sorted(kms[4:]), start=11))
        gas_full = rng.randrange(60, 200, 10)
        gas_left = rng.randrange(10, gas_full + 1, 10)
        full = rng.randrange(50, 180, 10)
        residual = rng.randrange(0, full + 1, 10)
        expected = _enumerate(gas, liquid, (gas_left, residual), (gas_full, full))
        result = Trip(monkeypatch, gas=gas, liquid=liquid).plan(
            gas=(gas_left + 20, 20, gas_full + 20), residual=residual + 15, reserve=15,
            full=full + 15,
        )
        plan = result.mixed_fuel_plan
        if result.suggestion_state == "suggested":
            assert expected[:2] == (0, 0)
        elif expected is None:
            assert plan is None and result.suggestion_state.startswith("no_")
        else:
            solved += 1
            with_reserve_stops += expected[0] > 0
            assert plan.reserve_fuel_stop_count == expected[0]
            assert plan.reserve_fuel_distance_meters / 1_000 == pytest.approx(expected[1], abs=1e-3)
            assert len(plan.stops) == expected[2]
    assert solved > 60 and with_reserve_stops > 30


PAYLOAD = {
    "origin": {"latitude": 45.0, "longitude": 9.0},
    "destination": {"latitude": 40.5, "longitude": 9.0},
    "effective_cng_range_km": 230, "estimated_remaining_cng_range_km": 150,
    "reserve_cng_range_km": 30, "maximum_detour_minutes": 10,
    "departure_at": DEPARTURE.isoformat(),
}
MIXED = {"fuel_type": "diesel", "estimated_remaining_range_km": 0, "reserve_range_km": 30,
         "full_range_km": 280}


def _post(payload, provider=None):
    async def send():
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://test"
        ) as client:
            return await client.post("/api/v1/cng/predictive-candidates", json=payload)

    app.dependency_overrides[get_session] = lambda: Mock()
    app.dependency_overrides[get_routing_provider] = lambda: provider
    app.dependency_overrides[get_api_settings] = lambda: Settings(_env_file=None)
    try:
        return asyncio.run(send())
    finally:
        app.dependency_overrides.clear()


def test_api_proposes_a_mixed_plan_and_keeps_the_old_response_shape(monkeypatch):
    trip = Trip(monkeypatch, gas=((1, 100),), liquid=((9, 250),))
    old = _post(PAYLOAD, trip.provider)
    assert old.status_code == 200
    # Released clients reject unknown fields.
    assert "mixed_fuel_plan" not in old.json()
    assert old.json()["suggestion_state"] == "no_complete_itinerary"

    response = _post({**PAYLOAD, "mixed_fuel": MIXED}, trip.provider)
    assert response.status_code == 200
    body = response.json()
    assert set(body) - set(old.json()) == {"mixed_fuel_plan"}
    assert body["suggestion_state"] == "mixed_fuel"
    plan = body["mixed_fuel_plan"]
    assert [(s["fuel_type"], s["mimit_station_id"]) for s in plan["stops"]] == [
        ("cng", "1"), ("diesel", "9"),
    ]
    assert plan["reserve_fuel_stop_count"] == 1
    assert plan["total_trip_duration_seconds"] == pytest.approx(
        plan["total_duration_seconds"] + plan["total_refueling_dwell_seconds"]
    )
    assert body["itinerary"] is None and body["candidates"] == []


@pytest.mark.parametrize("changes", [
    {"mixed_fuel": {**MIXED, "fuel_type": "lpg"}},
    {"fuel_type": "gasoline", "mixed_fuel": MIXED},
    {"mixed_fuel": {**MIXED, "full_range_km": 30}},
    {"mixed_fuel": {**MIXED, "estimated_remaining_range_km": 300}},
    {"mixed_fuel": {**MIXED, "refuel_intermediate_stop_indexes": [0]}},
    {"mixed_fuel": MIXED, "estimated_remaining_gasoline_range_km": 50,
     "reserve_gasoline_range_km": 10},
    # Without a reserve fuel the old rule still applies.
    {"estimated_remaining_cng_range_km": 30},
    {"estimated_remaining_cng_range_km": 0, "reserve_cng_range_km": 0},
])
def test_api_rejects_inconsistent_requests(changes):
    assert _post({**PAYLOAD, **changes}).status_code == 422
