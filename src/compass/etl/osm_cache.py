"""Bounded acquisition and atomic caching of Geofabrik Italy extracts."""

import fcntl
import hashlib
import json
import logging
import os
import re
import shutil
import tempfile
import time
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from pathlib import Path

import httpx

from compass.config import Settings
from compass.enforcement.osm import parse_report
from compass.etl.acquisition import AcquisitionError, DownloadedPayload
from compass.etl.osm import parse_cng_features
from compass.etl.osm_pbf import extract

LOGGER = logging.getLogger(__name__)
SOURCE = "https://download.geofabrik.de/europe/italy/italy-latest.osm.pbf"
PBF = "italy.osm.pbf"
EXTRACTION_SCHEMA = 3
GENERATION = re.compile(r"osm-[a-f0-9]{64}(?:-v[0-9]+)?")


def _write_json(path: Path, value: dict) -> None:
    with path.open("w", encoding="utf-8") as file:
        json.dump(value, file, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        file.flush()
        os.fsync(file.fileno())


def _sync_directory(path: Path) -> None:
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _download(target: Path, current: dict, settings: Settings, transport) -> dict | None:
    headers = {"User-Agent": settings.http_user_agent, "Accept-Encoding": "identity"}
    if current.get("etag"):
        headers["If-None-Match"] = current["etag"]
    elif current.get("last_modified"):
        headers["If-Modified-Since"] = current["last_modified"]
    deadline = time.monotonic() + 1800
    digest = hashlib.sha256()
    size = 0
    url = httpx.URL(SOURCE)
    try:
        with httpx.Client(timeout=60, headers=headers, transport=transport) as client:
            for _ in range(4):
                with client.stream("GET", url) as response:
                    if response.status_code == 304 and current:
                        return None
                    if response.has_redirect_location:
                        url = response.url.join(response.headers["location"])
                        if (url.scheme != "https" or url.host != "download.geofabrik.de"
                            or url.port is not None or url.userinfo or url.query
                            or not re.fullmatch(r"/europe/italy/italy-(latest|\d{6})\.osm\.pbf",
                                                url.path)):
                            raise AcquisitionError("Unexpected Geofabrik redirect")
                        continue
                    response.raise_for_status()
                    limit = settings.osm_pbf_max_download_bytes
                    expected = int(response.headers.get("content-length", "0"))
                    if response.status_code != 200 or not 0 < expected <= limit:
                        raise AcquisitionError("Invalid or oversized Geofabrik extract")
                    with target.open("wb") as file:
                        for chunk in response.iter_raw(chunk_size=1024 * 1024):
                            size += len(chunk)
                            if size > expected or time.monotonic() > deadline:
                                raise AcquisitionError("Geofabrik download budget exceeded")
                            file.write(chunk)
                            digest.update(chunk)
                        file.flush()
                        os.fsync(file.fileno())
                    if size != expected:
                        raise AcquisitionError("Incomplete Geofabrik extract")
                    return {"source_url": str(response.url), "sha256": digest.hexdigest(),
                            "etag": response.headers.get("etag"),
                            "last_modified": response.headers.get("last-modified"),
                            "fetched_at": datetime.now(UTC).isoformat()}
    except (httpx.HTTPError, KeyError, ValueError) as error:
        raise AcquisitionError("Geofabrik download failed") from error
    raise AcquisitionError("Too many Geofabrik redirects")


def _refresh(root: Path, settings: Settings, transport) -> Path:
    link = root / "latest"
    current = link.resolve() if link.is_symlink() else None
    state = json.loads((current / "source.json").read_text()) if current else {}
    needs_reextract = bool(current and state.get("extraction_schema") != EXTRACTION_SCHEMA)
    checked = root / "checked"
    now = datetime.now(UTC)
    if current and not needs_reextract and checked.exists() and datetime.fromtimestamp(
        checked.stat().st_mtime, UTC
    ) > now - timedelta(minutes=45):
        return current
    for abandoned in root.glob(".stage-*"):
        if abandoned.is_dir() and not abandoned.is_symlink():
            shutil.rmtree(abandoned)
    with tempfile.TemporaryDirectory(prefix=".stage-", dir=root) as work:
        staging = Path(work) / "snapshot"
        staging.mkdir()
        if needs_reextract:
            # Continue using the same PBF for routing and regenerate only the derived evidence.
            os.link(current / PBF, staging / PBF)
            candidate = dict(state)
        else:
            candidate = _download(staging / PBF, state, settings, transport)
            if candidate is None or (current and candidate["sha256"] == state["sha256"]):
                checked.touch()
                return current
        candidate["extraction_schema"] = EXTRACTION_SCHEMA
        cng, enforcement = extract(staging / PBF)
        if state and datetime.fromisoformat(cng["observed_at"]) < datetime.fromisoformat(
            state["observed_at"]
        ):
            raise AcquisitionError("Geofabrik returned an older snapshot")
        cng_records, _ = parse_cng_features(json.dumps(cng).encode())
        controls = parse_report(json.dumps(enforcement).encode())
        if not controls.controls or not any(
            item.latitude is not None and item.longitude is not None
            for item in cng_records.records
        ):
            raise AcquisitionError("Geofabrik extraction has no usable fuel or enforcement data")
        candidate["observed_at"] = cng["observed_at"]
        for name, payload in (("cng", cng), ("enforcement", enforcement)):
            # An extract is tied to the exact PBF while the raw selected objects remain auditable.
            payload["pbf_sha256"] = candidate["sha256"]
            _write_json(staging / f"{name}.json", payload)
        _write_json(staging / "source.json", candidate)
        generation = root / f"osm-{candidate['sha256']}-v{EXTRACTION_SCHEMA}"
        if not generation.exists():
            _sync_directory(staging)
            staging.rename(generation)
            _sync_directory(root)
        pending = Path(work) / "latest"
        pending.symlink_to(generation.name)
        pending.replace(link)
        _sync_directory(root)
        checked.touch()
        LOGGER.info("Geofabrik snapshot ready date=%s cng=%d controls=%d quarantined=%d",
                    candidate["observed_at"], len(cng_records.records),
                    len(controls.controls), len(controls.rejected))
        for old in root.iterdir():
            if (old not in {current, generation} and GENERATION.fullmatch(old.name)
                and old.is_dir() and not old.is_symlink()):
                shutil.rmtree(old)
        return generation


@contextmanager
def snapshot(settings: Settings, *, transport: httpx.BaseTransport | None = None):
    """Keep acquisitions and database imports ordered across concurrent ETL jobs."""
    root = Path(settings.osm_cache_path)
    root.mkdir(parents=True, exist_ok=True)
    with (root / ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        failed = root / "failed"
        if failed.exists() and time.time() - failed.stat().st_mtime < 600:
            raise AcquisitionError("Geofabrik refresh is in its retry cooldown")
        try:
            active = _refresh(root, settings, transport)
        except (OSError, RuntimeError, ValueError):
            failed.touch()
            raise
        failed.unlink(missing_ok=True)
        yield active


def payload(snapshot_path: Path, kind: str) -> DownloadedPayload:
    state = json.loads((snapshot_path / "source.json").read_text())
    return DownloadedPayload(
        (snapshot_path / f"{kind}.json").read_bytes(),
        state["source_url"], "application/json", datetime.fromisoformat(state["fetched_at"]),
    )
