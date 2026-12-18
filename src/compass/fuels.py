"""Stable fuel identifiers and source mappings for alternative road fuels."""

import re
from dataclasses import dataclass
from enum import StrEnum


class FuelType(StrEnum):
    CNG = "cng"
    LPG = "lpg"


@dataclass(frozen=True)
class Fuel:
    name: str
    abbreviation: str
    unit: str
    mimit_labels: frozenset[str]
    osm_tag: str
    bit: int


FUELS = {
    FuelType.CNG: Fuel("Metano", "CNG", "kg", frozenset({
        "cng", "metano", "metanospeciale", "metanocompresso", "gasnaturalecompresso",
    }), "fuel:cng", 1),
    FuelType.LPG: Fuel("GPL", "GPL", "l", frozenset({
        "gpl", "lpg", "gasdipetrolioliquefatto", "gasdipetrolioliquefatti",
    }), "fuel:lpg", 2),
}
MIMIT_LABELS = {
    label: fuel_type for fuel_type, fuel in FUELS.items() for label in fuel.mimit_labels
}
OSM_FUEL_TAGS = tuple((fuel.osm_tag, "yes") for fuel in FUELS.values())


def mimit_fuel_type(label: str) -> FuelType | None:
    return MIMIT_LABELS.get(re.sub(r"[^a-z0-9]", "", label.casefold()))


def osm_fuel_mask(tags) -> int:
    return sum(fuel.bit for fuel in FUELS.values() if tags.get(fuel.osm_tag) == "yes")
