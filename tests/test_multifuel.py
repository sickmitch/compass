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
from compass.candidates.repository import PostgisCandidateRepository
from compass.config import get_settings
from compass.db import get_session
from compass.etl.mimit import MimitParseError, parse_fuel_prices
from compass.etl.offline_fuels import export_offline_fuels, export_offline_liquid_fuels
from compass.etl.service import ingest_mimit, ingest_osm
from compass.fuels import FUELS, FuelType, osm_fuel_mask
from compass.models import (
    IngestionRun,
    OsmFeature,
    Station,
    StationCurrentPrice,
    StationOsmLink,
)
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


# Product names published by MIMIT on 25 December 2026, one row each.
LIQUID_LABELS = (
    "Benzina", "Gasolio", "Blue Diesel", "HVOlution", "Supreme Diesel", "HVO", "Blue Super",
    "Hi-Q Diesel", "Gasolio speciale", "HiQ Perform+", "Gasolio Premium", "Benzina speciale",
    "Benzina WR 100", "HVO100", "Benzina Shell V Power", "Benzina Energy 98 ottani",
    "Benzina Plus 98", "HiQ Perform B100 Ottani", "Benzina Speciale 98 Ottani",
    "Benzina 100 ottani", "Benzina 102 Ottani",
)


def _prices(*rows: str) -> bytes:
    header = "Estrazione del 2026-12-25\nidImpianto|descCarburante|prezzo|isSelf|dtComu\n"
    return (header + "\n".join(rows) + "\n").encode()


def test_mimit_keeps_only_ordinary_gasoline_and_diesel():
    data = parse_fuel_prices(_prices(*(
        f"3001|{label}|1.7{index:02}|1|24/12/2026 19:30:14"
        for index, label in enumerate(LIQUID_LABELS)
    )))
    assert [(row.source_fuel_name, row.fuel_type) for row in data.records] == [
        ("Benzina", FuelType.GASOLINE), ("Gasolio", FuelType.DIESEL),
    ]
    assert {FUELS[row.fuel_type].unit for row in data.records} == {"l"}


def test_malformed_liquid_price_is_counted_without_blocking_gas():
    good = "3001|Metano|1.399|0|24/12/2026 19:30:14"
    data = parse_fuel_prices(_prices(good, "3001|Benzina|0.000|1|24/12/2026 19:30:14"))
    assert [row.fuel_type for row in data.records] == [FuelType.CNG]
    assert data.rows_rejected == 1
    with pytest.raises(MimitParseError):
        parse_fuel_prices(_prices(good, "3001|GPL|0.000|1|24/12/2026 19:30:14"))


def test_osm_mask_never_infers_a_product():
    assert osm_fuel_mask({"amenity": "fuel"}) == 0
    assert osm_fuel_mask({"fuel:diesel": "yes", "fuel:cng": "no"}) == 8
    assert osm_fuel_mask({"fuel:octane_95": "yes", "fuel:lpg": "yes"}) == 6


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


LIQUID_STATIONS = """Estrazione del 2026-12-25
idImpianto|Gestore|Bandiera|Tipo Impianto|Nome Impianto|Indirizzo|Comune|Provincia|\
Latitudine|Longitudine
1|G|Eni|Stradale|Metano Uno|Via 1|Milano|MI|45.460000|9.190000
2|G|Eni|Stradale|Benzina Due|Via 2|Milano|MI|45.460200|9.190000
3|G|Eni|Stradale|Gasolio Tre|Via 3|Lodi|LO|45.310000|9.500000
4|G|Eni|Stradale|Tutti Quattro|Via 4|Pavia|PV|45.180000|9.150000
"""
GAS_ROWS = (
    "1|Metano|1.399|0|24/12/2026 19:30:14", "4|Metano|1.410|0|24/12/2026 19:30:14",
    "4|GPL|0.749|0|24/12/2026 19:30:14",
)
LIQUID_ROWS = (
    "1|Benzina|1.749|1|24/12/2026 19:30:14", "2|Benzina|1.739|1|24/12/2026 19:30:14",
    "2|Benzina|1.939|0|24/12/2026 19:30:14", "3|Gasolio|1.659|1|24/12/2026 19:30:14",
    "4|Benzina|1.759|1|24/12/2026 19:30:14", "4|Gasolio|1.669|1|24/12/2026 19:30:14",
)


def _osm_node(osm_id: int, lat: float, lon: float, **fuels: str) -> dict:
    tags = {"amenity": "fuel", "opening_hours": f"Mo-Su 0{osm_id}:00-22:00"}
    return {"type": "node", "id": osm_id, "lat": lat, "lon": lon,
            "tags": tags | {f"fuel:{key}": value for key, value in fuels.items()}}


# Node 1 is the CNG station; it also sells gasoline and sits next to station 2.
GAS_NODES = (_osm_node(1, 45.46, 9.19, cng="yes", octane_95="yes"),
             _osm_node(4, 45.18, 9.15, cng="yes", lpg="yes", diesel="yes"))
LIQUID_NODES = (_osm_node(2, 45.4601, 9.19, octane_95="yes"),
                _osm_node(3, 45.31, 9.5, diesel="yes"))


def _import(session: Session, rows, nodes) -> dict:
    ingest_mimit(
        session, stations_content=LIQUID_STATIONS.encode(), prices_content=_prices(*rows),
        stations_url="fixture:///stations", prices_url="fixture:///prices",
    )
    payload = {"observed_at": "2026-12-25T00:00:00Z", "elements": list(nodes)}
    ingest_osm(session, content=json.dumps(payload).encode(), source_url="fixture:///osm")
    return normalize_and_reconcile(session)


def _masks(session: Session) -> dict[str, int]:
    return dict(session.execute(
        select(Station.mimit_station_id, Station.fuel_mask).where(Station.is_active)
    ).all())


def _links(session: Session) -> dict[str, int]:
    return dict(session.execute(
        select(Station.mimit_station_id, OsmFeature.osm_id)
        .join(StationOsmLink, StationOsmLink.station_id == Station.id)
        .join(OsmFeature, OsmFeature.id == StationOsmLink.osm_feature_id)
    ).all())


def _offline(session: Session, directory: Path) -> dict:
    export_offline_fuels(session, directory)
    document = json.loads((directory / "fuel-stations.json").read_bytes())
    document.pop("generatedAt")
    for station in document["stations"]:
        for price in station["prices"]:
            price.pop("ingestedAt")
    return document


@pytest.mark.integration
def test_liquid_fuels_leave_gas_data_unchanged_and_downgrade_cleanly(monkeypatch, tmp_path):
    dsn = os.getenv("TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("Set TEST_DATABASE_URL to an isolated PostGIS database")
    assert (make_url(dsn).database or "").endswith("_test")
    monkeypatch.setenv("DATABASE_URL", dsn)
    get_settings.cache_clear()
    alembic = Config("alembic.ini")
    engine = create_engine(dsn)
    command.downgrade(alembic, "base")
    command.upgrade(alembic, "head")
    try:
        with Session(engine) as session:
            _import(session, GAS_ROWS, GAS_NODES)
            gas_links, gas_offline = _links(session), _offline(session, tmp_path)
            assert gas_links == {"1": 1, "4": 4}

            _import(session, GAS_ROWS + LIQUID_ROWS, GAS_NODES + LIQUID_NODES)
            # One, two and four products share one row and one MIMIT ID.
            assert _masks(session) == {"1": 5, "2": 4, "3": 8, "4": 15}
            assert _links(session) == gas_links | {"2": 2, "3": 3}
            assert _offline(session, tmp_path) == gas_offline

            assert export_offline_liquid_fuels(session, tmp_path) == 4
            liquid = json.loads((tmp_path / "liquid-fuel-stations.json").read_bytes())
            assert liquid["fuels"] == ["diesel", "gasoline"]
            # A station that also sells gas appears here with its liquid products only.
            assert {row["id"]: row["fuels"] for row in liquid["stations"]} == {
                "1": ["gasoline"], "2": ["gasoline"], "3": ["diesel"],
                "4": ["gasoline", "diesel"],
            }
            for row in liquid["stations"]:
                assert {price["fuel"] for price in row["prices"]} <= set(row["fuels"])

            repository = PostgisCandidateRepository(session)
            corridor = {"route_wkt": "LINESTRING(9.5 45.31,9.3 45.4,9.19 45.46,9.15 45.18)",
                        "radius_meters": 2_000}
            for fuel_type, expected in (
                (FuelType.GASOLINE, ["1", "2", "4"]), (FuelType.DIESEL, ["3", "4"]),
            ):
                found = repository.along_route(**corridor, fuel_type=fuel_type)
                assert sorted(row.mimit_station_id for row in found.candidates) == expected
                assert found.corridor_candidate_count == len(expected)
                fractions = [row.route_fraction for row in found.candidates]
                assert fractions == sorted(fractions)
                # The indexed query agrees with the original one on the same stations.
                reference = repository.within_corridor(
                    **corridor, limit=10, fuel_type=fuel_type,
                )
                assert {row.station_id for row in reference.candidates} == {
                    row.station_id for row in found.candidates
                }
            assert repository.along_route(
                **corridor, fuel_type=FuelType.DIESEL, excluded_mimit_station_ids=("3", "4"),
            ).candidates == ()
            assert load_station_detail(session, "2") is None
            assert [
                (price.unit, price.service_mode, str(price.unit_price))
                for price in load_station_detail(session, "2", FuelType.GASOLINE).current_cng_prices
            ] == [("l", "self", "1.739"), ("l", "served", "1.939")]
            session.rollback()

        command.downgrade(alembic, "0007")
        with Session(engine) as session:
            assert _masks(session) == {"1": 1, "4": 3}
            assert set(session.scalars(select(StationCurrentPrice.fuel_type))) == {"cng", "lpg"}
            # The previous ETL must not normalize a run that carried liquid fuels.
            assert set(session.scalars(select(IngestionRun.status).where(
                IngestionRun.source_name == "osm_cng"
            ))) == {"superseded"}
            session.rollback()

        command.upgrade(alembic, "head")
        with Session(engine) as session:
            _import(session, GAS_ROWS + LIQUID_ROWS, GAS_NODES + LIQUID_NODES)
            assert _masks(session) == {"1": 5, "2": 4, "3": 8, "4": 15}
            assert _links(session) == gas_links | {"2": 2, "3": 3}
    finally:
        command.downgrade(alembic, "base")
        engine.dispose()
        get_settings.cache_clear()
