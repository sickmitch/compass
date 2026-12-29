from dataclasses import asdict
from datetime import UTC, datetime
from decimal import Decimal
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Path, Query
from fastapi.responses import JSONResponse
from pydantic import Field, model_validator
from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from compass.api.contracts import (
    ErrorResponse,
    StrictModel,
    database_unavailable_response,
    error_response,
    routing_error_response,
)
from compass.api.ranking import CurrentCngPriceResponse, OpeningHoursEvaluationResponse
from compass.api.routes import (
    BaseRouteRequest,
    CoordinateRequest,
    ManeuverResponse,
    NavigationTimingResponse,
    RouteGeometry,
    RouteSpeedLimitResponse,
    _navigation_timing_response,
    to_route_request,
)
from compass.config import Settings, get_api_settings
from compass.db import get_session
from compass.fuels import FUELS, FuelType
from compass.navigation.domain import build_navigation_timing, fuel_stop_arrival_times
from compass.predictive.domain import MAX_CNG_ITINERARY_STOPS
from compass.queries import run_query
from compass.ranking.domain import CurrentCngPrice
from compass.ranking.opening_hours import evaluate_opening_hours
from compass.ranking.service import evaluate_price
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import (
    Coordinate,
    MatrixCost,
    MatrixRequest,
    RouteObjective,
    RoutingError,
    RoutingProvider,
    with_waypoints,
)
from compass.stations.domain import StationDetail
from compass.stations.repository import load_station_detail, load_station_route_points

router = APIRouter(prefix="/api/v1", tags=["stations"])
MimitStationId = Annotated[str, Path(pattern=r"^[0-9]{1,32}$")]


class StationLocationResponse(StrictModel):
    latitude: float = Field(ge=-90, le=90)
    longitude: float = Field(ge=-180, le=180)
    source: str | None


class StationOsmResponse(StrictModel):
    osm_type: str
    osm_id: int
    name: str | None
    opening_hours: str | None
    phone: str | None
    brand: str | None
    operator: str | None
    source_observed_at: datetime | None
    match_method: str
    confidence: float = Field(ge=0, le=1)
    distance_meters: float | None = Field(default=None, ge=0)
    is_manual: bool


class StationOpeningAtArrivalResponse(StrictModel):
    status: Literal["not_requested", "evaluated", "location_unavailable"]
    evaluation: OpeningHoursEvaluationResponse | None


class StationCurrentCngPriceResponse(CurrentCngPriceResponse):
    fuel_type: FuelType = FuelType.CNG


class StationDetailResponse(StrictModel):
    mimit_station_id: str
    name: str | None
    address: str | None
    municipality: str | None
    province: str | None
    brand: str | None
    manager: str | None
    station_type: str | None
    is_active: bool
    location: StationLocationResponse | None
    source_observed_at: datetime | None
    updated_at: datetime
    price_reference_at: datetime
    current_cng_prices: list[StationCurrentCngPriceResponse]
    osm: StationOsmResponse | None
    opening_at_arrival: StationOpeningAtArrivalResponse


class RouteWithCngStopRequest(BaseRouteRequest):
    fuel_type: FuelType = FuelType.CNG
    costing: Literal["auto"] = "auto"
    mimit_station_id: str = Field(pattern=r"^[0-9]{1,32}$")


class SelectedCngStopResponse(StrictModel):
    mimit_station_id: str
    name: str | None
    municipality: str | None
    province: str | None
    location: CoordinateRequest
    expected_arrival_at: datetime | None = None
    dwell_time_seconds: int = Field(ge=0)


class RouteLegResponse(StrictModel):
    kind: Literal["origin_to_cng_station", "cng_station_to_destination"]
    origin: CoordinateRequest
    destination: CoordinateRequest
    distance_meters: float = Field(ge=0)
    duration_seconds: float = Field(ge=0)
    geometry: RouteGeometry
    maneuvers: list[ManeuverResponse]
    speed_limits: list[RouteSpeedLimitResponse]
    speed_limit_source: Literal["valhalla_graph"] | None
    uses_highways: bool


class RouteWithCngStopResponse(StrictModel):
    selected_stop: SelectedCngStopResponse
    distance_meters: float = Field(ge=0)
    duration_seconds: float = Field(ge=0)
    legs: list[RouteLegResponse] = Field(min_length=2, max_length=2)
    provider: Literal["valhalla"]
    uses_highways: bool
    navigation: NavigationTimingResponse


class RouteWithCngItineraryRequest(BaseRouteRequest):
    fuel_type: FuelType = FuelType.CNG
    costing: Literal["auto"] = "auto"
    mimit_station_ids: list[str] = Field(
        min_length=1,
        max_length=MAX_CNG_ITINERARY_STOPS,
    )
    effective_cng_range_km: float = Field(gt=0, le=2000)
    estimated_remaining_cng_range_km: float = Field(gt=0, le=2000)
    reserve_cng_range_km: float = Field(ge=0, lt=2000)

    @model_validator(mode="after")
    def validate_itinerary_range(self) -> "RouteWithCngItineraryRequest":
        if len(set(self.mimit_station_ids)) != len(self.mimit_station_ids):
            raise ValueError("mimit_station_ids must not contain duplicates")
        if any(
            not station_id.isascii()
            or not station_id.isdigit()
            or len(station_id) > 32
            for station_id in self.mimit_station_ids
        ):
            raise ValueError("mimit_station_ids must contain official numeric IDs")
        if self.estimated_remaining_cng_range_km > self.effective_cng_range_km:
            raise ValueError("estimated remaining range must not exceed effective range")
        if self.reserve_cng_range_km >= self.estimated_remaining_cng_range_km:
            raise ValueError("reserve range must be lower than estimated remaining range")
        if self.reserve_cng_range_km >= self.effective_cng_range_km:
            raise ValueError("reserve range must be lower than effective range")
        return self


class CngItineraryStopResponse(SelectedCngStopResponse):
    sequence: int = Field(gt=0)


class CngItineraryRouteLegResponse(StrictModel):
    sequence: int = Field(gt=0)
    kind: Literal[
        "origin_to_cng_station",
        "cng_station_to_cng_station",
        "cng_station_to_destination",
    ]
    origin: CoordinateRequest
    destination: CoordinateRequest
    distance_meters: float = Field(ge=0)
    duration_seconds: float = Field(ge=0)
    geometry: RouteGeometry
    maneuvers: list[ManeuverResponse]
    speed_limits: list[RouteSpeedLimitResponse]
    speed_limit_source: Literal["valhalla_graph"] | None
    uses_highways: bool
    available_range_at_departure_km: float = Field(gt=0)
    estimated_remaining_range_at_arrival_km: float = Field(ge=0)
    reserve_margin_at_arrival_km: float = Field(ge=0)


class RouteWithCngItineraryResponse(StrictModel):
    selected_stops: list[CngItineraryStopResponse] = Field(
        min_length=1,
        max_length=MAX_CNG_ITINERARY_STOPS,
    )
    distance_meters: float = Field(ge=0)
    duration_seconds: float = Field(ge=0)
    legs: list[CngItineraryRouteLegResponse] = Field(min_length=2, max_length=33)
    provider: Literal["valhalla"]
    uses_highways: bool
    range_validation: Literal["all_legs_preserve_reserve"] = "all_legs_preserve_reserve"
    navigation: NavigationTimingResponse


class NearbyFuelStation(StrictModel):
    mimit_station_id: str
    fuel_type: FuelType
    name: str | None
    municipality: str | None
    location: StationLocationResponse
    distance_meters: float
    price: StationCurrentCngPriceResponse | None


class NearestFuelStation(NearbyFuelStation):
    road_distance_meters: float | None = Field(
        description="Driving distance from the position; null when routing could not cost it.",
    )
    road_duration_seconds: float | None = Field(
        description="Nominal driving time from the position; null when unknown.",
    )


class NearestFuelStationsResponse(StrictModel):
    road_costs: Literal["available", "unavailable"] = Field(
        description=(
            "available: stations are ordered by driving distance, with unreachable ones last. "
            "unavailable: routing failed, costs are null and the order is straight-line distance."
        ),
    )
    stations: list[NearestFuelStation]


_NEARBY_STATIONS_SQL = text("""
    WITH center AS (
        SELECT ST_SetSRID(ST_MakePoint(:lon, :lat), 4326)::geography AS point
    ), matches AS (
        SELECT s.id, s.mimit_station_id, s.name, s.municipality, s.location_source,
               ST_X(s.location::geometry) AS longitude,
               ST_Y(s.location::geometry) AS latitude,
               ST_Distance(s.location, center.point) AS distance_meters
        FROM stations s CROSS JOIN center
        WHERE s.is_active AND (s.fuel_mask & :mask) <> 0
          AND ST_DWithin(s.location, center.point, :radius)
          AND (:query = '' OR strpos(
                lower(concat_ws(' ', s.name, s.brand, s.address, s.municipality)), :query
              ) > 0)
        ORDER BY distance_meters, s.id LIMIT :limit
    )
    SELECT matches.*, price.id AS price_id, price.unit_price, price.currency,
           price.unit, price.service_mode, price.observed_at, price.ingested_at,
           price.source_name
    FROM matches
    LEFT JOIN LATERAL (
        SELECT p.* FROM station_current_prices cp
        JOIN station_prices p ON p.id = cp.station_price_id
        WHERE cp.station_id = matches.id AND cp.fuel_type = :fuel_type
        ORDER BY p.unit_price, p.observed_at DESC, p.service_mode LIMIT 1
    ) price ON true
    ORDER BY matches.distance_meters, matches.id
""")


async def _nearby_station_rows(
    session: Session, *, latitude: float, longitude: float, fuel_type: FuelType,
    radius_meters: int, limit: int, query: str = "",
) -> list:
    """Spatially prune active stations with the PostGIS index, nearest first."""
    parameters = {
        "lat": latitude, "lon": longitude, "mask": FUELS[fuel_type].bit,
        "fuel_type": fuel_type, "radius": radius_meters, "limit": limit,
        "query": query.strip().lower(),
    }
    return await run_query(
        session, lambda active: active.execute(_NEARBY_STATIONS_SQL, parameters).all()
    )


def _nearby_station_fields(row, *, fuel_type: FuelType, settings: Settings, now: datetime) -> dict:
    price = None
    if row.price_id is not None:
        price = _current_price_response(
            row, fuel_type=fuel_type, reference_at=now,
            freshness_seconds=settings.cng_price_freshness_hours * 3600,
        )
    return {
        "mimit_station_id": row.mimit_station_id, "fuel_type": fuel_type, "name": row.name,
        "municipality": row.municipality, "distance_meters": row.distance_meters,
        "location": StationLocationResponse(
            latitude=row.latitude, longitude=row.longitude, source=row.location_source,
        ),
        "price": price,
    }


@router.get(
    "/fuel/stations",
    response_model=list[NearbyFuelStation],
    responses={503: {"model": ErrorResponse}},
)
async def nearby_fuel_stations(
    session: Annotated[Session, Depends(get_session)],
    settings: Annotated[Settings, Depends(get_api_settings)],
    latitude: Annotated[float, Query(ge=-90, le=90)],
    longitude: Annotated[float, Query(ge=-180, le=180)],
    fuel_type: FuelType = FuelType.CNG,
    radius_meters: Annotated[int, Query(ge=100, le=100_000)] = 20_000,
    limit: Annotated[int, Query(ge=1, le=100)] = 30,
    query: Annotated[str, Query(max_length=100)] = "",
) -> list[NearbyFuelStation] | JSONResponse:
    try:
        rows = await _nearby_station_rows(
            session, latitude=latitude, longitude=longitude, fuel_type=fuel_type,
            radius_meters=radius_meters, limit=limit, query=query,
        )
    except SQLAlchemyError:
        return database_unavailable_response()
    now = datetime.now(UTC)
    return [
        NearbyFuelStation(**_nearby_station_fields(
            row, fuel_type=fuel_type, settings=settings, now=now,
        ))
        for row in rows
    ]


NEAREST_FUEL_STATION_CANDIDATES = 30


@router.get(
    "/fuel/stations/nearest",
    response_model=NearestFuelStationsResponse,
    responses={503: {"model": ErrorResponse}},
)
async def nearest_fuel_stations(
    session: Annotated[Session, Depends(get_session)],
    provider: Annotated[RoutingProvider, Depends(get_routing_provider)],
    settings: Annotated[Settings, Depends(get_api_settings)],
    latitude: Annotated[float, Query(ge=-90, le=90)],
    longitude: Annotated[float, Query(ge=-180, le=180)],
    fuel_type: FuelType = FuelType.CNG,
    limit: Annotated[int, Query(ge=1, le=10)] = 5,
    radius_meters: Annotated[int, Query(ge=100, le=100_000)] = 50_000,
    allow_highways: bool = True,
    optimize_for: RouteObjective = "time",
) -> NearestFuelStationsResponse | JSONResponse:
    """Nearest stations by driving distance, with nominal driving time.

    PostGIS prunes a bounded straight-line candidate pool. One batched Valhalla
    matrix request then costs the pool. A routing failure keeps the stations
    with null costs, so prices stay available.
    """
    pool = min(max(limit * 3, limit), NEAREST_FUEL_STATION_CANDIDATES)
    try:
        rows = await _nearby_station_rows(
            session, latitude=latitude, longitude=longitude, fuel_type=fuel_type,
            radius_meters=radius_meters, limit=pool,
        )
    except SQLAlchemyError:
        return database_unavailable_response()
    now = datetime.now(UTC)
    costs: list[MatrixCost | None] = [None] * len(rows)
    road_costs: Literal["available", "unavailable"] = "available"
    origin = Coordinate(latitude, longitude)
    batch = settings.valhalla_matrix_batch_size
    try:
        for offset in range(0, len(rows), batch):
            targets = tuple(
                Coordinate(row.latitude, row.longitude) for row in rows[offset:offset + batch]
            )
            result = await provider.matrix(MatrixRequest(
                sources=(origin,), targets=targets, departure_at=now,
                allow_highways=allow_highways, optimize_for=optimize_for,
                urgent=True,
            ))
            costs[offset:offset + len(targets)] = result.costs[0]
    except RoutingError:
        costs = [None] * len(rows)
        road_costs = "unavailable"
    stations = [
        NearestFuelStation(
            **_nearby_station_fields(row, fuel_type=fuel_type, settings=settings, now=now),
            road_distance_meters=cost.distance_meters if cost else None,
            road_duration_seconds=cost.duration_seconds if cost else None,
        )
        for row, cost in zip(rows, costs, strict=True)
    ]
    stations.sort(key=lambda station: (
        station.road_distance_meters is None,
        station.road_distance_meters
        if station.road_distance_meters is not None else station.distance_meters,
        station.distance_meters,
        station.mimit_station_id,
    ))
    return NearestFuelStationsResponse(road_costs=road_costs, stations=stations[:limit])


@router.get(
    "/cng/stations/{mimit_station_id}",
    response_model=StationDetailResponse,
    responses={
        404: {"model": ErrorResponse, "description": "Station not found."},
        422: {"model": ErrorResponse, "description": "Invalid station ID or arrival time."},
        503: {"model": ErrorResponse, "description": "Station database unavailable."},
    },
)
async def station_detail(
    mimit_station_id: MimitStationId,
    session: Annotated[Session, Depends(get_session)],
    settings: Annotated[Settings, Depends(get_api_settings)],
    arrival_at: Annotated[
        datetime | None,
        Query(description="Optional timezone-aware arrival instant for opening evaluation."),
    ] = None,
    fuel_type: FuelType = FuelType.CNG,
) -> StationDetailResponse | JSONResponse:
    if arrival_at is not None and (arrival_at.tzinfo is None or arrival_at.utcoffset() is None):
        return error_response(422, "invalid_request", "arrival_at must include a UTC offset.")
    try:
        station = await run_query(
            session, load_station_detail, mimit_station_id, fuel_type
        )
    except SQLAlchemyError:
        return database_unavailable_response()
    if station is None:
        return error_response(
            404, "station_not_found", f"The {fuel_type.name} station was not found.",
        )
    return _station_detail_response(
        station, arrival_at=arrival_at, settings=settings, fuel_type=fuel_type,
    )


@router.post(
    "/routes/with-cng-stop",
    response_model=RouteWithCngStopResponse,
    responses={
        404: {"model": ErrorResponse, "description": "Station not found."},
        409: {"model": ErrorResponse, "description": "Station cannot be routed."},
        422: {"model": ErrorResponse, "description": "Invalid request or no route."},
        502: {"model": ErrorResponse, "description": "Invalid routing provider response."},
        503: {"model": ErrorResponse, "description": "Database or routing unavailable."},
    },
)
async def route_with_cng_stop(
    request: RouteWithCngStopRequest,
    session: Annotated[Session, Depends(get_session)],
    provider: Annotated[RoutingProvider, Depends(get_routing_provider)],
    settings: Annotated[Settings, Depends(get_api_settings)],
) -> RouteWithCngStopResponse | JSONResponse:
    try:
        station = await run_query(
            session, load_station_detail, request.mimit_station_id, request.fuel_type
        )
    except SQLAlchemyError:
        return database_unavailable_response()
    if station is None:
        return error_response(
            404, "station_not_found", f"The {request.fuel_type.name} station was not found.",
        )
    if not station.is_active:
        return error_response(409, "station_inactive", "The fuel station is inactive.")
    if station.latitude is None or station.longitude is None:
        return error_response(
            409,
            "station_location_unavailable",
            "The fuel station has no usable location.",
        )

    origin = Coordinate(request.origin.latitude, request.origin.longitude)
    destination = Coordinate(request.destination.latitude, request.destination.longitude)
    stop = Coordinate(station.latitude, station.longitude)
    route_request = with_waypoints(to_route_request(request, settings), (stop,))
    try:
        route = await provider.route_with_waypoints(route_request)
    except RoutingError as error:
        return routing_error_response(error, "No route was found through the selected station.")


    departure_at = request.departure_at or datetime.now(UTC)
    stop_arrival_at = fuel_stop_arrival_times(
        departure_at=departure_at,
        leg_durations_seconds=(leg.duration_seconds for leg in route.legs),
        stop_count=1,
        dwell_seconds_per_refueling_stop=settings.cng_refuel_dwell_seconds,
    )[0]
    navigation = build_navigation_timing(
        encoded_polylines=(leg.encoded_polyline for leg in route.legs),
        driving_duration_seconds=route.duration_seconds,
        fuel_stop_ids=(station.mimit_station_id,),
        departure_at=departure_at,
        dwell_seconds_per_refueling_stop=settings.cng_refuel_dwell_seconds,
    )
    coordinates = (origin, stop, destination)
    kinds = ("origin_to_cng_station", "cng_station_to_destination")
    legs = [
        RouteLegResponse(
            kind=kinds[index],
            origin=CoordinateRequest(
                latitude=coordinates[index].latitude,
                longitude=coordinates[index].longitude,
            ),
            destination=CoordinateRequest(
                latitude=coordinates[index + 1].latitude,
                longitude=coordinates[index + 1].longitude,
            ),
            distance_meters=leg.distance_meters,
            duration_seconds=leg.duration_seconds,
            geometry=RouteGeometry(encoded_polyline=leg.encoded_polyline),
            maneuvers=[
                ManeuverResponse.model_validate(asdict(maneuver)) for maneuver in leg.maneuvers
            ],
            speed_limits=[
                RouteSpeedLimitResponse.model_validate(asdict(speed_limit))
                for speed_limit in leg.speed_limits
            ],
            speed_limit_source=(
                "valhalla_graph" if leg.speed_limit_source == "valhalla_graph" else None
            ),
            uses_highways=leg.uses_highways,
        )
        for index, leg in enumerate(route.legs)
    ]
    return RouteWithCngStopResponse(
        selected_stop=SelectedCngStopResponse(
            mimit_station_id=station.mimit_station_id,
            name=station.name,
            municipality=station.municipality,
            province=station.province,
            location=CoordinateRequest(latitude=stop.latitude, longitude=stop.longitude),
            expected_arrival_at=stop_arrival_at,
            dwell_time_seconds=settings.cng_refuel_dwell_seconds,
        ),
        distance_meters=route.distance_meters,
        duration_seconds=route.duration_seconds,
        legs=legs,
        provider="valhalla",
        uses_highways=route.uses_highways,
        navigation=_navigation_timing_response(navigation),
    )


@router.post(
    "/routes/with-cng-itinerary",
    response_model=RouteWithCngItineraryResponse,
    responses={
        404: {"model": ErrorResponse, "description": "One or more stations were not found."},
        409: {"model": ErrorResponse, "description": "The itinerary is unusable or unsafe."},
        422: {"model": ErrorResponse, "description": "Invalid request or no route."},
        502: {"model": ErrorResponse, "description": "Invalid routing provider response."},
        503: {"model": ErrorResponse, "description": "Database or routing unavailable."},
    },
)
async def route_with_cng_itinerary(
    request: RouteWithCngItineraryRequest,
    session: Annotated[Session, Depends(get_session)],
    provider: Annotated[RoutingProvider, Depends(get_routing_provider)],
    settings: Annotated[Settings, Depends(get_api_settings)],
) -> RouteWithCngItineraryResponse | JSONResponse:
    station_ids = tuple(request.mimit_station_ids)
    try:
        stations_by_id = await run_query(
            session, load_station_route_points, station_ids, request.fuel_type
        )
    except SQLAlchemyError:
        return database_unavailable_response()
    missing_ids = [station_id for station_id in station_ids if station_id not in stations_by_id]
    if missing_ids:
        return error_response(
            404,
            "station_not_found",
            "One or more fuel stations in the itinerary were not found.",
        )
    stations = [stations_by_id[station_id] for station_id in station_ids]
    if any(not station.is_active for station in stations):
        return error_response(
            409,
            "station_inactive",
            "One or more fuel stations in the itinerary are inactive.",
        )
    if any(station.latitude is None or station.longitude is None for station in stations):
        return error_response(
            409,
            "station_location_unavailable",
            "One or more fuel stations in the itinerary have no usable location.",
        )

    origin = Coordinate(request.origin.latitude, request.origin.longitude)
    destination = Coordinate(request.destination.latitude, request.destination.longitude)
    stop_coordinates = tuple(
        Coordinate(float(station.latitude), float(station.longitude)) for station in stations
    )
    route_request = with_waypoints(to_route_request(request, settings), stop_coordinates)
    try:
        route = await provider.route_with_waypoints(route_request)
    except RoutingError as error:
        return routing_error_response(
            error, "No route was found through the complete CNG itinerary."
        )


    coordinates = (origin, *stop_coordinates, destination)
    response_legs: list[CngItineraryRouteLegResponse] = []
    for index, leg in enumerate(route.legs):
        available_range_km = (
            request.estimated_remaining_cng_range_km
            if index == 0
            else request.effective_cng_range_km
        )
        remaining_range_km = available_range_km - leg.distance_meters / 1_000
        reserve_margin_km = remaining_range_km - request.reserve_cng_range_km
        if reserve_margin_km < 0:
            return error_response(
                409,
                "cng_itinerary_out_of_range",
                "At least one routed leg cannot preserve the requested CNG reserve.",
            )
        kind: Literal[
            "origin_to_cng_station",
            "cng_station_to_cng_station",
            "cng_station_to_destination",
        ]
        if index == 0:
            kind = "origin_to_cng_station"
        elif index == len(route.legs) - 1:
            kind = "cng_station_to_destination"
        else:
            kind = "cng_station_to_cng_station"
        response_legs.append(
            CngItineraryRouteLegResponse(
                sequence=index + 1,
                kind=kind,
                origin=CoordinateRequest(
                    latitude=coordinates[index].latitude,
                    longitude=coordinates[index].longitude,
                ),
                destination=CoordinateRequest(
                    latitude=coordinates[index + 1].latitude,
                    longitude=coordinates[index + 1].longitude,
                ),
                distance_meters=leg.distance_meters,
                duration_seconds=leg.duration_seconds,
                geometry=RouteGeometry(encoded_polyline=leg.encoded_polyline),
                maneuvers=[
                    ManeuverResponse.model_validate(asdict(maneuver))
                    for maneuver in leg.maneuvers
                ],
                speed_limits=[
                    RouteSpeedLimitResponse.model_validate(asdict(speed_limit))
                    for speed_limit in leg.speed_limits
                ],
                speed_limit_source=(
                    "valhalla_graph" if leg.speed_limit_source == "valhalla_graph" else None
                ),
                uses_highways=leg.uses_highways,
                available_range_at_departure_km=available_range_km,
                estimated_remaining_range_at_arrival_km=remaining_range_km,
                reserve_margin_at_arrival_km=reserve_margin_km,
            )
        )

    # Valhalla serializes the trip summary and every leg summary independently.
    # Their rounded totals can diverge by several metres once an itinerary has
    # many stops, so expose the authoritative sum of the legs that were actually
    # range-validated above.
    distance_meters = sum(leg.distance_meters for leg in route.legs)
    duration_seconds = sum(leg.duration_seconds for leg in route.legs)
    departure_at = request.departure_at or datetime.now(UTC)
    stop_arrivals = fuel_stop_arrival_times(
        departure_at=departure_at,
        leg_durations_seconds=(leg.duration_seconds for leg in route.legs),
        stop_count=len(stations),
        dwell_seconds_per_refueling_stop=settings.cng_refuel_dwell_seconds,
    )
    navigation = build_navigation_timing(
        encoded_polylines=(leg.encoded_polyline for leg in route.legs),
        driving_duration_seconds=duration_seconds,
        fuel_stop_ids=station_ids,
        departure_at=departure_at,
        dwell_seconds_per_refueling_stop=settings.cng_refuel_dwell_seconds,
    )
    return RouteWithCngItineraryResponse(
        selected_stops=[
            CngItineraryStopResponse(
                sequence=index,
                mimit_station_id=station.mimit_station_id,
                name=station.name,
                municipality=station.municipality,
                province=station.province,
                location=CoordinateRequest(
                    latitude=stop.latitude,
                    longitude=stop.longitude,
                ),
                expected_arrival_at=stop_arrivals[index - 1],
                dwell_time_seconds=settings.cng_refuel_dwell_seconds,
            )
            for index, (station, stop) in enumerate(
                zip(stations, stop_coordinates, strict=True),
                start=1,
            )
        ],
        distance_meters=distance_meters,
        duration_seconds=duration_seconds,
        legs=response_legs,
        provider="valhalla",
        uses_highways=route.uses_highways,
        navigation=_navigation_timing_response(navigation),
    )


def _current_price_response(
    price, *, fuel_type: FuelType, reference_at: datetime, freshness_seconds: float,
) -> StationCurrentCngPriceResponse:
    evaluated = evaluate_price(
        CurrentCngPrice(
            unit_price=Decimal(price.unit_price),
            currency=price.currency,
            unit=price.unit,
            service_mode=price.service_mode,
            observed_at=price.observed_at,
            ingested_at=price.ingested_at,
            source_name=price.source_name,
        ),
        eta=reference_at,
        freshness_seconds=freshness_seconds,
    )
    assert evaluated is not None
    return StationCurrentCngPriceResponse.model_validate({
        **asdict(evaluated),
        "unit_price": float(evaluated.unit_price),
        "fuel_type": fuel_type,
    })


def _station_detail_response(
    station: StationDetail, *, arrival_at: datetime | None, settings: Settings,
    fuel_type: FuelType = FuelType.CNG,
) -> StationDetailResponse:
    reference_at = arrival_at or datetime.now(UTC)
    prices = [
        _current_price_response(
            price, fuel_type=fuel_type, reference_at=reference_at,
            freshness_seconds=settings.cng_price_freshness_hours * 3600,
        )
        for price in station.current_cng_prices
    ]

    osm = station.osm
    opening_status: Literal["not_requested", "evaluated", "location_unavailable"]
    opening_evaluation = None
    if arrival_at is None:
        opening_status = "not_requested"
    elif station.latitude is None or station.longitude is None:
        opening_status = "location_unavailable"
    else:
        opening_status = "evaluated"
        evaluated_opening = evaluate_opening_hours(
            osm.opening_hours if osm is not None else None,
            eta=arrival_at,
            latitude=station.latitude,
            longitude=station.longitude,
            timezone_name=settings.opening_hours_timezone,
            country="IT",
            source_confidence=osm.confidence if osm is not None else None,
        )
        opening_evaluation = OpeningHoursEvaluationResponse.model_validate(
            asdict(evaluated_opening)
        )

    return StationDetailResponse(
        mimit_station_id=station.mimit_station_id,
        name=station.name,
        address=station.address,
        municipality=station.municipality,
        province=station.province,
        brand=station.brand,
        manager=station.manager,
        station_type=station.station_type,
        is_active=station.is_active,
        location=(
            StationLocationResponse(
                latitude=station.latitude,
                longitude=station.longitude,
                source=station.location_source,
            )
            if station.latitude is not None and station.longitude is not None
            else None
        ),
        source_observed_at=station.source_observed_at,
        updated_at=station.updated_at,
        price_reference_at=reference_at,
        current_cng_prices=prices,
        osm=StationOsmResponse.model_validate(asdict(osm)) if osm is not None else None,
        opening_at_arrival=StationOpeningAtArrivalResponse(
            status=opening_status,
            evaluation=opening_evaluation,
        ),
    )
