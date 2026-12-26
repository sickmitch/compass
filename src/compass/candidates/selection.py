"""Bound a dense corridor without crowding all its candidates into one area."""

from math import asin, cos, radians, sin, sqrt

from compass.candidates.domain import SpatialCandidate
from compass.routing.domain import Coordinate

EARTH_RADIUS_METERS = 6_371_008.8
ROUTE_BANDS = 40
FIRST_LEG_BANDS = 10


def great_circle_meters(first, second) -> float:
    """Lower bound of the road distance between two objects with latitude and longitude."""
    lat1, lat2 = radians(first.latitude), radians(second.latitude)
    half_lat = (lat2 - lat1) / 2
    half_lon = radians(second.longitude - first.longitude) / 2
    value = sin(half_lat) ** 2 + cos(lat1) * cos(lat2) * sin(half_lon) ** 2
    return 2 * EARTH_RADIUS_METERS * asin(min(1.0, sqrt(value)))


def select_along_route(
    candidates: tuple[SpatialCandidate, ...],
    *,
    limit: int,
    origin: Coordinate,
    first_leg_range_km: float | None = None,
) -> tuple[tuple[SpatialCandidate, ...], bool]:
    """Pick up to ``limit`` stations spread over the route, nearest to it in each band.

    A quarter of the limit is reserved for stations within the first usable range: with little
    fuel left, evenly spread bands alone could skip every station the vehicle can reach.
    The flag tells whether all of those first-leg stations were kept.
    """
    if len(candidates) <= limit:
        return candidates, True
    first_leg = (
        [] if first_leg_range_km is None else [
            candidate for candidate in candidates
            if great_circle_meters(origin, candidate) <= first_leg_range_km * 1_000
        ]
    )
    selected = _spread(first_leg, FIRST_LEG_BANDS)[: max(1, limit // 4)]
    kept = {candidate.station_id for candidate in selected}
    for candidate in _spread(candidates, ROUTE_BANDS):
        if len(selected) >= limit:
            break
        if candidate.station_id not in kept:
            kept.add(candidate.station_id)
            selected.append(candidate)
    selected.sort(key=lambda candidate: (candidate.route_fraction, candidate.station_id))
    complete = first_leg_range_km is not None and all(
        candidate.station_id in kept for candidate in first_leg
    )
    return tuple(selected), complete


def _spread(candidates, bands: int) -> list[SpatialCandidate]:
    """Order stations so that every prefix covers the bands as evenly as possible."""
    if not candidates:
        return []
    start = min(candidate.route_fraction for candidate in candidates)
    span = max(candidate.route_fraction for candidate in candidates) - start
    grouped: dict[int, list[SpatialCandidate]] = {}
    for candidate in candidates:
        position = (candidate.route_fraction - start) / span if span > 0 else 0.0
        grouped.setdefault(min(int(position * bands), bands - 1), []).append(candidate)
    ordered: list[tuple[int, int, SpatialCandidate]] = []
    for band, members in grouped.items():
        members.sort(key=lambda item: (
            item.straight_line_distance_to_route_meters, item.station_id,
        ))
        ordered.extend((rank, band, member) for rank, member in enumerate(members))
    ordered.sort(key=lambda item: item[:2])
    return [member for _, _, member in ordered]
