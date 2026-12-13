import json
import os

import httpx
import osmium
import pytest
from osmium.osm import mutable

from compass.config import Settings
from compass.enforcement.osm import parse_report
from compass.etl.acquisition import AcquisitionError
from compass.etl.osm import parse_cng_features
from compass.etl.osm_cache import PBF, payload, snapshot
from compass.etl.osm_pbf import extract


def pbf(path, *, observed="2026-12-13T00:00:00Z", with_enforcement=True):
    header = osmium.io.Header()
    header.set("osmosis_replication_timestamp", observed)
    fuel = {"amenity": "fuel", "fuel:cng": "yes"}
    with osmium.SimpleWriter(path, header=header) as writer:
        writer.add_node(mutable.Node(id=1, location=(10.0, 45.0), tags=fuel))
        writer.add_node(mutable.Node(id=2, location=(10.1, 45.1)))
        writer.add_node(mutable.Node(id=3, location=(10.2, 45.3)))
        writer.add_node(mutable.Node(
            id=4, location=(10.3, 45.3),
            tags={"highway": "speed_camera"} if with_enforcement else {},
        ))
        writer.add_node(mutable.Node(id=5, location=(10.4, 45.4)))
        writer.add_way(mutable.Way(id=10, nodes=[2, 3, 2], tags=fuel))
        writer.add_way(mutable.Way(id=11, nodes=[2, 3, 5, 2]))
        writer.add_way(mutable.Way(id=12, nodes=[2, 4, 5], tags={"highway": "primary"}))
        writer.add_way(mutable.Way(id=13, nodes=[3, 5], tags={"highway": "secondary"}))
        writer.add_relation(mutable.Relation(
            id=20, members=[("w", 11, "outer")], tags={**fuel, "type": "multipolygon"},
        ))
        if with_enforcement:
            tags = {"type": "enforcement", "enforcement": "average_speed"}
            writer.add_relation(mutable.Relation(
                id=21, members=[("n", 4, "device"), ("n", 2, "from"), ("n", 5, "to")], tags=tags,
            ))
            writer.add_relation(mutable.Relation(id=22, members=[("n", 300, "from")], tags=tags))
    return path.read_bytes()


def test_extraction_preserves_fuel_geometry_and_enforcement_topology(tmp_path):
    file = tmp_path / PBF
    pbf(file)
    cng, enforcement = extract(file)
    stations, observed = parse_cng_features(json.dumps(cng).encode())
    assert observed.isoformat() == "2026-12-13T00:00:00+00:00"
    assert {(item.osm_type, item.osm_id) for item in stations.records} == {
        ("node", 1), ("way", 10), ("relation", 20),
    }
    assert all(item.latitude and item.longitude for item in stations.records)
    controls = parse_report(json.dumps(enforcement).encode())
    assert {item["source_key"] for item in controls.controls} == {"osm:node:4", "osm:relation:21"}
    assert controls.rejected[0]["source_key"] == "osm:relation:22"
    relation = controls.controls[1]["raw"]
    assert {road["id"] for road in relation["road_ways"]} == {12, 13}
    assert [point["lon"] for point in relation["road_ways"][0]["geometry"]] == [10.1, 10.3, 10.4]


def test_atomic_cache_reuses_extract_and_preserves_previous_snapshot(tmp_path):
    settings = Settings(osm_cache_path=str(tmp_path / "cache"))
    good = pbf(tmp_path / "good.osm.pbf")
    incomplete = pbf(tmp_path / "incomplete.osm.pbf", with_enforcement=False)
    responses = iter([
        httpx.Response(307, headers={"location": "italy-261212.osm.pbf"}),
        httpx.Response(200, stream=httpx.ByteStream(good), headers={
            "content-length": str(len(good)), "etag": '"first"',
        }),
        httpx.Response(304),
        httpx.Response(200, stream=httpx.ByteStream(incomplete), headers={
            "content-length": str(len(incomplete)),
        }),
    ])
    requests = []

    def serve(request):
        requests.append(request)
        return next(responses)

    transport = httpx.MockTransport(serve)
    with snapshot(settings, transport=transport) as first:
        assert (first / PBF).read_bytes() == good
        assert payload(first, "cng").source_url.startswith("https://download.geofabrik.de/")
    with snapshot(settings, transport=transport) as cached:
        assert cached == first
    assert len(requests) == 2
    assert requests[1].url.path.endswith("/italy-261212.osm.pbf")
    checked = tmp_path / "cache" / "checked"
    os.utime(checked, (0, 0))
    with snapshot(settings, transport=transport) as unchanged:
        assert unchanged == first
    assert requests[2].headers["if-none-match"] == '"first"'
    os.utime(checked, (0, 0))
    with pytest.raises(ValueError, match="inventory is empty"), snapshot(
        settings, transport=transport,
    ):
        pytest.fail("Incomplete PBF must never be published")
    assert (tmp_path / "cache" / "latest").resolve() == first
    assert (first / PBF).read_bytes() == good
    with pytest.raises(AcquisitionError, match="retry cooldown"), snapshot(
        settings, transport=transport,
    ):
        pytest.fail("A failed download must be throttled")
    assert len(requests) == 4


@pytest.mark.parametrize("response", [
    httpx.Response(302, headers={"location": "https://example.test/italy-latest.osm.pbf"}),
    httpx.Response(200, stream=httpx.ByteStream(b"trunc"), headers={"content-length": "123"}),
    httpx.Response(200, stream=httpx.ByteStream(b"large"), headers={"content-length": "999"}),
    httpx.Response(503),
])
def test_bad_download_never_creates_a_cached_snapshot(tmp_path, response):
    settings = Settings(osm_cache_path=str(tmp_path), osm_pbf_max_download_bytes=150)
    with pytest.raises(AcquisitionError), snapshot(
        settings, transport=httpx.MockTransport(lambda _: response),
    ):
        pytest.fail("Failed downloads must never be published")
    assert not (tmp_path / "latest").exists()


@pytest.mark.integration
def test_geofabrik_snapshot_imports_both_datasets_into_postgis(tmp_path, monkeypatch):
    from alembic import command
    from alembic.config import Config
    from sqlalchemy import create_engine, select, text
    from sqlalchemy.engine import make_url
    from sqlalchemy.orm import Session

    from compass.config import get_settings
    from compass.enforcement.importer import ingest
    from compass.etl.service import ingest_osm
    from compass.models import RawOsmCngFeature

    url = os.getenv("TEST_DATABASE_URL")
    if not url:
        pytest.skip("Set TEST_DATABASE_URL to an isolated PostGIS database")
    assert (make_url(url).database or "").endswith("_test")
    monkeypatch.setenv("DATABASE_URL", url)
    get_settings.cache_clear()
    command.upgrade(Config("alembic.ini"), "head")
    raw = pbf(tmp_path / "source.osm.pbf")
    transport = httpx.MockTransport(lambda _: httpx.Response(
        200, stream=httpx.ByteStream(raw), headers={"content-length": str(len(raw))},
    ))
    settings = Settings(osm_cache_path=str(tmp_path / "cache"))
    engine = create_engine(url)
    try:
        with snapshot(settings, transport=transport) as cached:
            source = payload(cached, "cng")
            with Session(engine) as session:
                run = ingest_osm(
                    session, content=source.content, source_url=source.source_url,
                    fetched_at=source.fetched_at,
                )
                assert set(session.scalars(select(RawOsmCngFeature.osm_type).where(
                    RawOsmCngFeature.ingestion_run_id == run["run_id"]
                ))) == {"node", "way", "relation"}
            with Session(engine) as session:
                result = ingest(session, payload(cached, "enforcement"), "PBF_TEST")
                assert result["count"] == 2
                assert result["rejected_count"] == 1
                active = session.execute(text("""
                    SELECT count(*) FROM enforcement_controls
                    WHERE scope='PBF_TEST' AND active
                      AND ST_DWithin(
                        location, ST_SetSRID(ST_MakePoint(10.3,45.3),4326)::geography, 100
                      )
                """)).scalar_one()
                assert active == 2
    finally:
        engine.dispose()
        get_settings.cache_clear()
