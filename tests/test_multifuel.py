import json
import os
from pathlib import Path

import pytest
from alembic import command
from alembic.config import Config
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, select, text
from sqlalchemy.engine import make_url
from sqlalchemy.orm import Session

from compass.api.main import app
from compass.config import get_settings
from compass.db import get_session
from compass.etl.mimit import parse_fuel_prices
from compass.etl.offline_fuels import export_offline_fuels
from compass.etl.service import ingest_mimit, ingest_osm
from compass.fuels import FUELS, FuelType
from compass.models import Station
from compass.reconciliation.service import normalize_and_reconcile
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import MatrixCost, MatrixResult
from compass.stations.repository import load_station_detail

FIXTURES = Path(__file__).parent / "fixtures"
LPG_ROWS = (
    b"1001|GPL|0.749|1|26/08/2026 18:31:00\n"
    b"1001|GPL|0.799|0|26/08/2026 18:30:00\n"
    b"1002|GPL|0.759|0|26/08/2026 18:31:00\n"
    b"1003|GNL|1.050|0|26/08/2026 18:31:00\n"
    b"1003|L-GNC|1.100|0|26/08/2026 18:31:00\n"
)


def test_mimit_identifies_products_and_preserves_service_mode():
    prices = (FIXTURES / "phase2_mimit_prices.csv").read_bytes() + LPG_ROWS
    data = parse_fuel_prices(prices)
    assert len(data.records) == 7
    dual = [record for record in data.records if record.station_id == "1001"]
    products = {(r.fuel_type, FUELS[r.fuel_type].unit, r.is_self_service) for r in dual}
    assert products == {
        (FuelType.CNG, "kg", False), (FuelType.LPG, "l", True), (FuelType.LPG, "l", False),
    }


def test_fuel_filter_request_validation():
    response = TestClient(app).get(
        "/api/v1/fuel/stations", params={"latitude": 45, "longitude": 9, "fuel_type": "lng"}
    )
    assert response.status_code == 422


@pytest.mark.integration
def test_multifuel_migration_etl_inventory_and_api(monkeypatch, tmp_path):
    dsn = os.getenv("TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("Set TEST_DATABASE_URL to an isolated PostGIS database")
    assert (make_url(dsn).database or "").endswith("_test")
    monkeypatch.setenv("DATABASE_URL", dsn)
    get_settings.cache_clear()
    alembic = Config("alembic.ini")
    engine = create_engine(dsn)
    command.downgrade(alembic, "base")
    command.upgrade(alembic, "0006")
    try:
        stations = (FIXTURES / "phase2_mimit_stations.csv").read_bytes()
        prices = (FIXTURES / "phase2_mimit_prices.csv").read_bytes()
        source = dict(stations_url="fixture:///stations", prices_url="fixture:///prices")
        with Session(engine) as session:
            ingest_mimit(session, stations_content=stations, prices_content=prices, **source)
            station_id = session.scalar(text("""
                INSERT INTO stations (mimit_station_id, current_raw_mimit_station_id, is_active,
                                      field_provenance)
                SELECT mimit_station_id, id, true, '{}'::json FROM raw_mimit_stations
                WHERE mimit_station_id = '1001' RETURNING id
            """))
            session.commit()
        command.upgrade(alembic, "head")
        with Session(engine) as session:
            assert session.get(Station, station_id).fuel_mask == 1
            mixed = b"\n".join(line for line in prices.splitlines()
                               if not line.startswith(b"1002|")) + b"\n" + LPG_ROWS
            ingest_mimit(session, stations_content=stations, prices_content=mixed, **source)
            osm = json.loads((FIXTURES / "phase2_osm_cng.json").read_bytes())
            osm["elements"][0]["tags"]["fuel:lpg"] = "yes"
            ingest_osm(session, content=json.dumps(osm).encode(), source_url="fixture:///osm")
            first = normalize_and_reconcile(session)
            repeat = normalize_and_reconcile(session)
            assert repeat["reused"]
            assert repeat["reconciliation_run_id"] == first["reconciliation_run_id"]
            station = session.get(Station, station_id)
            assert station.fuel_mask == 3 and station.mimit_station_id == "1001"
            masks = session.execute(select(Station.mimit_station_id, Station.fuel_mask)).all()
            assert dict(masks) == {
                "1001": 3, "1002": 2, "1003": 1, "1004": 1,
            }
            assert load_station_detail(session, "1002") is None
            assert load_station_detail(session, "1003", FuelType.LPG) is None
            assert load_station_detail(session, "1001").current_cng_prices[0].unit == "kg"
            dual = load_station_detail(session, "1001", FuelType.LPG)
            assert {(price.unit, price.service_mode) for price in dual.current_cng_prices} == {
                ("l", "self"), ("l", "served"),
            }
            assert export_offline_fuels(session, tmp_path) == 3
            asset = json.loads((tmp_path / "fuel-stations.json").read_bytes())
            assert set(asset["fuels"]) == {"cng", "lpg"}
            assert set(next(row["fuels"] for row in asset["stations"] if row["id"] == "1001")) == {
                "cng", "lpg",
            }

        def test_session():
            with Session(engine) as session:
                yield session

        with monkeypatch.context() as patch:
            patch.setitem(app.dependency_overrides, get_session, test_session)
            client = TestClient(app)
            params = {"latitude": 45.464, "longitude": 9.19, "radius_meters": 100_000}
            old_client = client.get("/api/v1/fuel/stations", params=params)
            new_client = client.get("/api/v1/fuel/stations", params={**params, "fuel_type": "lpg"})
            assert old_client.status_code == new_client.status_code == 200
            assert {row["mimit_station_id"] for row in old_client.json()} == {"1001"}
            assert {row["mimit_station_id"] for row in new_client.json()} == {"1001"}
            assert old_client.json()[0]["price"]["unit"] == "kg"
            assert new_client.json()[0]["price"]["unit"] == "l"
            bologna = {"latitude": 44.495, "longitude": 11.343, "radius_meters": 2_000}
            assert client.get("/api/v1/fuel/stations", params=bologna).json() == []
            result = client.get("/api/v1/fuel/stations", params={**bologna, "fuel_type": "lpg"})
            assert [row["mimit_station_id"] for row in result.json()] == ["1002"]
            firenze = {"latitude": 43.770, "longitude": 11.256, "radius_meters": 2_000}
            result = client.get("/api/v1/fuel/stations", params={**firenze, "fuel_type": "lpg"})
            assert result.json() == []
            result = client.get("/api/v1/fuel/stations", params=firenze)
            assert [row["mimit_station_id"] for row in result.json()] == ["1003"]

            class StraightLineMatrix:
                async def matrix(self, request):
                    return MatrixResult(costs=(tuple(
                        MatrixCost(1_500.0, 120.0) for _ in request.targets
                    ),), provider="valhalla", algorithm="test")

            async def matrix_provider():
                return StraightLineMatrix()

            patch.setitem(app.dependency_overrides, get_routing_provider, matrix_provider)
            nearest = client.get("/api/v1/fuel/stations/nearest", params={
                "latitude": 45.464, "longitude": 9.19, "radius_meters": 100_000,
                "fuel_type": "lpg",
            })
            assert nearest.status_code == 200
            assert nearest.json()["road_costs"] == "available"
            stations = nearest.json()["stations"]
            assert [row["mimit_station_id"] for row in stations] == ["1001"]
            assert stations[0]["price"]["unit"] == "l"
            assert stations[0]["road_duration_seconds"] == 120.0
        command.downgrade(alembic, "0006")
        with engine.connect() as connection:
            assert connection.scalar(text(
                "SELECT is_active FROM stations WHERE mimit_station_id='1002'"
            )) is False
            assert connection.scalar(text(
                "SELECT count(*) FROM station_prices WHERE fuel_type='lpg'"
            )) == 3
    finally:
        command.downgrade(alembic, "base")
        engine.dispose()
        get_settings.cache_clear()
