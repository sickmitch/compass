"""Publish compact, public inventories after a committed MIMIT reconciliation."""

import json
import os
from datetime import UTC, datetime
from pathlib import Path
from tempfile import NamedTemporaryFile

from geoalchemy2 import Geometry
from sqlalchemy import cast, func, select
from sqlalchemy.orm import Session

from compass.fuels import FUELS, GAS_FUELS, LIQUID_FUELS, FuelType
from compass.models import OsmFeature, Station, StationCurrentPrice, StationOsmLink, StationPrice


def export_offline_fuels(session: Session, directory: Path) -> int:
    """Write CNG and LPG only: installed clients reject a package naming an unknown product."""
    return _export(session, directory / "fuel-stations.json", GAS_FUELS)


def export_offline_liquid_fuels(session: Session, directory: Path) -> int:
    """Write gasoline and diesel, which are published in a separate file for each area."""
    return _export(session, directory / "liquid-fuel-stations.json", LIQUID_FUELS)


def _export(session: Session, target: Path, products_wanted: tuple[FuelType, ...]) -> int:
    directory = target.parent
    point = cast(Station.location, Geometry("POINT", srid=4326))
    rows = session.execute(
        select(
            Station.mimit_station_id, Station.name, Station.municipality, Station.fuel_mask,
            OsmFeature.opening_hours, OsmFeature.phone, Station.brand, OsmFeature.operator,
            func.ST_Y(point), func.ST_X(point),
            StationPrice.unit_price, StationPrice.observed_at, StationPrice.ingested_at,
            StationPrice.fuel_type, StationPrice.service_mode,
        )
        .select_from(Station)
        .outerjoin(StationOsmLink, StationOsmLink.station_id == Station.id)
        .outerjoin(
            OsmFeature, (OsmFeature.id == StationOsmLink.osm_feature_id) & OsmFeature.is_active
        )
        .outerjoin(
            StationCurrentPrice,
            (StationCurrentPrice.station_id == Station.id)
            & StationCurrentPrice.fuel_type.in_(products_wanted),
        )
        .outerjoin(StationPrice, StationPrice.id == StationCurrentPrice.station_price_id)
        .where(
            Station.is_active.is_(True), Station.location.is_not(None),
            Station.fuel_mask.bitwise_and(sum(FUELS[f].bit for f in products_wanted)) != 0,
        )
        .order_by(Station.mimit_station_id, StationPrice.fuel_type, StationPrice.service_mode)
    )
    stations: dict[str, dict] = {}
    covered = set()
    for row in rows:
        (key, name, town, mask, hours, phone, brand, operator,
         lat, lon, price, observed, ingested, fuel, mode) = row
        products = [item.value for item in products_wanted if mask & FUELS[item].bit]
        covered.update(products)
        row = stations.setdefault(key, dict(
            id=key, name=name, municipality=town, latitude=lat, longitude=lon,
            fuels=products, prices=[], openingHours=hours,
            phone=phone, brand=brand, operator=operator,
        ))
        if fuel in products and price is not None:
            row["prices"].append(dict(
                fuel=fuel, amount=float(price), observedAt=observed.isoformat(),
                ingestedAt=ingested.isoformat(), serviceMode=mode,
            ))
    if not stations or len(covered) != len(products_wanted):
        raise ValueError("Offline fuel export requires a complete MIMIT inventory")
    document = dict(
        schemaVersion=1, generatedAt=datetime.now(UTC).isoformat(),
        fuels=sorted(covered), stations=list(stations.values()),
    )
    directory.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=directory, delete=False) as output:
        temporary = Path(output.name)
        try:
            os.fchmod(output.fileno(), 0o644)
            json.dump(document, output, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
            output.flush()
            os.fsync(output.fileno())
            temporary.replace(target)
            directory_fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(directory_fd)
            finally:
                os.close(directory_fd)
        finally:
            temporary.unlink(missing_ok=True)
    return len(stations)
