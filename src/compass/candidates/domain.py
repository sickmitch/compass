from dataclasses import dataclass
from typing import Literal

from compass.fuels import GAS_FUELS, FuelType
from compass.routing.domain import BaseRoute, RouteRequest


@dataclass(frozen=True, slots=True)
class CorridorRadius:
    effective_cng_range_km: float | None
    range_fraction: float
    uncapped_radius_km: float | None
    radius_km: float
    cap_applied: Literal["minimum", "maximum", "none"]


@dataclass(frozen=True, slots=True)
class CorridorPolicy:
    range_fraction: float = 0.20
    minimum_radius_km: float = 5.0
    maximum_radius_km: float = 50.0
    candidate_limit: int = 200

    def __post_init__(self) -> None:
        if not 0 < self.range_fraction <= 1:
            raise ValueError("range_fraction must be greater than zero and at most one")
        if self.minimum_radius_km <= 0:
            raise ValueError("minimum_radius_km must be greater than zero")
        if self.maximum_radius_km < self.minimum_radius_km:
            raise ValueError("maximum_radius_km must be at least minimum_radius_km")
        if self.candidate_limit <= 0:
            raise ValueError("candidate_limit must be greater than zero")

    def radius_for(self, effective_cng_range_km: float | None) -> CorridorRadius:
        if effective_cng_range_km is None:
            return CorridorRadius(
                effective_cng_range_km=None,
                range_fraction=self.range_fraction,
                uncapped_radius_km=None,
                radius_km=self.maximum_radius_km,
                cap_applied="maximum",
            )
        if effective_cng_range_km <= 0:
            raise ValueError("effective_cng_range_km must be greater than zero")
        uncapped = effective_cng_range_km * self.range_fraction
        if uncapped < self.minimum_radius_km:
            radius = self.minimum_radius_km
            cap_applied: Literal["minimum", "maximum", "none"] = "minimum"
        elif uncapped > self.maximum_radius_km:
            radius = self.maximum_radius_km
            cap_applied = "maximum"
        else:
            radius = uncapped
            cap_applied = "none"
        return CorridorRadius(
            effective_cng_range_km=effective_cng_range_km,
            range_fraction=self.range_fraction,
            uncapped_radius_km=uncapped,
            radius_km=radius,
            cap_applied=cap_applied,
        )


@dataclass(frozen=True, slots=True)
class CorridorCandidateRequest:
    route: RouteRequest
    effective_cng_range_km: float | None
    excluded_mimit_station_ids: tuple[str, ...] = ()
    fuel_type: FuelType = FuelType.CNG
    # Usable range before the first stop. Dense products keep extra candidates within it.
    first_leg_range_km: float | None = None

    def __post_init__(self) -> None:
        if self.effective_cng_range_km is None:
            if self.fuel_type in GAS_FUELS:
                raise ValueError("effective_cng_range_km is required for CNG and LPG")
        elif self.effective_cng_range_km <= 0:
            raise ValueError("effective_cng_range_km must be greater than zero")
        if len(self.excluded_mimit_station_ids) > 32:
            raise ValueError("at most 32 MIMIT station IDs may be excluded")
        if len(set(self.excluded_mimit_station_ids)) != len(self.excluded_mimit_station_ids):
            raise ValueError("excluded MIMIT station IDs must be distinct")
        if any(
            not station_id.isascii() or not station_id.isdigit() or len(station_id) > 32
            for station_id in self.excluded_mimit_station_ids
        ):
            raise ValueError("excluded MIMIT station IDs must be official numeric IDs")


@dataclass(frozen=True, slots=True)
class SpatialCandidate:
    station_id: int
    mimit_station_id: str
    name: str | None
    municipality: str | None
    province: str | None
    latitude: float
    longitude: float
    straight_line_distance_to_route_meters: float
    route_fraction: float


@dataclass(frozen=True, slots=True)
class CandidateQueryResult:
    active_station_count: int
    active_station_with_location_count: int
    corridor_candidate_count: int
    candidates: tuple[SpatialCandidate, ...]


@dataclass(frozen=True, slots=True)
class SpatialPruningMetrics:
    active_station_count: int
    active_station_with_location_count: int
    excluded_missing_location_count: int
    corridor_candidate_count: int
    returned_candidate_count: int
    pruned_with_location_count: int
    reduction_ratio: float
    candidate_limit_applied: bool
    routing_calls: int = 1


@dataclass(frozen=True, slots=True)
class CorridorCandidateResult:
    base_route: BaseRoute
    corridor: CorridorRadius
    metrics: SpatialPruningMetrics
    candidates: tuple[SpatialCandidate, ...]
    # True when no corridor station within the first leg was left out by the limit.
    first_leg_complete: bool = False
