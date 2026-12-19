import asyncio
import json
from pathlib import Path
from types import SimpleNamespace

import pytest

from compass.candidates.domain import (
    CandidateQueryResult,
    CorridorCandidateRequest,
    CorridorPolicy,
    SpatialCandidate,
)
from compass.candidates.geometry import (
    decode_polyline6,
    encode_polyline5,
    encode_polyline6,
    route_linestring_wkt,
    waypoint_route_as_base_route,
)
from compass.candidates.service import find_corridor_candidates
from compass.routing.domain import (
    BaseRoute,
    Coordinate,
    Maneuver,
    RouteLeg,
    RouteRequest,
    RoutingProviderError,
    WaypointRoute,
)


def _encode_polyline6(coordinates: list[tuple[float, float]]) -> str:
    encoded: list[str] = []
    previous_latitude = 0
    previous_longitude = 0
    for latitude, longitude in coordinates:
        latitude_value = round(latitude * 1_000_000)
        longitude_value = round(longitude * 1_000_000)
        for delta in (
            latitude_value - previous_latitude,
            longitude_value - previous_longitude,
        ):
            value = ~(delta << 1) if delta < 0 else delta << 1
            while value >= 0x20:
                encoded.append(chr((0x20 | (value & 0x1F)) + 63))
                value >>= 5
            encoded.append(chr(value + 63))
        previous_latitude = latitude_value
        previous_longitude = longitude_value
    return "".join(encoded)


@pytest.mark.parametrize(
    ("effective_range", "uncapped", "radius", "cap"),
    [
        (10, 2, 5, "minimum"),
        (150, 30, 30, "none"),
        (400, 80, 50, "maximum"),
    ],
)
def test_corridor_policy_applies_range_fraction_and_caps(
    effective_range: float,
    uncapped: float,
    radius: float,
    cap: str,
) -> None:
    result = CorridorPolicy().radius_for(effective_range)

    assert result.range_fraction == 0.20
    assert result.uncapped_radius_km == uncapped
    assert result.radius_km == radius
    assert result.cap_applied == cap


@pytest.mark.parametrize("effective_range", [0, -1])
def test_corridor_policy_rejects_non_positive_range(effective_range: float) -> None:
    with pytest.raises(ValueError, match="effective_cng_range_km"):
        CorridorPolicy().radius_for(effective_range)


def test_corridor_policy_uses_configured_factor_and_caps() -> None:
    policy = CorridorPolicy(
        range_fraction=0.10,
        minimum_radius_km=2,
        maximum_radius_km=20,
        candidate_limit=50,
    )

    uncapped = policy.radius_for(150)
    capped = policy.radius_for(500)

    assert uncapped.radius_km == 15
    assert uncapped.cap_applied == "none"
    assert capped.uncapped_radius_km == 50
    assert capped.radius_km == 20
    assert capped.cap_applied == "maximum"


def test_corridor_request_validates_excluded_official_station_ids() -> None:
    route = RouteRequest(
        origin=Coordinate(45.4642, 9.19),
        destination=Coordinate(44.4949, 11.3426),
    )

    request = CorridorCandidateRequest(
        route=route,
        effective_cng_range_km=300,
        excluded_mimit_station_ids=("1001", "1002"),
    )

    assert request.excluded_mimit_station_ids == ("1001", "1002")
    with pytest.raises(ValueError, match="distinct"):
        CorridorCandidateRequest(route, 300, ("1001", "1001"))
    with pytest.raises(ValueError, match="numeric"):
        CorridorCandidateRequest(route, 300, ("station-1",))


def test_polyline6_decodes_to_wgs84_linestring() -> None:
    encoded = _encode_polyline6([(45.4642, 9.19), (44.4949, 11.3426)])

    decoded = decode_polyline6(encoded, max_points=10)

    assert decoded == (
        Coordinate(latitude=45.4642, longitude=9.19),
        Coordinate(latitude=44.4949, longitude=11.3426),
    )
    assert route_linestring_wkt(decoded) == ("LINESTRING(9.190000 45.464200,11.342600 44.494900)")


def test_polyline6_encoder_preserves_coordinate_order_and_precision() -> None:
    coordinates = (
        Coordinate(latitude=45.438401, longitude=10.991611),
        Coordinate(latitude=45.420002, longitude=11.010003),
    )

    assert decode_polyline6(encode_polyline6(coordinates), max_points=10) == coordinates


def test_polyline5_encoder_preserves_e5_wire_format() -> None:
    coordinates = (
        Coordinate(latitude=38.5, longitude=-120.2),
        Coordinate(latitude=40.7, longitude=-120.95),
        Coordinate(latitude=43.252, longitude=-126.453),
    )

    assert encode_polyline5(coordinates) == "_p~iF~ps|U_ulLnnqC_mqNvxq`@"


@pytest.mark.parametrize("encoder", [encode_polyline5, encode_polyline6])
@pytest.mark.parametrize("coordinates", [(), (Coordinate(45.0, 11.0),)])
def test_polyline_encoders_require_two_coordinates(encoder, coordinates) -> None:
    with pytest.raises(ValueError, match="at least two coordinates"):
        encoder(coordinates)


def test_waypoint_route_joins_legs_through_selected_stop() -> None:
    origin = Coordinate(latitude=45.438401, longitude=10.991611)
    stop = Coordinate(latitude=45.420002, longitude=11.010003)
    destination = Coordinate(latitude=45.400004, longitude=11.030005)
    route = WaypointRoute(
        distance_meters=8_500,
        duration_seconds=720,
        legs=(
            RouteLeg(
                distance_meters=4_000,
                duration_seconds=330,
                encoded_polyline=encode_polyline6((origin, stop)),
                maneuvers=(),
            ),
            RouteLeg(
                distance_meters=4_500,
                duration_seconds=390,
                encoded_polyline=encode_polyline6((stop, destination)),
                maneuvers=(),
            ),
        ),
        provider="valhalla",
    )

    base_route = waypoint_route_as_base_route(route, max_points=10)

    assert decode_polyline6(base_route.encoded_polyline, max_points=10) == (
        origin,
        stop,
        destination,
    )
    assert base_route.distance_meters == 8_500
    assert base_route.duration_seconds == 720


def test_polyline6_decodes_checked_in_valhalla_shape() -> None:
    payload = json.loads(
        (Path(__file__).parent / "fixtures" / "valhalla_route_response.json").read_text()
    )

    decoded = decode_polyline6(payload["trip"]["legs"][0]["shape"], max_points=100)

    assert decoded == (
        Coordinate(latitude=38.5, longitude=-120.2),
        Coordinate(latitude=40.7, longitude=-120.95),
        Coordinate(latitude=43.252, longitude=-126.453),
    )


@pytest.mark.parametrize("encoded", ["", "_", "\n??"])
def test_polyline6_rejects_invalid_geometry(encoded: str) -> None:
    with pytest.raises(RoutingProviderError):
        decode_polyline6(encoded, max_points=10)


def test_polyline6_enforces_provider_point_limit() -> None:
    encoded = _encode_polyline6([(45.0, 9.0), (45.1, 9.1), (45.2, 9.2)])

    with pytest.raises(RoutingProviderError, match="point limit"):
        decode_polyline6(encoded, max_points=2)


class _FakeProvider:
    def __init__(self, route: BaseRoute) -> None:
        self.route_result = route
        self.calls: list[RouteRequest] = []

    async def route(self, request: RouteRequest) -> BaseRoute:
        self.calls.append(request)
        return self.route_result

    async def is_ready(self) -> bool:
        return True


def test_spatial_service_routes_once_and_exposes_pruning_metrics(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    request = CorridorCandidateRequest(
        route=RouteRequest(
            origin=Coordinate(45.4642, 9.19),
            destination=Coordinate(44.4949, 11.3426),
        ),
        effective_cng_range_km=300,
    )
    provider = _FakeProvider(
        BaseRoute(
            distance_meters=220_000,
            duration_seconds=8_000,
            encoded_polyline=_encode_polyline6([(45.4642, 9.19), (44.4949, 11.3426)]),
            maneuvers=(Maneuver(1, "Procedi.", 220_000, 8_000, 0, 1),),
            provider="valhalla",
        )
    )
    candidate = SpatialCandidate(
        station_id=7,
        mimit_station_id="1001",
        name="Milano Metano",
        municipality="Milano",
        province="MI",
        latitude=45.4642,
        longitude=9.19,
        straight_line_distance_to_route_meters=0,
        route_fraction=0,
    )
    captured: dict[str, object] = {}

    class FakeRepository:
        def __init__(self, session: object) -> None:
            captured["session"] = session

        def within_corridor(self, **kwargs: object) -> CandidateQueryResult:
            captured.update(kwargs)
            # The synchronous PostGIS query must run outside the event loop thread.
            try:
                asyncio.get_running_loop()
            except RuntimeError:
                captured["off_event_loop"] = True
            return CandidateQueryResult(1512, 1505, 83, (candidate,))

    monkeypatch.setattr(
        "compass.candidates.service.PostgisCandidateRepository",
        FakeRepository,
    )
    session = SimpleNamespace()

    result = asyncio.run(
        find_corridor_candidates(
            session,  # type: ignore[arg-type]
            provider,
            request,
            policy=CorridorPolicy(candidate_limit=1),
            max_route_geometry_points=100,
        )
    )

    assert provider.calls == [request.route]
    assert captured["off_event_loop"] is True
    assert captured["radius_meters"] == 50_000
    assert captured["limit"] == 1
    assert captured["excluded_mimit_station_ids"] == ()
    assert str(captured["route_wkt"]).startswith("LINESTRING(9.190000 45.464200")
    assert result.candidates == (candidate,)
    assert result.metrics.active_station_count == 1512
    assert result.metrics.active_station_with_location_count == 1505
    assert result.metrics.excluded_missing_location_count == 7
    assert result.metrics.corridor_candidate_count == 83
    assert result.metrics.returned_candidate_count == 1
    assert result.metrics.pruned_with_location_count == 1422
    assert result.metrics.reduction_ratio == pytest.approx(1 - 83 / 1505)
    assert result.metrics.candidate_limit_applied is True
    assert result.metrics.routing_calls == 1

    provider.calls.clear()
    precomputed = asyncio.run(
        find_corridor_candidates(
            session,  # type: ignore[arg-type]
            provider,
            request,
            policy=CorridorPolicy(candidate_limit=1),
            max_route_geometry_points=100,
            base_route=provider.route_result,
        )
    )

    assert provider.calls == []
    assert precomputed.base_route is provider.route_result
