"""Nearest fuel stations: PostGIS pool, one batched matrix, driving-distance order."""

import asyncio
from collections.abc import AsyncIterator
from datetime import UTC, datetime
from types import SimpleNamespace

import httpx
import pytest
from sqlalchemy.exc import OperationalError

from compass.api.main import app
from compass.config import get_api_settings, get_settings
from compass.db import get_session
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import (
    MatrixCost,
    MatrixRequest,
    MatrixResult,
    RoutingUnavailableError,
)


def _row(station_id: str, distance: float, *, price: bool = True) -> SimpleNamespace:
    observed = datetime(2026, 12, 19, 7, 0, tzinfo=UTC)
    return SimpleNamespace(
        mimit_station_id=station_id, name=f"Station {station_id}", municipality="Verona",
        location_source="mimit", latitude=45.4 + distance / 1e6, longitude=11.0,
        distance_meters=distance, price_id=1 if price else None, unit_price="1.459",
        currency="EUR", unit="kg", service_mode="self", observed_at=observed,
        ingested_at=observed, source_name="mimit",
    )


class MatrixProvider:
    def __init__(self, costs: dict[float, MatrixCost | None] | None = None, *,
                 unavailable: bool = False) -> None:
        self.costs = costs or {}
        self.unavailable = unavailable
        self.requests: list[MatrixRequest] = []

    async def matrix(self, request: MatrixRequest) -> MatrixResult:
        self.requests.append(request)
        if self.unavailable:
            raise RoutingUnavailableError("test")
        return MatrixResult(
            costs=(tuple(self.costs.get(target.latitude) for target in request.targets),),
            provider="valhalla", algorithm="test",
        )


def _get(path: str, params: dict[str, object]) -> httpx.Response:
    async def request() -> httpx.Response:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            return await client.get(path, params=params)

    return asyncio.run(request())


@pytest.fixture
def api(monkeypatch: pytest.MonkeyPatch):
    captured: dict[str, object] = {}

    def install(rows, provider, *, batch: int = 40, failure: Exception | None = None):
        async def rows_for(session, **kwargs):
            captured.update(kwargs)
            if failure:
                raise failure
            return rows

        async def override_session() -> AsyncIterator[object]:
            yield object()

        async def override_provider():
            return provider

        async def override_settings():
            return get_settings().model_copy(update={"valhalla_matrix_batch_size": batch})

        monkeypatch.setattr("compass.api.stations._nearby_station_rows", rows_for)
        app.dependency_overrides[get_session] = override_session
        app.dependency_overrides[get_routing_provider] = override_provider
        app.dependency_overrides[get_api_settings] = override_settings
        return captured

    yield install
    app.dependency_overrides.clear()


def test_orders_by_driving_distance_with_one_batched_matrix(api) -> None:
    rows = [_row("near", 1_000), _row("mid", 2_000, price=False), _row("far", 3_000)]
    provider = MatrixProvider({
        rows[0].latitude: MatrixCost(9_000, 600),  # close as the crow flies, long drive
        rows[1].latitude: MatrixCost(2_500, 240),
        rows[2].latitude: MatrixCost(4_000, 300),
    })
    captured = api(rows, provider)

    response = _get("/api/v1/fuel/stations/nearest", {
        "latitude": 45.4, "longitude": 11.0, "limit": 2, "allow_highways": "false",
        "optimize_for": "consumption",
    })

    assert response.status_code == 200
    body = response.json()
    assert body["road_costs"] == "available"
    assert [s["mimit_station_id"] for s in body["stations"]] == ["mid", "far"]
    assert body["stations"][0]["road_distance_meters"] == 2_500
    assert body["stations"][0]["road_duration_seconds"] == 240
    assert body["stations"][0]["price"] is None  # a missing price never hides a station
    assert body["stations"][1]["price"]["unit"] == "kg"
    assert captured["limit"] == 6  # bounded straight-line pool: three times the result size
    assert captured["radius_meters"] == 50_000
    assert len(provider.requests) == 1
    assert provider.requests[0].allow_highways is False
    assert provider.requests[0].optimize_for == "consumption"
    assert len(provider.requests[0].targets) == 3


def test_matrix_is_batched_and_unreachable_stations_sort_last(api) -> None:
    rows = [_row(str(index), 1_000 * (index + 1)) for index in range(5)]
    costs = {row.latitude: MatrixCost(10_000 - 1_000 * i, 600) for i, row in enumerate(rows)}
    costs[rows[4].latitude] = None
    provider = MatrixProvider(costs)
    api(rows, provider, batch=2)

    body = _get("/api/v1/fuel/stations/nearest", {"latitude": 45.4, "longitude": 11.0}).json()

    assert [len(request.targets) for request in provider.requests] == [2, 2, 1]
    assert [s["mimit_station_id"] for s in body["stations"]] == ["3", "2", "1", "0", "4"]
    assert body["stations"][-1]["road_distance_meters"] is None


def test_routing_failure_keeps_stations_and_prices_in_straight_line_order(api) -> None:
    rows = [_row("a", 1_000), _row("b", 2_000)]
    api(rows, MatrixProvider(unavailable=True))

    body = _get("/api/v1/fuel/stations/nearest", {"latitude": 45.4, "longitude": 11.0}).json()

    assert body["road_costs"] == "unavailable"
    assert [s["mimit_station_id"] for s in body["stations"]] == ["a", "b"]
    assert all(s["road_duration_seconds"] is None for s in body["stations"])
    assert body["stations"][0]["price"]["unit_price"] == 1.459


def test_database_failure_is_a_machine_readable_error(api) -> None:
    api([], MatrixProvider(), failure=OperationalError("select", {}, Exception("down")))

    response = _get("/api/v1/fuel/stations/nearest", {"latitude": 45.4, "longitude": 11.0})

    assert response.status_code == 503
    assert response.json()["code"] == "database_unavailable"


@pytest.mark.parametrize("params", [{"limit": 11}, {"limit": 0}, {"radius_meters": 100_001}])
def test_request_bounds_are_enforced(api, params) -> None:
    api([], MatrixProvider())
    response = _get(
        "/api/v1/fuel/stations/nearest", {"latitude": 45.4, "longitude": 11.0, **params}
    )
    assert response.status_code == 422


def test_existing_nearby_contract_is_unchanged(api) -> None:
    # Installed Android clients reject unknown keys, so the old endpoint must not grow fields.
    api([_row("a", 1_000)], MatrixProvider())
    body = _get("/api/v1/fuel/stations", {"latitude": 45.4, "longitude": 11.0}).json()
    assert set(body[0]) == {
        "mimit_station_id", "fuel_type", "name", "municipality", "location",
        "distance_meters", "price",
    }
