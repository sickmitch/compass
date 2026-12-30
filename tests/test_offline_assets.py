import gzip
import hashlib
import importlib.util
import json
from datetime import datetime
from pathlib import Path

import pytest

spec = importlib.util.spec_from_file_location(
    "offline_assets", "docker_host/tools/build-offline-assets.py"
)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def stage(tmp_path):
    folder = tmp_path / "stage"
    folder.mkdir(exist_ok=True)
    for name in module.NAMES:
        (folder / f"{name}.zip").write_bytes(name.encode())
    return folder


def publish(tmp_path, date):
    instant = datetime.fromisoformat(date)
    slot = instant.astimezone(module.ZoneInfo("Europe/Rome")).strftime("%d%m%Y")
    record = module.publish(stage(tmp_path), tmp_path, instant, "family", date=slot)
    module.atomic_json(tmp_path / "latest.json", record)
    return record


def test_four_names_use_slot_date_and_sha256(tmp_path):
    record = publish(tmp_path, "2026-11-21T23:30:00+00:00")
    assert set(record["files"]) == {f"{name}_22112026.zip" for name in module.NAMES}
    for name, metadata in record["files"].items():
        content = (tmp_path / name).read_bytes()
        assert metadata == {"bytes": len(content), "sha256": hashlib.sha256(content).hexdigest()}
    assert json.loads((tmp_path / "latest.json").read_text()) == record
    assert module.read_set(tmp_path, "22112026") == record


def test_rerun_same_date_keeps_the_candidate_without_activating_it(tmp_path):
    first = publish(tmp_path, "2026-11-21T10:00:00+01:00")
    (tmp_path / "latest.json").unlink()
    (tmp_path / "stage" / "nord-est.zip").unlink()  # next build has separate files
    (tmp_path / "stage" / "nord-est.zip").write_bytes(b"changed")
    again = module.publish(
        tmp_path / "stage",
        tmp_path,
        datetime.fromisoformat("2026-11-21T20:00:00+01:00"),
        "different",
        date="21112026",
    )
    assert again == first
    assert (tmp_path / "nord-est_21112026.zip").read_bytes() == b"nord-est"
    assert not (tmp_path / "latest.json").exists()


def test_partial_publish_rolls_back_without_touching_previous_set(tmp_path, monkeypatch):
    first = publish(tmp_path, "2026-11-14T10:00:00+01:00")
    link = module.os.link
    calls = []

    def fail(source, target):
        calls.append(target)
        if len(calls) == 3:
            raise OSError("disk full")
        link(source, target)

    monkeypatch.setattr(module.os, "link", fail)
    with pytest.raises(OSError, match="disk full"):
        publish(tmp_path, "2026-11-21T10:00:00+01:00")
    assert not list(tmp_path.glob("*_21112026.zip"))
    assert json.loads((tmp_path / "latest.json").read_text()) == first
    assert module.read_set(tmp_path, "14112026") == first


def test_retention_keeps_only_latest_and_preserves_unrelated_files(tmp_path):
    for date in ("2026-10-31", "2026-11-07", "2026-11-14"):
        publish(tmp_path, date + "T10:00:00+01:00")
    unrelated = tmp_path / "personal.zip"
    unrelated.write_bytes(b"keep")
    module.prune(tmp_path)
    assert not list(tmp_path.glob("*_31102026.zip"))
    assert module.read_set(tmp_path, "07112026") is None
    assert not list(tmp_path.glob("*_07112026.zip"))
    assert module.read_set(tmp_path, "14112026")
    assert unrelated.read_bytes() == b"keep"


@pytest.mark.parametrize("failure", ["build", "probe", "export", "remote", None])
def test_pipeline_failures_preserve_published_set_and_cleanup(tmp_path, monkeypatch, failure):
    output, work = tmp_path / "output", tmp_path / "work"
    output.mkdir()
    previous = publish(output, "2026-11-14T10:00:00+01:00")
    monkeypatch.setattr(module, "OUTPUT", output)
    monkeypatch.setattr(module, "WORK", work)
    token_file = tmp_path / "fixture-auth"
    token_file.write_text("fixture")
    fuel_inventory = tmp_path / "fuel-stations.json"
    fuel_inventory.write_text('{"schemaVersion": 1, "fuels": ["cng", "lpg"], "stations": []}')
    monkeypatch.setattr(module, "FUEL_INVENTORY", fuel_inventory)
    monkeypatch.setattr(module, "street_index", lambda snapshot: tmp_path / "streets.tsv")
    monkeypatch.setattr(module, "TOKEN", token_file)
    monkeypatch.setattr(module, "now", lambda: datetime.fromisoformat("2026-11-21T10:00:00+01:00"))
    calls = []

    def action(phase):
        calls.append(phase)
        if phase == failure:
            raise RuntimeError(phase)

    def build(folder):
        folder.mkdir()
        action("build")

    def export(folder, staging, regions, *, streets):
        assert streets == tmp_path / "streets.tsv"
        action("export")
        for name in module.NAMES:
            (staging / f"{name}.zip").write_bytes(b"new")
        return "new-family"

    monkeypatch.setattr(module, "build_graph", build)
    monkeypatch.setattr(module, "probe_export", lambda *args: action("probe"))
    monkeypatch.setattr(module, "publish_remote", lambda *args: action("remote"))
    monkeypatch.setattr(module, "generate", export)
    if failure:
        with pytest.raises(RuntimeError, match=failure):
            module.main()
        assert json.loads((output / "latest.json").read_text()) == previous
    else:
        module.main()
        assert calls == ["build", "export", "probe", "remote"]
        assert module.read_set(output, "21112026")["graph_family"] == "new-family"
        module.main()
        assert calls == ["build", "export", "probe", "remote", "remote"]
    assert not list(work.iterdir())
    assert not list(output.glob(".compass-offline-stage-*"))
    assert module.read_set(output, "14112026") == (previous if failure else None)


def test_build_uses_isolated_fresh_directory_and_checks_output(tmp_path, monkeypatch):
    calls = []
    monkeypatch.setattr(
        module.subprocess, "run", lambda *args, **kwargs: calls.append((args, kwargs))
    )
    folder = tmp_path / "offline-build-example"
    with pytest.raises(RuntimeError, match="did not produce"):
        module.build_graph(folder)
    args, kwargs = calls[0]
    assert args[0] == ["python3", "/opt/compass/build-valhalla-graph.py", str(folder)]
    assert kwargs["env"]["path_extension"] == folder.name
    assert kwargs["env"]["serve_tiles"] == "False"
    assert kwargs["check"] is True


def test_actual_region_configuration_has_four_overlapping_areas():
    regions = json.loads(Path("docker_host/tools/offline-regions.json").read_text())
    assert {r["id"] for r in regions} == set(module.NAMES)
    assert len(regions) == 4
    for left, right in zip(regions, regions[1:], strict=False):
        a, b = left["bounds"], right["bounds"]
        assert max(a[0], b[0]) <= min(a[2], b[2])
        assert max(a[1], b[1]) <= min(a[3], b[3])


@pytest.mark.parametrize("route_ok", [True, False])
def test_native_probe_checks_routes_and_always_stops_router(tmp_path, monkeypatch, route_ok):
    from types import SimpleNamespace

    stopped, requests = [], []
    process = SimpleNamespace(
        poll=lambda: None,
        terminate=lambda: stopped.append("terminate"),
        wait=lambda **kw: stopped.append("wait"),
    )
    monkeypatch.setattr(module.subprocess, "Popen", lambda *args, **kw: process)

    def probe(path, *, timeout, payload=None):
        if path == "/status":
            return {}
        assert path == "/route"
        requests.append(payload)
        return {"trip": {"status": 0 if route_ok else 1}}

    monkeypatch.setattr(module, "_router_probe", probe)
    regions = json.loads(Path("docker_host/tools/offline-regions.json").read_text())
    if route_ok:
        module.probe_graph(tmp_path, regions)
        assert len(requests) == 7
    else:
        with pytest.raises(RuntimeError, match="route validation failed"):
            module.probe_graph(tmp_path, regions)
    assert stopped == ["terminate", "wait"]


def test_four_real_zip_exports_share_the_same_graph(tmp_path):
    import io
    import tarfile
    import zipfile

    regions = json.loads(Path("docker_host/tools/offline-regions.json").read_text())
    paths = {"0/003/017.gph"}
    for region in regions:
        lat, lon = region["probe"][0]
        tile = int((lat + 90) / 0.25) * 1440 + int((lon + 180) / 0.25)
        digits = f"{tile:09d}"
        paths.add(f"2/{digits[:3]}/{digits[3:6]}/{digits[6:]}.gph")
    with tarfile.open(tmp_path / "valhalla_tiles.tar", "w") as archive:
        for name in sorted(paths):
            entry = tarfile.TarInfo(name)
            entry.size = 1
            archive.addfile(entry, io.BytesIO(b"x"))
    inventory_path = tmp_path / "fuel-stations.json"
    lat, lon = regions[0]["probe"][0]
    inventory_path.write_text(json.dumps({
        "schemaVersion": 1, "generatedAt": "2026-12-16T10:00:00+00:00",
        "fuels": ["cng", "lpg"],
        "stations": [{"id": "1001", "latitude": lat, "longitude": lon, "fuels": ["lpg"]}],
    }))
    streets = tmp_path / "streets.tsv"
    streets.write_text(
        "#compass-street-index\t1\t2026-12-20T00:00:00+00:00\t2026-12-20T00:00:00Z\t"
        + "a" * 64 + "\n"
        "C\t0\tLontano\tXX\n"
        f"C\t1\tVicino\tVV\n"
        f"L\tn1\tVicino\tvillage\t1\t{lat:.6f}\t{lon:.6f}\n"
        f"S\tw2\tVia Roma\t1\t{lat:.6f}\t{lon:.6f}\tVia Antica\n"
        "S\tw3\tVia Fuori\t0\t-10.000000\t-10.000000\t\n"
        f"S\tw4\tStrada Senza Comune\t-1\t{lat:.6f}\t{lon:.6f}\t\n"
    )
    liquid_path = tmp_path / "liquid-fuel-stations.json"
    liquid_path.write_text(json.dumps({
        "schemaVersion": 1, "generatedAt": "2026-12-16T10:00:00+00:00",
        "fuels": ["diesel", "gasoline"],
        "stations": [
            {"id": "2001", "latitude": lat, "longitude": lon, "fuels": ["diesel"]},
            {"id": "2002", "latitude": 0, "longitude": 0, "fuels": ["gasoline"]},
        ],
    }))
    family = module.generate(
        tmp_path, tmp_path / "export", regions, inventory_path=inventory_path,
        liquid_path=liquid_path, streets=streets,
    )
    packed = (tmp_path / "export" / f"{regions[0]['id']}-liquid-fuels.json.gz").read_bytes()
    assert packed[:4] == b"\x1f\x8b\x08\x00"
    liquid = json.loads(gzip.decompress(packed))
    assert liquid["fuels"] == ["diesel", "gasoline"]
    assert [station["id"] for station in liquid["stations"]] == ["2001"]
    with zipfile.ZipFile(tmp_path / "export" / f"{regions[0]['id']}.zip") as package:
        inventory = package.read("fuel-stations.json")
        manifest = json.loads(package.read("manifest.json"))
        assert json.loads(inventory)["stations"][0]["id"] == "1001"
        assert manifest["fuelInventory"]["sha256"] == hashlib.sha256(inventory).hexdigest()
        regional = package.read("streets.tsv")
        assert manifest["streetIndex"] == {
            "bytes": len(regional), "sha256": hashlib.sha256(regional).hexdigest(),
        }
        assert regional.decode().splitlines()[1:] == [
            "C\t0\tVicino\tVV",
            f"L\tn1\tVicino\tvillage\t0\t{lat:.6f}\t{lon:.6f}",
            f"S\tw2\tVia Roma\t0\t{lat:.6f}\t{lon:.6f}\tVia Antica",
            f"S\tw4\tStrada Senza Comune\t-1\t{lat:.6f}\t{lon:.6f}\t",
        ]
    for name in module.NAMES:
        with zipfile.ZipFile(tmp_path / "export" / f"{name}.zip") as package:
            manifest = json.loads(package.read("manifest.json"))
            assert manifest["graphFamily"] == family
            assert manifest["engineVersion"] == "3.9.0"
            assert package.testzip() is None
            assert set(package.namelist()) == {
                "manifest.json", "fuel-stations.json", "streets.tsv",
                *(tile["path"] for tile in manifest["tiles"]),
            }
            assert all(tile["path"] in paths for tile in manifest["tiles"])


def test_gasoline_and_diesel_files_follow_their_set(tmp_path):
    for date in ("2026-11-14", "2026-11-21"):
        folder = stage(tmp_path)
        for name in module.NAMES:
            (folder / f"{name}-liquid-fuels.json.gz").write_bytes(b"liquid " + name.encode())
        record = publish(tmp_path, date + "T10:00:00+01:00")
    assert set(record["files"]) == {f"{name}_21112026.zip" for name in module.NAMES}
    assert set(record["liquid_fuels"]) == {
        f"{name}_21112026_liquid-fuels.json.gz" for name in module.NAMES
    }
    module.prune(tmp_path)
    assert len(list(tmp_path.glob("*_liquid-fuels.json.gz"))) == 4
    assert not list(tmp_path.glob("*_14112026*"))

    (tmp_path / "centro_21112026_liquid-fuels.json.gz").unlink()
    with pytest.raises(ValueError, match="missing or changed"):
        module.read_set(tmp_path, "21112026")


def test_incomplete_gasoline_and_diesel_files_are_not_published(tmp_path):
    (stage(tmp_path) / "centro-liquid-fuels.json.gz").write_bytes(b"liquid")
    with pytest.raises(FileNotFoundError):
        publish(tmp_path, "2026-11-21T10:00:00+01:00")
    assert not list(tmp_path.glob("set-*.json"))


def test_cleanup_can_resume_after_partial_deletion(tmp_path):
    publish(tmp_path, "2026-11-14T10:00:00+01:00")
    latest = publish(tmp_path, "2026-11-21T10:00:00+01:00")
    (tmp_path / "nord-est_14112026.zip").unlink()
    module.prune(tmp_path)
    assert not list(tmp_path.glob("*_14112026.zip"))
    assert module.read_set(tmp_path, "14112026") is None
    assert module.read_set(tmp_path, "21112026") == latest


def test_prune_removes_files_that_lost_their_manifest(tmp_path):
    latest = publish(tmp_path, "2026-11-21T10:00:00+01:00")
    leftovers = ["centro_07112026.zip", "centro_07112026_liquid-fuels.json.gz",
                 "set-14112026.json", "set-07112026.json.tmp"]
    unrelated = ["centro_backup.zip", "piemonte_07112026.zip", "set-notes.json",
                 ".compass-offline.lock"]
    for name in leftovers + unrelated:
        (tmp_path / name).write_bytes(b"not a manifest")
    module.prune(tmp_path)
    assert not [name for name in leftovers if (tmp_path / name).exists()]
    assert all((tmp_path / name).is_file() for name in unrelated)
    assert module.read_set(tmp_path, "21112026") == latest


def test_broken_latest_never_deletes_previous(tmp_path):
    previous = publish(tmp_path, "2026-11-14T10:00:00+01:00")
    publish(tmp_path, "2026-11-21T10:00:00+01:00")
    (tmp_path / "nord-est_21112026.zip").unlink()
    with pytest.raises(ValueError):
        module.prune(tmp_path)
    assert module.read_set(tmp_path, "14112026") == previous


def test_prune_removes_legacy_national_package_after_success(tmp_path):
    previous = publish(tmp_path, "2026-11-14T10:00:00+01:00")
    archive = tmp_path / "italia_14112026.zip"
    archive.write_bytes(b"old")
    previous["files"][archive.name] = {"bytes": 3, "sha256": hashlib.sha256(b"old").hexdigest()}
    module.atomic_json(tmp_path / "set-14112026.json", previous)
    publish(tmp_path, "2026-11-21T10:00:00+01:00")
    module.prune(tmp_path)
    assert not archive.exists()
    assert len(list(tmp_path.glob("*_*.zip"))) == 4


def test_rejects_archive_above_release_asset_limit_before_linking(tmp_path):
    candidate = stage(tmp_path)
    with (candidate / "centro.zip").open("wb") as stream:
        stream.truncate(module.MAX_ZIP_BYTES + 1)
    with pytest.raises(ValueError, match="release asset limit"):
        module.publish(candidate, tmp_path, datetime.now(module.UTC), "family", date="13122026")
    assert not list(tmp_path.glob("set-*.json"))


def test_offline_router_redirect_is_rejected(monkeypatch):
    from unittest.mock import Mock

    conn = Mock()
    conn.getresponse.return_value.status = 302
    constructor = Mock(return_value=conn)
    monkeypatch.setattr(module.http.client, "HTTPConnection", constructor)
    with pytest.raises(OSError, match="HTTP 302"):
        module._router_probe("/route", payload={"costing": "auto"}, timeout=2)
    constructor.assert_called_once_with("127.0.0.1", 8002, timeout=2)
    conn.request.assert_called_once()
    conn.close.assert_called_once()


def test_street_index_must_match_the_cached_pbf(tmp_path):
    generation = tmp_path / "osm-abc-v2"
    generation.mkdir()
    (tmp_path / "latest").symlink_to(generation.name)
    (generation / "source.json").write_text(json.dumps({"sha256": "b" * 64}))
    with pytest.raises(RuntimeError, match="offline-streets"):
        module.street_index(tmp_path / "latest")
    index = generation / "streets.tsv"
    index.write_text("#compass-street-index\t1\tg\to\t" + "a" * 64 + "\n")
    with pytest.raises(RuntimeError, match="does not match"):
        module.street_index(tmp_path / "latest")
    index.write_text("#compass-street-index\t1\tg\to\t" + "b" * 64 + "\n")
    assert module.street_index(tmp_path / "latest") == index
