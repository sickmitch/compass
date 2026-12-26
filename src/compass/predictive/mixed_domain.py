"""Trip plans for a gas vehicle that also burns a reserve fuel (ADR 0040)."""

from dataclasses import dataclass
from datetime import datetime
from math import isclose, isfinite

from compass.candidates.domain import SpatialCandidate
from compass.fuels import GAS_FUELS, FuelType
from compass.predictive.limits import MAX_CNG_ITINERARY_STOPS
from compass.ranking.domain import EvaluatedCngPrice, OpeningHoursEvaluation


@dataclass(frozen=True, slots=True)
class ReserveFuel:
    """The second tank. Its residual range is the driver's estimate, never an inference."""

    fuel_type: FuelType
    estimated_remaining_range_km: float
    reserve_range_km: float
    # Unknown means that Compass must not propose a stop for this fuel.
    full_range_km: float | None = None
    # Mandatory waypoints, counted from zero, where the driver fills this tank.
    refuel_waypoint_indexes: tuple[int, ...] = ()

    def __post_init__(self) -> None:
        if self.fuel_type in GAS_FUELS:
            raise ValueError("a reserve fuel must be gasoline or diesel")
        for value in (self.estimated_remaining_range_km, self.reserve_range_km):
            if not isfinite(value) or value < 0:
                raise ValueError("reserve fuel ranges must not be negative")
        if self.full_range_km is not None:
            if not isfinite(self.full_range_km) or self.full_range_km <= self.reserve_range_km:
                raise ValueError("the full reserve fuel range must exceed its reserve")
            if self.estimated_remaining_range_km > self.full_range_km:
                raise ValueError("the remaining reserve fuel range must not exceed the full one")
        elif self.refuel_waypoint_indexes:
            raise ValueError("reserve fuel stops require the full reserve fuel range")
        if len(set(self.refuel_waypoint_indexes)) != len(self.refuel_waypoint_indexes) or any(
            index < 0 for index in self.refuel_waypoint_indexes
        ):
            raise ValueError("reserve fuel waypoint indexes must be distinct and not negative")

    @property
    def usable_range_km(self) -> float:
        """Zero when the residual range already lies within the reserve."""
        return max(0.0, self.estimated_remaining_range_km - self.reserve_range_km)

    @property
    def full_usable_range_km(self) -> float | None:
        return None if self.full_range_km is None else self.full_range_km - self.reserve_range_km


@dataclass(frozen=True, slots=True)
class MixedFuelLeg:
    """Distance driven since the previous proposed stop, and both tanks at its two ends.

    A leg can cross mandatory waypoints. When the driver fills the reserve tank at one of them,
    the range at arrival can exceed the range at departure.
    """

    distance_meters: float
    duration_seconds: float
    reserve_fuel_distance_meters: float
    primary_range_at_departure_km: float
    primary_range_at_arrival_km: float
    reserve_fuel_range_at_departure_km: float
    reserve_fuel_range_at_arrival_km: float

    def __post_init__(self) -> None:
        values = (
            self.distance_meters, self.duration_seconds, self.reserve_fuel_distance_meters,
            self.primary_range_at_departure_km, self.primary_range_at_arrival_km,
            self.reserve_fuel_range_at_departure_km, self.reserve_fuel_range_at_arrival_km,
        )
        if any(not isfinite(value) or value < 0 for value in values):
            raise ValueError("mixed-fuel leg values must not be negative")


@dataclass(frozen=True, slots=True)
class MixedFuelStop:
    sequence: int
    fuel_type: FuelType
    station: SpatialCandidate
    arrival_at: datetime
    leg: MixedFuelLeg
    opening: OpeningHoursEvaluation
    phone: str | None
    brand: str | None
    operator: str | None
    osm_match_confidence: float | None
    price: EvaluatedCngPrice | None
    insertion_leg_index: int
    dwell_time_seconds: int


@dataclass(frozen=True, slots=True)
class MixedFuelPlan:
    reserve_fuel_type: FuelType
    stops: tuple[MixedFuelStop, ...]
    destination_leg: MixedFuelLeg
    destination_eta: datetime
    total_distance_meters: float
    total_duration_seconds: float
    # Includes the reserve-fuel stops that the driver placed on mandatory waypoints.
    total_refueling_dwell_seconds: float

    def __post_init__(self) -> None:
        if len(self.stops) > MAX_CNG_ITINERARY_STOPS:
            raise ValueError("a mixed-fuel plan contains too many stops")
        if [stop.sequence for stop in self.stops] != list(range(1, len(self.stops) + 1)):
            raise ValueError("mixed-fuel stop sequence must be contiguous")
        visits = {(stop.station.station_id, stop.fuel_type) for stop in self.stops}
        if len(visits) != len(self.stops):
            raise ValueError("a mixed-fuel plan must not buy one fuel twice at a station")
        legs = (*(stop.leg for stop in self.stops), self.destination_leg)
        if not isclose(
            self.total_distance_meters, sum(leg.distance_meters for leg in legs), abs_tol=1e-6
        ) or not isclose(
            self.total_duration_seconds, sum(leg.duration_seconds for leg in legs), abs_tol=1e-6
        ):
            raise ValueError("mixed-fuel totals must equal their leg sum")

    @property
    def reserve_fuel_distance_meters(self) -> float:
        return self.destination_leg.reserve_fuel_distance_meters + sum(
            stop.leg.reserve_fuel_distance_meters for stop in self.stops
        )

    @property
    def reserve_fuel_stop_count(self) -> int:
        return sum(stop.fuel_type == self.reserve_fuel_type for stop in self.stops)
