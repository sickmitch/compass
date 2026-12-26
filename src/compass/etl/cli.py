import argparse
import json
import logging
from pathlib import Path

from compass.config import get_settings
from compass.db import SessionLocal
from compass.etl.acquisition import DownloadedPayload, download
from compass.etl.offline_fuels import export_offline_fuels, export_offline_liquid_fuels
from compass.etl.osm_cache import PBF, snapshot
from compass.etl.osm_cache import payload as osm_payload
from compass.etl.service import ingest_mimit, ingest_osm
from compass.logging import configure_logging
from compass.reconciliation.service import normalize_and_reconcile, set_match_override

LOGGER = logging.getLogger(__name__)


def _file_payload(path: Path, content_type: str) -> DownloadedPayload:
    from datetime import UTC, datetime

    return DownloadedPayload(
        content=path.read_bytes(),
        source_url=path.resolve().as_uri(),
        content_type=content_type,
        fetched_at=datetime.now(UTC),
    )


def _mimit(args: argparse.Namespace) -> dict[str, object]:
    settings = get_settings()
    if bool(args.stations_file) != bool(args.prices_file):
        raise SystemExit("--stations-file and --prices-file must be supplied together")
    if args.stations_file:
        stations = _file_payload(args.stations_file, "text/csv")
        prices = _file_payload(args.prices_file, "text/csv")
    else:
        stations = download(
            settings.mimit_stations_url,
            timeout_seconds=settings.http_timeout_seconds,
            max_bytes=settings.mimit_max_download_bytes,
            user_agent=settings.http_user_agent,
        )
        prices = download(
            settings.mimit_prices_url,
            timeout_seconds=settings.http_timeout_seconds,
            max_bytes=settings.mimit_max_download_bytes,
            user_agent=settings.http_user_agent,
        )
    with SessionLocal() as session:
        return ingest_mimit(
            session,
            stations_content=stations.content,
            prices_content=prices.content,
            stations_url=stations.source_url,
            prices_url=prices.source_url,
            stations_content_type=stations.content_type,
            prices_content_type=prices.content_type,
            fetched_at=max(stations.fetched_at, prices.fetched_at),
        )


def _osm(_args: argparse.Namespace) -> dict[str, object]:
    with snapshot(get_settings()) as source, SessionLocal() as session:
        payload = osm_payload(source, "cng")
        return ingest_osm(
            session,
            content=payload.content,
            source_url=payload.source_url,
            content_type=payload.content_type,
            fetched_at=payload.fetched_at,
        )


def _enforcement(_args: argparse.Namespace) -> dict[str, object]:
    from compass.enforcement.importer import ingest

    with snapshot(get_settings()) as source, SessionLocal() as session:
        return ingest(session, osm_payload(source, "enforcement"), "IT")


def _osm_cache(_args: argparse.Namespace) -> dict[str, object]:
    with snapshot(get_settings()) as source:
        return {"status": "ready", "snapshot": source.name}


def _offline_streets(_args: argparse.Namespace) -> dict[str, object]:
    """Index streets and localities of the active snapshot once per PBF for offline packages."""
    from compass.etl.offline_streets import FILENAME, build, read_header

    with snapshot(get_settings()) as source:
        sha256 = json.loads((source / "source.json").read_text())["sha256"]
        target = source / FILENAME
        if target.is_file() and read_header(target).get("pbfSha256") == sha256:
            return {"status": "current", "snapshot": source.name}
        counts = build(source / PBF, target, pbf_sha256=sha256)
        return {"status": "built", "snapshot": source.name, **counts}


def _associate_enforcement(args: argparse.Namespace) -> dict[str, object]:
    import asyncio

    from compass.enforcement.association_job import run, run_all

    return asyncio.run((run_all if args.all else run)(get_settings(), args.limit))


def _normalize(_args: argparse.Namespace) -> dict[str, object]:
    with SessionLocal() as session:
        result = normalize_and_reconcile(session)
        settings = get_settings()
        if settings.offline_fuels_export:
            directory = Path(settings.osm_cache_path)
            result["offline_fuel_stations"] = export_offline_fuels(session, directory)
            try:
                result["offline_liquid_stations"] = export_offline_liquid_fuels(session, directory)
            except ValueError as error:
                # Gasoline and diesel must never block the gas refresh; the previous file stays.
                LOGGER.warning("Offline gasoline and diesel export skipped: %s", error)
        return result


def _cng(args: argparse.Namespace) -> dict[str, object]:
    """Run the hourly refresh in one process, retaining each stage's transaction boundary."""
    LOGGER.info("CNG refresh: MIMIT import started")
    mimit = _mimit(args)
    LOGGER.info("CNG refresh: OSM enrichment started")
    osm = None
    try:
        osm = _osm(args)
    except Exception:
        # An optional enrichment outage must not block publishing official prices.
        LOGGER.exception("OSM import failed; normalizing with the previously retained OSM data")
    LOGGER.info("CNG refresh: normalization started")
    normalized = _normalize(args)
    return {"status": "completed", "osm_refresh_failed": osm is None,
            "mimit": mimit, "osm": osm, "normalization": normalized}


def _override(args: argparse.Namespace) -> dict[str, object]:
    with SessionLocal() as session:
        return set_match_override(
            session,
            mimit_station_id=args.mimit_station_id,
            action=args.action,
            reason=args.reason,
            created_by=args.created_by,
            osm_type=args.osm_type,
            osm_id=args.osm_id,
        )


def parser() -> argparse.ArgumentParser:
    root = argparse.ArgumentParser(
        description="Compass CNG source ingestion, normalization and reconciliation"
    )
    subcommands = root.add_subparsers(dest="command", required=True)
    cng = subcommands.add_parser(
        "cng", help="refresh MIMIT, OSM and normalized CNG data in one job",
    )
    cng.set_defaults(handler=_cng, stations_file=None, prices_file=None)
    mimit = subcommands.add_parser("mimit", help="ingest MIMIT active stations and CNG prices")
    mimit.add_argument("--stations-file", type=Path)
    mimit.add_argument("--prices-file", type=Path)
    mimit.set_defaults(handler=_mimit)
    osm = subcommands.add_parser("osm", help="ingest CNG fuel features from Geofabrik")
    osm.set_defaults(handler=_osm)
    enforcement = subcommands.add_parser("enforcement", help="import OSM enforcement inventory")
    enforcement.set_defaults(handler=_enforcement)
    cache = subcommands.add_parser("osm-cache", help="refresh shared Geofabrik snapshot")
    cache.set_defaults(handler=_osm_cache)
    streets = subcommands.add_parser(
        "offline-streets", help="index streets and localities for offline Android packages",
    )
    streets.set_defaults(handler=_offline_streets)
    association = subcommands.add_parser("enforcement-associate")
    association.add_argument("--limit", type=int, default=100)
    association.add_argument("--all", action="store_true",
                             help="process all pending associations; --limit is the batch size")
    association.set_defaults(handler=_associate_enforcement)
    normalize = subcommands.add_parser(
        "normalize", help="normalize latest raw imports and reconcile MIMIT with OSM"
    )
    normalize.set_defaults(handler=_normalize)
    override = subcommands.add_parser(
        "override", help="set or clear a manual MIMIT-to-OSM reconciliation override"
    )
    override.add_argument("--mimit-station-id", required=True)
    override.add_argument("--action", choices=("link", "unmatch", "clear"), required=True)
    override.add_argument("--osm-type", choices=("node", "way", "relation"))
    override.add_argument("--osm-id", type=int)
    override.add_argument("--reason", required=True)
    override.add_argument("--created-by", required=True)
    override.set_defaults(handler=_override)
    return root


def main() -> None:
    settings = get_settings()
    configure_logging(settings.log_level)
    args = parser().parse_args()
    try:
        result = args.handler(args)
    except Exception:
        LOGGER.exception("ingestion failed", extra={"command": args.command})
        raise
    print(json.dumps(result, ensure_ascii=False, sort_keys=True))


if __name__ == "__main__":
    main()
