#!/usr/bin/env python3
"""One-shot weekly Android graph build, export and recoverable four-region release publication."""

from __future__ import annotations

import argparse
import fcntl
import hashlib
import http.client
import importlib.util
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
import uuid
import zipfile
from datetime import UTC, datetime
from pathlib import Path
from zoneinfo import ZoneInfo

NAMES = ("nord-ovest", "nord-est", "centro", "sud-isole")
MAX_ZIP_BYTES = 2_000_000_000
TOKEN = Path("/run/secrets/compass_offline_publish_token")
OUTPUT = Path("/offline_assets")
FUEL_INVENTORY = Path("/osm-cache/fuel-stations.json")
LIQUID_INVENTORY = Path("/osm-cache/liquid-fuel-stations.json")
MAX_LIQUID_BYTES = 32 * 1024**2
OSM_SNAPSHOT = Path("/osm-cache/latest")
WORK = Path("/custom_files")
TOOLS = Path(__file__).resolve().parent


def now() -> datetime:
    return datetime.now(ZoneInfo("Europe/Rome"))


def atomic_json(path: Path, data: dict) -> None:
    temporary = path.with_suffix(path.suffix + ".tmp")
    with temporary.open("w") as stream:
        json.dump(data, stream, indent=2)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())
    temporary.replace(path)
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def liquid_name(area: str, date: str) -> str:
    return f"{area}_{date}_liquid-fuels.json.gz"


def set_files(record: dict) -> dict:
    """Every file of a set. Gasoline and diesel are optional: a set may predate them."""
    return {**record["files"], **record.get("liquid_fuels", {})}


def read_set(
    output: Path, date: str, *, verify_files: bool = True, legacy: bool = False
) -> dict | None:
    if not re.fullmatch(r"[0-9]{8}", date):
        raise ValueError("Invalid creation date")
    datetime.strptime(date, "%d%m%Y")
    path = output / f"set-{date}.json"
    if not path.exists():
        return None
    record = json.loads(path.read_text())
    expected = {f"{name}_{date}.zip" for name in NAMES}
    allowed = [expected, expected | {f"italia_{date}.zip"}] if legacy else [expected]
    if record.get("schema_version") != 1 or set(record.get("files", {})) not in allowed:
        raise ValueError("Invalid offline set manifest")
    liquid = record.get("liquid_fuels")
    if liquid is not None and set(liquid) != {liquid_name(name, date) for name in NAMES}:
        raise ValueError("Invalid offline set manifest")
    for filename, details in set_files(record).items() if verify_files else []:
        file = output / filename
        if file.is_symlink() or not file.is_file() or file.stat().st_size != details["bytes"]:
            raise ValueError(f"Published offline file missing or changed: {filename}")
    return record


def publish(staging: Path, output: Path, created: datetime, family: str, *, date: str) -> dict:
    record = read_set(output, date)
    if record is not None:
        return record
    record = {
        "schema_version": 1,
        "created_at": created.isoformat(),
        "graph_family": family,
        "files": {},
    }

    def describe(source: Path, limit: int) -> dict:
        size = source.stat().st_size
        if not 0 < size <= limit:
            raise ValueError(
                f"{source.name} is {size} bytes, above the release asset limit or empty")
        with source.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
            os.fsync(stream.fileno())
        return {"bytes": size, "sha256": digest}

    sources = {f"{name}_{date}.zip": staging / f"{name}.zip" for name in NAMES}
    for target_name, source in sources.items():
        record["files"][target_name] = describe(source, MAX_ZIP_BYTES)
    liquid = {
        liquid_name(name, date): staging / f"{name}-liquid-fuels.json.gz" for name in NAMES
    }
    if any(source.exists() for source in liquid.values()):
        record["liquid_fuels"] = {
            target_name: describe(source, MAX_LIQUID_BYTES)
            for target_name, source in liquid.items()
        }
        sources |= liquid
    linked = []
    committed = False
    try:
        for target_name, source in sources.items():
            target = output / target_name
            # Only this job's uncommitted names for this date can be leftovers of a crash.
            target.unlink(missing_ok=True)
            os.link(source, target)
            linked.append(target)
        # A date's manifest is a durable candidate reused if the network publication fails.
        atomic_json(output / f"set-{date}.json", record)
        committed = True
        return record
    except BaseException:
        # If replace succeeded but directory fsync failed, do not invalidate a committed set.
        if not committed and not (output / f"set-{date}.json").exists():
            for file in linked:
                file.unlink(missing_ok=True)
        raise


def prune(output: Path) -> None:
    latest = json.loads((output / "latest.json").read_text())
    dates = {name.rsplit("_", 1)[-1].removesuffix(".zip") for name in latest["files"]}
    if len(dates) != 1 or read_set(output, dates.pop()) != latest:
        raise ValueError("Latest offline set is not complete; retaining previous builds")
    for marker in output.glob("set-????????.json"):
        try:
            # Previously interrupted cleanup can leave a manifest with missing files.
            record = read_set(output, marker.stem[4:], verify_files=False, legacy=True)
            if record is None:
                continue
        except (ValueError, KeyError, OSError):
            print(f"Retaining unrecognized offline set: {marker.name}", flush=True)
            continue
        if record == latest:
            continue
        for filename in set_files(record):
            (output / filename).unlink(missing_ok=True)
        # Keep the manifest until cleanup completes so an interrupted prune can resume.
        marker.unlink()
        print(f"Removed obsolete offline set: {marker.stem[4:]}", flush=True)


def build_graph(folder: Path) -> None:
    folder.mkdir()
    env = dict(
        os.environ,
        path_extension=folder.name,
        serve_tiles="False",
        build_tar="True",
        force_rebuild="False",
        use_tiles_ignore_pbf="False",
    )
    subprocess.run(
        ["python3", "/opt/compass/build-valhalla-graph.py", str(folder)],
        env=env,
        check=True,
        timeout=12 * 60 * 60,
    )
    if not (folder / "valhalla_tiles.tar").is_file():
        raise RuntimeError("Offline graph build did not produce valhalla_tiles.tar")


def _router_probe(path: str, *, payload: dict | None = None, timeout: int) -> dict:
    # Contact only the validation process launched in this container. HTTPConnection
    # sends directly to the given socket address and never follows Location headers.
    conn = http.client.HTTPConnection("127.0.0.1", 8002, timeout=timeout)
    try:
        if payload is None:
            conn.request("GET", path)
        else:
            conn.request("POST", path, json.dumps(payload), {"Content-Type": "application/json"})
        response = conn.getresponse()
        if response.status != 200:
            raise OSError(f"Offline validation router returned HTTP {response.status}")
        return json.load(response) if payload is not None else {}
    finally:
        conn.close()


def probe_graph(folder: Path, regions: list[dict]) -> None:
    config = folder / "valhalla.json"
    with (folder / "probe.log").open("w+") as log:
        process = subprocess.Popen(
            ["valhalla_service", str(config), "1"], stdout=log, stderr=subprocess.STDOUT
        )
        try:
            deadline = time.monotonic() + 180
            while True:
                if process.poll() is not None:
                    raise RuntimeError("Offline validation router exited; inspect job logs")
                try:
                    _router_probe("/status", timeout=5)
                    break
                except OSError:
                    if time.monotonic() >= deadline:
                        raise TimeoutError("Offline validation router not ready") from None
                    time.sleep(2)
            probes = [region["probe"] for region in regions]
            # Exercise each neighboring pair against the merged regional tiles.
            probes.extend([left["probe"][0], right["probe"][0]]
                          for left, right in zip(regions, regions[1:], strict=False))
            for points in probes:
                payload = {
                    "locations": [{"lat": lat, "lon": lon} for lat, lon in points],
                    "costing": "auto",
                }
                result = _router_probe("/route", payload=payload, timeout=120)
                if result.get("trip", {}).get("status") != 0:
                    raise RuntimeError("Offline graph route validation failed")
        except BaseException:
            log.flush()
            log.seek(0, os.SEEK_END)
            log.seek(max(0, log.tell() - 16000))
            print(log.read(), flush=True)
            raise
        finally:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def street_index(snapshot: Path) -> Path:
    """Return the street index derived from the exact PBF the graph build will read."""
    resolved = snapshot.resolve(strict=True)
    path = resolved / "streets.tsv"
    if not path.is_file():
        raise RuntimeError("Run `etl offline-streets` before building offline packages")
    expected = json.loads((resolved / "source.json").read_text())["sha256"]
    with path.open(encoding="utf-8") as source:
        fields = source.readline().rstrip("\n").split("\t")
    if len(fields) != 5 or fields[:2] != ["#compass-street-index", "1"] or fields[4] != expected:
        raise RuntimeError("Offline street index does not match the cached OSM snapshot")
    return path


def read_inventory(path: Path, fuels: set[str], limit: int) -> dict:
    with path.open("rb") as source:
        content = source.read(limit + 1)
    if len(content) > limit:
        raise ValueError("Offline fuel inventory exceeds size limit")
    inventory = json.loads(content)
    if inventory["schemaVersion"] != 1 or set(inventory["fuels"]) != fuels:
        raise ValueError("Offline fuel inventory is missing a supported product")
    return inventory


def generate(
    folder: Path, staging: Path, regions: list[dict],
    *, inventory_path: Path | None = None, liquid_path: Path | None = None,
    streets: Path | None = None,
) -> str:
    spec = importlib.util.spec_from_file_location(
        "offline_split", TOOLS / "split-offline-routing.py"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    inventory = read_inventory(inventory_path or FUEL_INVENTORY, {"cng", "lpg"}, 8 * 1024**2)
    liquid_path = liquid_path or LIQUID_INVENTORY
    liquid = None
    if liquid_path.is_file():
        # The regional limit applies to each area; the national file covers all of them.
        liquid = read_inventory(liquid_path, {"gasoline", "diesel"}, 4 * MAX_LIQUID_BYTES)
    else:
        print("No gasoline and diesel inventory: publishing the areas without it", flush=True)
    results = module.export_regions(
        folder / "valhalla_tiles.tar", staging, regions, f"snapshot-{now():%Y-%m-%d}",
        workers=int(os.environ.get("COMPASS_OFFLINE_ZIP_WORKERS", "4")),
        fuel_inventory=inventory,
        street_index=streets,
    )
    families = {entry["graphFamily"] for entry in results}
    if len(families) != 1 or {entry["file"] for entry in results} != {f"{n}.zip" for n in NAMES}:
        raise RuntimeError("Offline export must contain four compatible packages")
    if liquid is not None:
        module.export_liquid_fuels(liquid, staging, regions)
    return families.pop()


def probe_export(folder: Path, staging: Path, regions: list[dict], family: str) -> None:
    """Verify exported tile bytes and probe Valhalla on the union of the four ZIPs."""
    merged = folder / "export-probe"
    tiles = merged / "tiles"
    tiles.mkdir(parents=True)
    inventory = {}
    for region in regions:
        path = staging / f"{region['id']}.zip"
        if not 0 < path.stat().st_size <= MAX_ZIP_BYTES:
            raise ValueError(f"Release asset limit exceeded or empty ZIP: {path.name}")
        with zipfile.ZipFile(path) as archive:
            manifest = json.loads(archive.read("manifest.json"))
            if (
                manifest["schemaVersion"] != 2 or manifest["engineVersion"] != "3.9.0"
                or manifest["graphFamily"] != family or manifest["probe"] != region["probe"]
            ):
                raise ValueError(f"Incompatible offline package: {path.name}")
            names = archive.namelist()
            expected = ["manifest.json", *(tile["path"] for tile in manifest["tiles"])]
            if fuel := manifest.get("fuelInventory"):
                expected.append("fuel-stations.json")
                payload = archive.read("fuel-stations.json")
                if (
                    len(payload) != fuel["bytes"]
                    or hashlib.sha256(payload).hexdigest() != fuel["sha256"]
                ):
                    raise ValueError("Offline fuel inventory integrity check failed")
            streets = manifest.get("streetIndex")
            if not streets:
                raise ValueError(f"Offline street index missing: {path.name}")
            expected.append("streets.tsv")
            payload = archive.read("streets.tsv")
            if (
                len(payload) != streets["bytes"]
                or hashlib.sha256(payload).hexdigest() != streets["sha256"]
            ):
                raise ValueError("Offline street index integrity check failed")
            if names != expected:
                raise ValueError(f"Unexpected ZIP inventory: {path.name}")
            for tile in manifest["tiles"]:
                key = tile["path"]
                if not re.fullmatch(r"[0-2]/(?:[0-9]{3}/){1,2}[0-9]{3}\.gph", key):
                    raise ValueError("Invalid exported tile path")
                target = tiles / key
                if key in inventory:
                    if inventory[key] != tile:
                        raise ValueError("Incompatible overlapping tiles")
                    with archive.open(key) as stream:
                        digest = hashlib.file_digest(stream, "sha256").hexdigest()
                else:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    with archive.open(key) as source, target.open("xb") as out:
                        shutil.copyfileobj(source, out, 1024 * 1024)
                    with target.open("rb") as stream:
                        digest = hashlib.file_digest(stream, "sha256").hexdigest()
                    inventory[key] = tile
                if target.stat().st_size != tile["bytes"] or digest != tile["sha256"]:
                    raise ValueError("Offline tile integrity check failed")
    config = json.loads((folder / "valhalla.json").read_text())
    config["mjolnir"].pop("tile_extract", None)
    config["mjolnir"].pop("traffic_extract", None)
    config["mjolnir"]["tile_dir"] = str(tiles)
    atomic_json(merged / "valhalla.json", config)
    probe_graph(merged, regions)


def publish_remote(marker: Path) -> None:
    subprocess.run(
        ["python3", str(TOOLS / "publish-offline-packages.py"), str(marker)],
        check=True,
        timeout=3 * 60 * 60,
    )


def main(*, date: str | None = None) -> None:
    OUTPUT.mkdir(parents=True, exist_ok=True)
    WORK.mkdir(parents=True, exist_ok=True)
    with (OUTPUT / ".compass-offline.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if not TOKEN.is_file() or TOKEN.stat().st_size == 0:
            raise RuntimeError("Provision COMPASS_OFFLINE_PUBLISH_TOKEN_FILE before building")
        date = date or now().strftime("%d%m%Y")
        existing = read_set(OUTPUT, date)
        marker = OUTPUT / f"set-{date}.json"
        for root, pattern in (
            (OUTPUT, ".compass-offline-stage-*"),
            # Leftover checkouts of the retired Git-based publisher.
            (OUTPUT, ".compass-lfs-*"),
            (WORK, "offline-build-*"),
        ):
            for abandoned in root.glob(pattern):
                if abandoned.is_dir() and not abandoned.is_symlink():
                    shutil.rmtree(abandoned)
        if existing is None:
            if not FUEL_INVENTORY.is_file():
                raise RuntimeError("Run the MIMIT fuel refresh before building offline packages")
            # Resolve the snapshot before the graph build pins its PBF.
            streets = street_index(OSM_SNAPSHOT)
            folder = WORK / f"offline-build-{uuid.uuid4().hex}"
            staging = Path(tempfile.mkdtemp(prefix=".compass-offline-stage-", dir=OUTPUT))
            try:
                regions = json.loads((TOOLS / "offline-regions.json").read_text())
                print("Regional graph build started at", datetime.now(UTC).isoformat(), flush=True)
                build_graph(folder)
                family = generate(folder, staging, regions, streets=streets)
                probe_export(folder, staging, regions, family)
                existing = publish(staging, OUTPUT, now(), family, date=date)
            finally:
                shutil.rmtree(folder, ignore_errors=True)
                shutil.rmtree(staging, ignore_errors=True)
        publish_remote(marker)
        atomic_json(OUTPUT / "latest.json", existing)
        prune(OUTPUT)
        print(json.dumps(existing), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--date", help="Scheduled Rome publication date in DDMMYYYY")
    main(date=parser.parse_args().date)
