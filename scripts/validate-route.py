"""Check saved successful route responses locally without printing journey details."""

import argparse
from dataclasses import asdict
from pathlib import Path

from pydantic import TypeAdapter

from compass.api.routes import (
    BaseRouteResponse,
    RouteWithIntermediateStopResponse,
    RouteWithIntermediateStopsResponse,
)
from compass.api.stations import RouteWithCngItineraryResponse, RouteWithCngStopResponse
from compass.navigation.domain import build_navigation_timing, fuel_stop_arrival_times

ROUTE = TypeAdapter(
    BaseRouteResponse
    | RouteWithIntermediateStopResponse
    | RouteWithIntermediateStopsResponse
    | RouteWithCngStopResponse
    | RouteWithCngItineraryResponse
)


def validate(payload: bytes) -> None:
    route = ROUTE.validate_json(payload)
    timing = route.navigation
    stops = []
    if isinstance(route, RouteWithCngItineraryResponse):
        stops = route.selected_stops
        if [stop.sequence for stop in stops] != list(range(1, len(stops) + 1)):
            raise ValueError("Invalid stop order")
    elif isinstance(route, RouteWithCngStopResponse):
        stops = [route.selected_stop]

    legs = [route] if isinstance(route, BaseRouteResponse) else route.legs
    if (
        isinstance(route, RouteWithIntermediateStopsResponse)
        and len(legs) != len(route.intermediate_stops) + 1
    ):
        raise ValueError("Missing waypoint leg")
    if stops and len(legs) != len(stops) + 1:
        raise ValueError("Missing fuel stop leg")

    dwell = timing.dwell_seconds_per_refueling_stop
    expected = build_navigation_timing(
        encoded_polylines=(leg.geometry.encoded_polyline for leg in legs),
        driving_duration_seconds=route.duration_seconds,
        fuel_stop_ids=(stop.mimit_station_id for stop in stops),
        departure_at=timing.departure_at,
        dwell_seconds_per_refueling_stop=dwell,
    )
    if timing.model_dump() != asdict(expected):
        raise ValueError("Inconsistent route identity or timing")
    if stops:
        if timing.departure_at is None or timing.departure_at.utcoffset() is None:
            raise ValueError("Missing departure offset")
        arrivals = fuel_stop_arrival_times(
            departure_at=timing.departure_at,
            leg_durations_seconds=(leg.duration_seconds for leg in legs),
            stop_count=len(stops),
            dwell_seconds_per_refueling_stop=dwell,
        )
        for stop, arrival in zip(stops, arrivals, strict=True):
            if stop.expected_arrival_at != arrival or stop.dwell_time_seconds != dwell:
                raise ValueError("Inconsistent stop timing")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("responses", type=Path, nargs="+")
    for index, file in enumerate(parser.parse_args().responses, start=1):
        try:
            validate(file.read_bytes())
        except (OSError, ValueError, OverflowError):
            parser.exit(1, f"Response {index} unreadable or inconsistent with the route contract\n")
        print(f"Response {index} verified")
