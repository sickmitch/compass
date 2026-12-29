from collections.abc import Iterable
from dataclasses import dataclass
from datetime import datetime
from typing import Literal, Protocol

RouteCosting = Literal["auto", "pedestrian", "bicycle"]
# What a car route minimizes. Pedestrian and bicycle routes ignore it.
RouteObjective = Literal["time", "distance", "consumption"]
ROUTE_OBJECTIVES: tuple[RouteObjective, ...] = ("time", "distance", "consumption")


@dataclass(frozen=True, slots=True)
class Coordinate:
    latitude: float
    longitude: float


@dataclass(frozen=True, slots=True)
class RouteOriginDirection:
    heading_degrees: float
    heading_tolerance_degrees: int = 45

    def __post_init__(self) -> None:
        if not 0 <= self.heading_degrees < 360:
            raise ValueError("heading_degrees must be in [0, 360)")
        if not 0 <= self.heading_tolerance_degrees <= 180:
            raise ValueError("heading_tolerance_degrees must be in [0, 180]")


@dataclass(frozen=True, slots=True)
class RouteRequest:
    origin: Coordinate
    destination: Coordinate
    costing: RouteCosting = "auto"
    language: str = "it-IT"
    departure_at: datetime | None = None
    origin_direction: RouteOriginDirection | None = None
    allow_highways: bool = True
    optimize_for: RouteObjective = "time"

    def __post_init__(self) -> None:
        if self.costing not in {"auto", "pedestrian", "bicycle"}:
            raise ValueError("unsupported route costing")
        if self.optimize_for not in ROUTE_OBJECTIVES:
            raise ValueError("unsupported route objective")
        if self.departure_at is not None and (
            self.departure_at.tzinfo is None or self.departure_at.utcoffset() is None
        ):
            raise ValueError("departure_at must include a UTC offset")


@dataclass(frozen=True, slots=True)
class WaypointRouteRequest:
    origin: Coordinate
    destination: Coordinate
    waypoints: tuple[Coordinate, ...]
    costing: RouteCosting = "auto"
    language: str = "it-IT"
    departure_at: datetime | None = None
    origin_direction: RouteOriginDirection | None = None
    allow_highways: bool = True
    optimize_for: RouteObjective = "time"

    def __post_init__(self) -> None:
        if self.costing not in {"auto", "pedestrian", "bicycle"}:
            raise ValueError("unsupported route costing")
        if self.optimize_for not in ROUTE_OBJECTIVES:
            raise ValueError("unsupported route objective")
        if not self.waypoints:
            raise ValueError("waypoint route must contain at least one waypoint")
        if self.departure_at is not None and (
            self.departure_at.tzinfo is None or self.departure_at.utcoffset() is None
        ):
            raise ValueError("departure_at must include a UTC offset")


def with_waypoints(
    route_request: RouteRequest, waypoints: Iterable[Coordinate]
) -> WaypointRouteRequest:
    """Keep every routing option while routing through ordered waypoints."""
    return WaypointRouteRequest(
        origin=route_request.origin,
        destination=route_request.destination,
        waypoints=tuple(waypoints),
        costing=route_request.costing,
        language=route_request.language,
        departure_at=route_request.departure_at,
        origin_direction=route_request.origin_direction,
        allow_highways=route_request.allow_highways,
        optimize_for=route_request.optimize_for,
    )


@dataclass(frozen=True, slots=True)
class ManeuverSignElement:
    text: str
    consecutive_count: int | None = None


@dataclass(frozen=True, slots=True)
class ManeuverSign:
    exit_number_elements: tuple[ManeuverSignElement, ...] = ()
    exit_branch_elements: tuple[ManeuverSignElement, ...] = ()
    exit_toward_elements: tuple[ManeuverSignElement, ...] = ()
    exit_name_elements: tuple[ManeuverSignElement, ...] = ()


@dataclass(frozen=True, slots=True)
class RouteSpeedLimit:
    begin_shape_index: int
    end_shape_index: int
    speed_limit_kph: int


@dataclass(frozen=True, slots=True)
class Maneuver:
    type: int
    instruction: str
    distance_meters: float
    duration_seconds: float
    begin_shape_index: int
    end_shape_index: int
    street_names: tuple[str, ...] = ()
    verbal_transition_alert_instruction: str | None = None
    verbal_pre_transition_instruction: str | None = None
    verbal_post_transition_instruction: str | None = None
    bearing_before: int | None = None
    bearing_after: int | None = None
    travel_mode: str | None = None
    travel_type: str | None = None
    sign: ManeuverSign | None = None
    roundabout_exit_count: int | None = None


@dataclass(frozen=True, slots=True)
class BaseRoute:
    distance_meters: float
    duration_seconds: float
    encoded_polyline: str
    maneuvers: tuple[Maneuver, ...]
    provider: str
    speed_limits: tuple[RouteSpeedLimit, ...] = ()
    speed_limit_source: str | None = None
    uses_highways: bool = False


@dataclass(frozen=True, slots=True)
class RouteLeg:
    distance_meters: float
    duration_seconds: float
    encoded_polyline: str
    maneuvers: tuple[Maneuver, ...]
    speed_limits: tuple[RouteSpeedLimit, ...] = ()
    speed_limit_source: str | None = None
    uses_highways: bool = False


@dataclass(frozen=True, slots=True)
class WaypointRoute:
    distance_meters: float
    duration_seconds: float
    legs: tuple[RouteLeg, ...]
    provider: str

    @property
    def uses_highways(self) -> bool:
        return any(leg.uses_highways for leg in self.legs)


@dataclass(frozen=True, slots=True)
class MatrixRequest:
    sources: tuple[Coordinate, ...]
    targets: tuple[Coordinate, ...]
    costing: RouteCosting = "auto"
    departure_at: datetime | None = None
    allow_highways: bool = True
    optimize_for: RouteObjective = "time"
    # A short question that must not wait behind the matrices of the plans.
    urgent: bool = False

    def __post_init__(self) -> None:
        if self.costing not in {"auto", "pedestrian", "bicycle"}:
            raise ValueError("unsupported route costing")
        if self.optimize_for not in ROUTE_OBJECTIVES:
            raise ValueError("unsupported route objective")
        if not self.sources:
            raise ValueError("matrix sources must not be empty")
        if not self.targets:
            raise ValueError("matrix targets must not be empty")
        if self.departure_at is not None and (
            self.departure_at.tzinfo is None or self.departure_at.utcoffset() is None
        ):
            raise ValueError("departure_at must include a UTC offset")


@dataclass(frozen=True, slots=True)
class MatrixCost:
    distance_meters: float
    duration_seconds: float


@dataclass(frozen=True, slots=True)
class MatrixResult:
    costs: tuple[tuple[MatrixCost | None, ...], ...]
    provider: str
    algorithm: str


class RoutingError(Exception):
    """Base error raised at the routing provider boundary."""


class RoutingUnavailableError(RoutingError):
    """The provider could not be reached or returned a transient failure."""


class RoutingProviderError(RoutingError):
    """The provider rejected the request or returned an invalid contract."""


class NoRouteError(RoutingError):
    """The provider could not find a route between valid locations."""


class MatrixLocationError(RoutingProviderError):
    """One or more matrix locations could not be correlated to the routing graph."""


class RoutingProvider(Protocol):
    async def route(self, request: RouteRequest) -> BaseRoute: ...

    async def route_with_waypoints(self, request: WaypointRouteRequest) -> WaypointRoute: ...

    async def matrix(self, request: MatrixRequest) -> MatrixResult: ...

    async def is_ready(self) -> bool: ...
