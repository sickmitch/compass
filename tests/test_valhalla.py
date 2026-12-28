import asyncio
import json
from pathlib import Path

import httpx
import pytest

from compass.routing.domain import (
    Coordinate,
    MatrixCost,
    MatrixLocationError,
    MatrixRequest,
    NoRouteError,
    RouteOriginDirection,
    RouteRequest,
    RoutingProviderError,
    RoutingUnavailableError,
    WaypointRouteRequest,
)
from compass.routing.valhalla import (
    ValhallaRoutingAdapter,
    _parse_matrix,
    _parse_speed_limit_profile,
)

FIXTURE = Path(__file__).parent / "fixtures" / "valhalla_route_response.json"


def _request() -> RouteRequest:
    return RouteRequest(
        origin=Coordinate(latitude=45.4642, longitude=9.1900),
        destination=Coordinate(latitude=45.4781, longitude=9.2271),
    )


def _adapter(handler: httpx.AsyncBaseTransport) -> tuple[ValhallaRoutingAdapter, httpx.AsyncClient]:
    client = httpx.AsyncClient(transport=handler)
    return (
        ValhallaRoutingAdapter(
            base_url="http://valhalla.test:8002/",
            connect_timeout_seconds=1,
            read_timeout_seconds=2,
            user_agent="compass-test/0.1.0",
            client=client,
        ),
        client,
    )


def _speed_limit_adapter(
    handler: httpx.AsyncBaseTransport,
) -> tuple[ValhallaRoutingAdapter, httpx.AsyncClient]:
    client = httpx.AsyncClient(transport=handler)
    return (
        ValhallaRoutingAdapter(
            base_url="http://valhalla.test:8002/",
            connect_timeout_seconds=1,
            read_timeout_seconds=2,
            user_agent="compass-test/0.1.0",
            speed_limits_enabled=True,
            client=client,
        ),
        client,
    )


def test_route_translates_request_and_normalizes_response() -> None:
    fixture = json.loads(FIXTURE.read_text())

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "POST"
        assert request.url == "http://valhalla.test:8002/route"
        assert request.headers["user-agent"] == "compass-test/0.1.0"
        payload = json.loads(request.content)
        assert payload == {
            "locations": [
                {"lat": 45.4642, "lon": 9.19, "type": "break"},
                {"lat": 45.4781, "lon": 9.2271, "type": "break"},
            ],
            "costing": "auto",
            "costing_options": {"auto": {"speed_types": ["constrained", "freeflow"]}},
            "units": "kilometers",
            "language": "it-IT",
            "directions_type": "instructions",
            "shape_format": "polyline6",
        }
        return httpx.Response(200, json=fixture)

    adapter, client = _adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())

    assert route.provider == "valhalla"
    assert route.distance_meters == 2500
    assert route.duration_seconds == 320
    assert route.encoded_polyline == fixture["trip"]["legs"][0]["shape"]
    assert len(route.maneuvers) == 2
    assert route.maneuvers[0].distance_meters == 2100
    assert route.maneuvers[1].street_names == ("Via Milano",)
    assert route.maneuvers[0].sign is None
    sign = route.maneuvers[1].sign
    assert sign is not None
    assert tuple(element.text for element in sign.exit_number_elements) == ("2",)
    assert sign.exit_number_elements[0].consecutive_count == 1
    assert tuple(element.text for element in sign.exit_branch_elements) == ("A1", "E 35")
    assert tuple(element.text for element in sign.exit_toward_elements) == ("Bologna",)
    assert tuple(element.text for element in sign.exit_name_elements) == ("Casalecchio",)
    assert route.maneuvers[1].roundabout_exit_count == 2


@pytest.mark.parametrize("costing", ["pedestrian", "bicycle"])
def test_active_travel_costing_without_automotive_enrichment(costing) -> None:
    fixture = json.loads(FIXTURE.read_text())
    payloads: list[dict[str, object]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.url.path == "/route"
        payloads.append(json.loads(request.content))
        return httpx.Response(200, json=fixture)

    adapter, client = _speed_limit_adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(adapter.route(RouteRequest(
            origin=Coordinate(latitude=45.4642, longitude=9.1900),
            destination=Coordinate(latitude=45.4781, longitude=9.2271),
            costing=costing,
            allow_highways=False,
        )))
    finally:
        asyncio.run(client.aclose())

    assert payloads[0]["costing"] == costing
    assert len(payloads) == 1
    assert "costing_options" not in payloads[0]
    assert "date_time" not in payloads[0]
    assert route.speed_limits == ()


def test_route_applies_direction_only_to_the_origin_location() -> None:
    fixture = json.loads(FIXTURE.read_text())

    def handler(request: httpx.Request) -> httpx.Response:
        locations = json.loads(request.content)["locations"]
        assert locations[0] == {
            "lat": 45.4642,
            "lon": 9.19,
            "type": "break",
            "heading": 91.5,
            "heading_tolerance": 45,
        }
        assert locations[1] == {
            "lat": 45.4781,
            "lon": 9.2271,
            "type": "break",
        }
        return httpx.Response(200, json=fixture)

    adapter, client = _adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(
            adapter.route(
                RouteRequest(
                    origin=Coordinate(45.4642, 9.19),
                    destination=Coordinate(45.4781, 9.2271),
                    origin_direction=RouteOriginDirection(91.5, 45),
                )
            )
        )
    finally:
        asyncio.run(client.aclose())

    assert route.provider == "valhalla"


def test_route_excludes_highways_and_reports_provider_highway_usage() -> None:
    fixture = json.loads(FIXTURE.read_text())
    fixture["trip"]["legs"][0]["summary"]["has_highway"] = False

    def handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content)
        assert payload["costing_options"] == {
            "auto": {"use_highways": 0.0, "exclude_highways": True,
                     "speed_types": ["constrained", "freeflow"]}
        }
        return httpx.Response(200, json=fixture)

    adapter, client = _adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(
            adapter.route(
                RouteRequest(
                    origin=Coordinate(45.4642, 9.19),
                    destination=Coordinate(45.4781, 9.2271),
                    allow_highways=False,
                )
            )
        )
    finally:
        asyncio.run(client.aclose())

    assert route.uses_highways is False


def test_route_rejects_highway_returned_for_no_highway_request() -> None:
    fixture = json.loads(FIXTURE.read_text())
    fixture["trip"]["legs"][0]["summary"]["has_highway"] = True
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json=fixture))
    )
    try:
        with pytest.raises(NoRouteError, match="without highways"):
            asyncio.run(
                adapter.route(
                    RouteRequest(
                        origin=Coordinate(45.4642, 9.19),
                        destination=Coordinate(45.4781, 9.2271),
                        allow_highways=False,
                    )
                )
            )
    finally:
        asyncio.run(client.aclose())


def test_route_uses_trip_summary_as_highway_detection_fallback() -> None:
    fixture = json.loads(FIXTURE.read_text())
    fixture["trip"]["summary"]["has_highway"] = True
    fixture["trip"]["legs"][0]["summary"]["has_highway"] = False
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json=fixture))
    )
    try:
        route = asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())

    assert route.uses_highways is True


def test_route_enriches_speed_limits_by_shape_index_and_merges_equal_edges() -> None:
    fixture = json.loads(FIXTURE.read_text())
    calls: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request.url.path)
        if request.url.path == "/route":
            return httpx.Response(200, json=fixture)
        assert request.url.path == "/trace_attributes"
        assert json.loads(request.content) == {
            "encoded_polyline": fixture["trip"]["legs"][0]["shape"],
            "shape_match": "edge_walk",
            "costing": "auto",
            "filters": {
                "attributes": [
                    "edge.begin_shape_index",
                    "edge.end_shape_index",
                    "edge.speed_limit",
                ],
                "action": "include",
            },
        }
        return httpx.Response(
            200,
            json={
                "edges": [
                    {"begin_shape_index": 0, "end_shape_index": 3, "speed_limit": 50},
                    {"begin_shape_index": 3, "end_shape_index": 7, "speed_limit": 50},
                    {"begin_shape_index": 7, "end_shape_index": 9, "speed_limit": 0},
                    {"begin_shape_index": 9, "end_shape_index": 10, "speed_limit": 90},
                ]
            },
        )

    adapter, client = _speed_limit_adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())

    assert calls == ["/route", "/trace_attributes"]
    assert route.speed_limit_source == "valhalla_graph"
    assert [
        (item.begin_shape_index, item.end_shape_index, item.speed_limit_kph)
        for item in route.speed_limits
    ] == [(0, 7, 50), (9, 10, 90)]


@pytest.mark.parametrize(
    ("status_code", "trace_payload"),
    [
        (503, {"error": "trace unavailable"}),
        (200, {"edges": [{"end_shape_index": 1, "speed_limit": 50}]}),
    ],
)
def test_route_keeps_navigation_available_when_speed_limit_trace_fails(
    status_code: int,
    trace_payload: dict[str, object],
) -> None:
    fixture = json.loads(FIXTURE.read_text())

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/route":
            return httpx.Response(200, json=fixture)
        return httpx.Response(status_code, json=trace_payload)

    adapter, client = _speed_limit_adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())

    assert route.distance_meters == 2500
    assert route.speed_limits == ()
    assert route.speed_limit_source is None


def test_speed_limit_profile_rejects_malformed_or_non_monotonic_edges() -> None:
    with pytest.raises(RoutingProviderError, match="invalid shape indexes"):
        _parse_speed_limit_profile(
            {
                "edges": [
                    {"begin_shape_index": 4, "end_shape_index": 6, "speed_limit": 50},
                    {"begin_shape_index": 3, "end_shape_index": 7, "speed_limit": 70},
                ]
            }
        )

    with pytest.raises(RoutingProviderError, match="begin_shape_index"):
        _parse_speed_limit_profile(
            {"edges": [{"end_shape_index": 1, "speed_limit": 50}]}
        )

    with pytest.raises(RoutingProviderError, match="invalid shape indexes"):
        _parse_speed_limit_profile(
            {
                "edges": [
                    {"begin_shape_index": 0, "end_shape_index": 4, "speed_limit": 50},
                    {"begin_shape_index": 3, "end_shape_index": 5, "speed_limit": 70},
                ]
            }
        )

    with pytest.raises(RoutingProviderError, match="invalid shape indexes"):
        _parse_speed_limit_profile(
            {
                "edges": [
                    {"begin_shape_index": 0, "end_shape_index": 3, "speed_limit": 50}
                ]
            },
            maximum_shape_index=2,
        )

    assert _parse_speed_limit_profile(
        {
            "edges": [
                {"begin_shape_index": 0, "end_shape_index": 1, "speed_limit": 0},
                {"begin_shape_index": 1, "end_shape_index": 2, "speed_limit": 255},
            ]
        }
    ) == ()


def test_route_rejects_zero_cost_provider_result_as_non_navigable() -> None:
    fixture = json.loads(FIXTURE.read_text())
    fixture["trip"]["summary"]["length"] = 0
    fixture["trip"]["summary"]["time"] = 0

    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json=fixture))
    )
    try:
        with pytest.raises(RoutingProviderError, match="zero-cost route"):
            asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())


def test_waypoint_route_preserves_leg_boundaries() -> None:
    fixture = json.loads(FIXTURE.read_text())
    first_leg = fixture["trip"]["legs"][0]
    second_leg = json.loads(json.dumps(first_leg))
    second_leg["summary"] = {"length": 3.5, "time": 400}
    second_leg["shape"] = "second-leg-polyline"
    fixture["trip"]["summary"] = {"length": 6.0, "time": 720}
    fixture["trip"]["legs"] = [first_leg, second_leg]

    def handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content)
        assert payload["locations"] == [
            {
                "lat": 45.4642,
                "lon": 9.19,
                "type": "break",
                "heading": 135.0,
                "heading_tolerance": 45,
            },
            {"lat": 45.2, "lon": 9.7, "type": "break"},
            {"lat": 44.4949, "lon": 11.3426, "type": "break"},
        ]
        return httpx.Response(200, json=fixture)

    adapter, client = _adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(
            adapter.route_with_waypoints(
                WaypointRouteRequest(
                    origin=Coordinate(45.4642, 9.19),
                    destination=Coordinate(44.4949, 11.3426),
                    waypoints=(Coordinate(45.2, 9.7),),
                    origin_direction=RouteOriginDirection(135.0, 45),
                )
            )
        )
    finally:
        asyncio.run(client.aclose())

    assert route.distance_meters == 6000
    assert route.duration_seconds == 720
    assert len(route.legs) == 2
    assert route.legs[0].distance_meters == 2500
    assert route.legs[1].distance_meters == 3500
    assert route.legs[1].encoded_polyline == "second-leg-polyline"


def test_waypoint_route_enriches_each_leg_with_its_own_speed_profile() -> None:
    fixture = json.loads(FIXTURE.read_text())
    second_leg = json.loads(json.dumps(fixture["trip"]["legs"][0]))
    second_leg["shape"] = "second-leg-polyline"
    fixture["trip"]["summary"] = {"length": 5.0, "time": 640}
    fixture["trip"]["legs"] = [fixture["trip"]["legs"][0], second_leg]
    traced_shapes: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/route":
            return httpx.Response(200, json=fixture)
        payload = json.loads(request.content)
        traced_shapes.append(payload["encoded_polyline"])
        limit = 50 if len(traced_shapes) == 1 else 130
        return httpx.Response(
            200,
            json={
                "edges": [
                    {"begin_shape_index": 0, "end_shape_index": 10, "speed_limit": limit}
                ]
            },
        )

    adapter, client = _speed_limit_adapter(httpx.MockTransport(handler))
    try:
        route = asyncio.run(
            adapter.route_with_waypoints(
                WaypointRouteRequest(
                    origin=Coordinate(45.4642, 9.19),
                    destination=Coordinate(44.4949, 11.3426),
                    waypoints=(Coordinate(45.2, 9.7),),
                )
            )
        )
    finally:
        asyncio.run(client.aclose())

    assert traced_shapes == [
        fixture["trip"]["legs"][0]["shape"],
        "second-leg-polyline",
    ]
    assert [leg.speed_limits[0].speed_limit_kph for leg in route.legs] == [50, 130]
    assert route.duration_seconds == 640
    assert len(route.legs) == 2
    assert route.legs[0].distance_meters == 2500
    assert route.legs[1].distance_meters == 2500
    assert route.legs[1].encoded_polyline == "second-leg-polyline"


def test_waypoint_route_rejects_wrong_leg_count() -> None:
    fixture = json.loads(FIXTURE.read_text())
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json=fixture))
    )
    try:
        with pytest.raises(RoutingProviderError, match="number of legs"):
            asyncio.run(
                adapter.route_with_waypoints(
                    WaypointRouteRequest(
                        origin=Coordinate(45.4642, 9.19),
                        destination=Coordinate(44.4949, 11.3426),
                        waypoints=(Coordinate(45.2, 9.7),),
                    )
                )
            )
    finally:
        asyncio.run(client.aclose())


@pytest.mark.parametrize(
    ("status_code", "payload", "error_type"),
    [
        (400, {"error_code": 442, "error": "No path"}, NoRouteError),
        (400, {"error_code": 154, "error": "Invalid input"}, RoutingProviderError),
        (503, {"error": "Unavailable"}, RoutingUnavailableError),
    ],
)
def test_route_maps_provider_failures(
    status_code: int, payload: dict[str, object], error_type: type[Exception]
) -> None:
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(status_code, json=payload))
    )
    try:
        with pytest.raises(error_type):
            asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())


def test_route_rejects_malformed_success_response() -> None:
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json={"trip": {}}))
    )
    try:
        with pytest.raises(RoutingProviderError, match="missing status"):
            asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())


@pytest.mark.parametrize(
    ("mutation", "message"),
    [
        (
            lambda maneuver: maneuver["sign"]["exit_number_elements"][0].update(
                {"text": "   "}
            ),
            "text must not be blank",
        ),
        (
            lambda maneuver: maneuver.update({"roundabout_exit_count": -1}),
            "roundabout_exit_count must not be negative",
        ),
    ],
)
def test_route_rejects_invalid_structured_junction_guidance(mutation, message: str) -> None:
    fixture = json.loads(FIXTURE.read_text())
    mutation(fixture["trip"]["legs"][0]["maneuvers"][1])
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json=fixture))
    )
    try:
        with pytest.raises(RoutingProviderError, match=message):
            asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())


def test_status_requires_successful_json_object() -> None:
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json={"version": "3.8.3"}))
    )
    try:
        assert asyncio.run(adapter.is_ready()) is True
    finally:
        asyncio.run(client.aclose())


def test_network_failure_is_reported_as_unavailable() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("connection refused", request=request)

    adapter, client = _adapter(httpx.MockTransport(handler))
    try:
        with pytest.raises(RoutingUnavailableError):
            asyncio.run(adapter.route(_request()))
    finally:
        asyncio.run(client.aclose())


def test_matrix_translates_request_and_preserves_unreachable_pairs() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "POST"
        assert request.url == "http://valhalla.test:8002/sources_to_targets"
        assert json.loads(request.content) == {
            "sources": [{"lat": 45.4642, "lon": 9.19}],
            "targets": [
                {"lat": 45.4, "lon": 9.3},
                {"lat": 44.9, "lon": 10.1},
            ],
            "costing": "auto",
            "costing_options": {"auto": {"speed_types": ["constrained", "freeflow"]}},
            "units": "kilometers",
            "verbose": False,
            "shape_format": "no_shape",
        }
        return httpx.Response(
            200,
            json={
                "algorithm": "costmatrix",
                "units": "kilometers",
                "sources_to_targets": {
                    "durations": [[678, None]],
                    "distances": [[12.345, None]],
                },
            },
        )

    adapter, client = _adapter(httpx.MockTransport(handler))
    try:
        result = asyncio.run(
            adapter.matrix(
                MatrixRequest(
                    sources=(Coordinate(45.4642, 9.19),),
                    targets=(Coordinate(45.4, 9.3), Coordinate(44.9, 10.1)),
                )
            )
        )
    finally:
        asyncio.run(client.aclose())

    assert result.provider == "valhalla"
    assert result.algorithm == "costmatrix"
    assert result.costs[0][0] is not None
    assert result.costs[0][0].distance_meters == 12_345
    assert result.costs[0][0].duration_seconds == 678
    assert result.costs[0][1] is None


def test_matrix_applies_hard_highway_exclusion() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content)
        assert payload["costing_options"] == {
            "auto": {"use_highways": 0.0, "exclude_highways": True,
                     "speed_types": ["constrained", "freeflow"]}
        }
        return httpx.Response(
            200,
            json={
                "algorithm": "costmatrix",
                "units": "kilometers",
                "sources_to_targets": {"durations": [[60]], "distances": [[1.0]]},
            },
        )

    adapter, client = _adapter(httpx.MockTransport(handler))
    try:
        result = asyncio.run(
            adapter.matrix(
                MatrixRequest(
                    sources=(Coordinate(45.0, 9.0),),
                    targets=(Coordinate(45.1, 9.1),),
                    allow_highways=False,
                )
            )
        )
    finally:
        asyncio.run(client.aclose())

    assert result.costs[0][0] == MatrixCost(1_000.0, 60.0)


def test_matrix_maps_no_path_response_to_unreachable_cells() -> None:
    adapter, client = _adapter(
        httpx.MockTransport(
            lambda _request: httpx.Response(400, json={"error_code": 442, "error": "No path"})
        )
    )
    try:
        result = asyncio.run(
            adapter.matrix(
                MatrixRequest(
                    sources=(Coordinate(45, 9), Coordinate(44, 10)),
                    targets=(Coordinate(43, 11),),
                )
            )
        )
    finally:
        asyncio.run(client.aclose())

    assert result.algorithm == "no_route"
    assert result.costs == ((None,), (None,))


def test_matrix_reports_uncorrelatable_locations_separately() -> None:
    adapter, client = _adapter(
        httpx.MockTransport(
            lambda _request: httpx.Response(
                400, json={"error_code": 171, "error": "No suitable edges"}
            )
        )
    )
    try:
        with pytest.raises(MatrixLocationError):
            asyncio.run(
                adapter.matrix(
                    MatrixRequest(
                        sources=(Coordinate(45, 9),),
                        targets=(Coordinate(44, 10),),
                    )
                )
            )
    finally:
        asyncio.run(client.aclose())


@pytest.mark.parametrize(
    ("changes", "message"),
    [
        ({"units": "miles"}, "units"),
        ({"sources_to_targets": None}, "sources_to_targets"),
        ({"sources_to_targets": [[{"from_index": 0, "to_index": 0}]]}, "sources_to_targets"),
        ({"sources_to_targets": {"durations": [[2]]}}, "distances"),
        ({"sources_to_targets": {"durations": [[2]], "distances": [[1]] * 2}}, "source dimension"),
        ({"sources_to_targets": {"durations": [[2, 3]], "distances": [[1]]}}, "target dimension"),
        ({"sources_to_targets": {"durations": [None], "distances": [[1]]}}, "durations"),
        ({"sources_to_targets": {"durations": [[None]], "distances": [[1]]}},
         "both distance and time"),
        ({"sources_to_targets": {"durations": [["2"]], "distances": [[1]]}}, "durations"),
    ],
)
def test_matrix_rejects_malformed_success_response(
    changes: dict[str, object], message: str
) -> None:
    payload = {
        "algorithm": "costmatrix",
        "units": "kilometers",
        "sources_to_targets": {"durations": [[2]], "distances": [[1]]},
        **changes,
    }
    adapter, client = _adapter(
        httpx.MockTransport(lambda _request: httpx.Response(200, json=payload))
    )
    try:
        with pytest.raises(RoutingProviderError, match=message):
            asyncio.run(
                adapter.matrix(
                    MatrixRequest(
                        sources=(Coordinate(45, 9),),
                        targets=(Coordinate(44, 10),),
                    )
                )
            )
    finally:
        asyncio.run(client.aclose())


@pytest.mark.parametrize("value", [float("nan"), float("inf")])
def test_matrix_rejects_non_finite_costs(value: float) -> None:
    with pytest.raises(RoutingProviderError, match="finite"):
        _parse_matrix(
            {
                "algorithm": "costmatrix",
                "units": "kilometers",
                "sources_to_targets": {"durations": [[2]], "distances": [[value]]},
            },
            source_count=1,
            target_count=1,
        )


def test_matrices_of_one_plan_are_limited_and_tell_its_age() -> None:
    running = most = 0
    ages: list[str | None] = []

    async def handler(request: httpx.Request) -> httpx.Response:
        nonlocal running, most
        running += 1
        most = max(most, running)
        ages.append(request.headers.get("X-Compass-Plan-Age"))
        await asyncio.sleep(0.01)
        running -= 1
        return httpx.Response(200, json={
            "algorithm": "costmatrix", "units": "kilometers",
            "sources_to_targets": {"durations": [[60]], "distances": [[1.0]]},
        })

    async def run() -> None:
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
            adapter = ValhallaRoutingAdapter(
                base_url="http://valhalla.test", connect_timeout_seconds=1, read_timeout_seconds=2,
                user_agent="compass-test", client=client, matrix_concurrency=2,
            )
            point = (Coordinate(45, 9),)
            await asyncio.gather(*(adapter.matrix(MatrixRequest(point, point)) for _ in range(5)))
            await adapter.matrix(MatrixRequest(point, point, urgent=True))

    asyncio.run(run())
    assert most == 2
    assert all(age is not None and 0 <= int(age) < 2_000 for age in ages[:5])
    assert ages[5] is None
