"""What a car route minimizes, from the API field to the Valhalla request."""

import asyncio
import json
from types import SimpleNamespace

import httpx
import pytest
from test_api import FakeRoutingProvider, _post
from test_detours import _MatrixProvider, _request, _spatial_result, _station
from test_valhalla import _adapter

from compass.api.main import app
from compass.candidates.domain import CorridorPolicy
from compass.config import Settings, get_api_settings
from compass.detours.domain import NetworkDetourPolicy
from compass.detours.service import evaluate_cng_detours
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import Coordinate, MatrixRequest, RouteRequest, with_waypoints

A, B, C = Coordinate(45.4642, 9.19), Coordinate(45.4781, 9.2271), Coordinate(45.47, 9.2)
SPEEDS = {"speed_types": ["constrained", "freeflow"]}
ROUTE = {
    "origin": {"latitude": A.latitude, "longitude": A.longitude},
    "destination": {"latitude": B.latitude, "longitude": B.longitude},
}


def _sent(costing="auto", **options):
    """Options that the adapter sends for a route, a route with a stop and a matrix."""
    payloads = []

    def handler(request: httpx.Request) -> httpx.Response:
        payloads.append(json.loads(request.content))
        return httpx.Response(503)

    async def run():
        adapter, client = _adapter(httpx.MockTransport(handler))
        route = RouteRequest(A, B, costing=costing, **options)
        async with client:
            await asyncio.gather(
                adapter.route(route),
                adapter.route_with_waypoints(with_waypoints(route, (C,))),
                adapter.matrix(MatrixRequest((A,), (B,), costing=costing, **options)),
                return_exceptions=True,
            )

    asyncio.run(run())
    assert len(payloads) == 3
    return [payload.get("costing_options") for payload in payloads]


@pytest.mark.parametrize(("optimize_for", "options"), [
    ("time", {}),
    ("distance", {"use_distance": 0.95}),
    ("consumption", {"use_distance": 0.8, "use_highways": 0.45}),
])
def test_routes_and_matrices_use_the_same_weights(optimize_for, options):
    assert _sent(optimize_for=optimize_for) == [{"auto": {**SPEEDS, **options}}] * 3


def test_a_highway_exclusion_wins_over_the_preference_of_an_objective():
    expected = {**SPEEDS, "use_distance": 0.8, "use_highways": 0.0, "exclude_highways": True}
    assert _sent(optimize_for="consumption", allow_highways=False) == [{"auto": expected}] * 3


@pytest.mark.parametrize("costing", ["pedestrian", "bicycle"])
def test_other_travel_modes_ignore_the_objective(costing):
    assert _sent(costing, optimize_for="consumption") == [None] * 3


@pytest.mark.parametrize("request_type", [RouteRequest, MatrixRequest])
def test_unknown_objectives_are_rejected(request_type):
    arguments = (A, B) if request_type is RouteRequest else ((A,), (B,))
    with pytest.raises(ValueError, match="objective"):
        request_type(*arguments, optimize_for="scenic")


def test_station_detours_use_the_objective_of_the_route(monkeypatch):
    async def fake_find(*args, **kwargs):
        return _spatial_result(tuple(_station(index) for index in range(1, 6)))

    monkeypatch.setattr("compass.detours.service.find_corridor_candidates", fake_find)
    provider, request = _MatrixProvider(), _request()
    object.__setattr__(request.corridor_request.route, "optimize_for", "distance")
    asyncio.run(evaluate_cng_detours(
        SimpleNamespace(), provider, request, corridor_policy=CorridorPolicy(),
        detour_policy=NetworkDetourPolicy(matrix_batch_size=2), max_route_geometry_points=100,
    ))
    assert {call.optimize_for for call in provider.matrix_calls} == {"distance"}


def test_api_forwards_the_objective_and_keeps_time_as_default():
    provider = FakeRoutingProvider()
    app.dependency_overrides[get_routing_provider] = lambda: provider
    app.dependency_overrides[get_api_settings] = lambda: Settings(_env_file=None)
    try:
        assert _post("/api/v1/routes", ROUTE).status_code == 200
        assert provider.request.optimize_for == "time"
        assert _post(
            "/api/v1/routes", {**ROUTE, "optimize_for": "consumption"}
        ).status_code == 200
        assert provider.request.optimize_for == "consumption"
        assert _post("/api/v1/routes", {**ROUTE, "optimize_for": "scenic"}).status_code == 422
    finally:
        app.dependency_overrides.clear()

