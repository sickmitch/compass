"""Stable fuel identifiers and source mappings for the road fuels Compass tracks."""

import re
from dataclasses import dataclass
from enum import StrEnum
from typing import Literal


class FuelType(StrEnum):
    CNG = "cng"
    LPG = "lpg"
    GASOLINE = "gasoline"
    DIESEL = "diesel"


@dataclass(frozen=True)
class Fuel:
    name: str
    abbreviation: str
    unit: str
    # Ordinary products only: premium and HVO grades carry other MIMIT names and stay out.
    mimit_labels: frozenset[str]
    osm_tags: tuple[str, ...]
    bit: int


FUELS = {
    FuelType.CNG: Fuel("Metano", "CNG", "kg", frozenset({
        "cng", "metano", "metanospeciale", "metanocompresso", "gasnaturalecompresso",
    }), ("fuel:cng",), 1),
    FuelType.LPG: Fuel("GPL", "GPL", "l", frozenset({
        "gpl", "lpg", "gasdipetrolioliquefatto", "gasdipetrolioliquefatti",
    }), ("fuel:lpg",), 2),
    FuelType.GASOLINE: Fuel(
        "Benzina", "Benzina", "l", frozenset({"benzina"}), ("fuel:octane_95",), 4,
    ),
    FuelType.DIESEL: Fuel(
        "Gasolio", "Gasolio", "l", frozenset({"gasolio"}), ("fuel:diesel",), 8,
    ),
}

# The scarce gases own their OSM links and are the only products in the offline ZIP inventory.
GAS_FUELS = (FuelType.CNG, FuelType.LPG)
GAS_FUEL_MASK = sum(FUELS[fuel].bit for fuel in GAS_FUELS)
# Products the public API serves today.
ApiFuelType = Literal[FuelType.CNG, FuelType.LPG]

MIMIT_LABELS = {
    label: fuel_type for fuel_type, fuel in FUELS.items() for label in fuel.mimit_labels
}
OSM_FUEL_TAGS = tuple((tag, "yes") for fuel in FUELS.values() for tag in fuel.osm_tags)


def mimit_fuel_type(label: str) -> FuelType | None:
    return MIMIT_LABELS.get(re.sub(r"[^a-z0-9]", "", label.casefold()))


def osm_fuel_mask(tags) -> int:
    return sum(
        fuel.bit for fuel in FUELS.values()
        if any(tags.get(tag) == "yes" for tag in fuel.osm_tags)
    )
