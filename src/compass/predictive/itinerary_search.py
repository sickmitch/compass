"""Bounded search for refuelling itineraries with several stops."""

import asyncio
from dataclasses import dataclass
from datetime import datetime, timedelta

from compass.candidates.selection import great_circle_meters
from compass.detours.domain import EligibleDetourCandidate
from compass.predictive.legs import (
    ItineraryPath,
    MatrixStats,
    cross_leg_cost,
    follows_waypoint_order,
    matrix_block,
    station_is_allowed,
)
from compass.predictive.limits import MAX_CNG_ITINERARY_STOPS
from compass.ranking.domain import CandidateEnrichment, RankingPolicy
from compass.routing.domain import Coordinate, MatrixCost, RoutingProvider, WaypointRoute

ARRIVAL_BUCKET_SECONDS = 15 * 60
# Routing snaps stations to the road, so a road can be slightly shorter than the great circle.
SNAPPING_TOLERANCE_METERS = 2_000


@dataclass(frozen=True, slots=True)
class ItinerarySearchLimits:
    labels: int = 20_000
    # None leaves the candidate limit as the only bound on matrix calls.
    matrix_calls: int | None = 40

    def __post_init__(self) -> None:
        if self.labels <= 0 or (self.matrix_calls is not None and self.matrix_calls <= 0):
            raise ValueError("itinerary search limits must be greater than zero")


@dataclass(frozen=True, slots=True)
class ItinerarySearchResult:
    path: ItineraryPath | None
    matrix_stats: MatrixStats
    labels_explored: int
    # False when a limit or a merged arrival may hide a plan: a missing path proves nothing.
    exhausted: bool


@dataclass(frozen=True, slots=True)
class _Label:
    elapsed_seconds: float
    path: tuple[int, ...]
    leg_costs: tuple[MatrixCost, ...]


class MatrixLimitReached(Exception):
    pass


class LegCosts:
    """Fetch road costs in blocks, only for the stations the search actually leaves from.

    Stations belong to groups, one per fuel, so that costs towards the reserve fuel are requested
    only when a search needs them. One station may appear once in each group: buying both fuels
    there is a zero-length leg from the earlier group to the later one.
    """

    def __init__(
        self,
        provider: RoutingProvider,
        candidates: tuple[EligibleDetourCandidate, ...],
        *,
        range_meters: float,
        costing: str,
        batch_size: int,
        departure_at: datetime,
        allow_highways: bool,
        waypoint_route: WaypointRoute | None,
        call_limit: int | None = None,
        refuelling_waypoints: frozenset[int] = frozenset(),
    ) -> None:
        self._provider = provider
        self._batch_size = batch_size
        self._range_meters = range_meters
        self._costing = costing
        self._departure_at = departure_at
        self._allow_highways = allow_highways
        self._waypoint_route = waypoint_route
        # A leg through one of these waypoints refuels on the way and may exceed the range.
        self._refuelling_waypoints = refuelling_waypoints
        self._points: list[Coordinate] = []
        self._blocks: list[list[list[int]]] = []
        self._block_of: dict[int, list[int]] = {}
        self._group_of: list[int] = []
        self._rows: dict[tuple[int, int], dict[int, MatrixCost]] = {}
        self.candidates: list[EligibleDetourCandidate] = []
        self.call_limit = call_limit
        self.stats = MatrixStats()
        self.add_group(candidates)

    def add_group(self, candidates: tuple[EligibleDetourCandidate, ...]) -> int:
        """Append stations and return their group; their indexes follow the existing ones."""
        group, first = len(self._blocks), len(self.candidates)
        self.candidates.extend(candidates)
        self._points.extend(
            Coordinate(item.station.latitude, item.station.longitude) for item in candidates
        )
        self._group_of.extend(group for _ in candidates)
        ordered = sorted(range(first, len(self.candidates)), key=lambda index: (
            self.candidates[index].itinerary_leg_index,
            -self.candidates[index].station_to_destination_distance_meters,
            self.candidates[index].station.station_id,
        ))
        self._blocks.append([
            ordered[start : start + self._batch_size]
            for start in range(0, len(ordered), self._batch_size)
        ])
        self._block_of.update({index: block for block in self._blocks[group] for index in block})
        return group

    async def leaving(self, source: int, group: int = 0) -> dict[int, MatrixCost]:
        """Onward stations of one group with their road cost, within the configured range."""
        if (source, group) not in self._rows:
            await self._load(self._block_of[source], group)
        return self._rows[source, group]

    def _may_follow(self, source: int, target: int) -> bool:
        first, second = self.candidates[source], self.candidates[target]
        if self._waypoint_route is not None and not follows_waypoint_order(first, second):
            return False
        return (
            second.station_to_destination_distance_meters
            < first.station_to_destination_distance_meters - 1.0
        )

    def _refuels_between(self, source_leg: int, target_leg: int) -> bool:
        return any(source_leg <= index < target_leg for index in self._refuelling_waypoints)

    async def _load(self, sources: list[int], group: int) -> None:
        rows: dict[int, dict[int, MatrixCost]] = {source: {} for source in sources}
        for targets in self._blocks[group]:
            wanted = set()
            for source in sources:
                for target in targets:
                    first, second = self.candidates[source], self.candidates[target]
                    if first.station.station_id == second.station.station_id:
                        if self._group_of[source] < group:
                            rows[source][target] = MatrixCost(0.0, 0.0)
                        continue
                    if not self._may_follow(source, target):
                        continue
                    if first.itinerary_leg_index != second.itinerary_leg_index:
                        assert self._waypoint_route is not None
                        cost = cross_leg_cost(first, second, self._waypoint_route)
                        if (
                            cost.distance_meters <= self._range_meters
                            or self._refuels_between(
                                first.itinerary_leg_index, second.itinerary_leg_index
                            )
                        ):
                            rows[source][target] = cost
                    elif great_circle_meters(
                        self._points[source], self._points[target]
                    ) <= self._range_meters + SNAPPING_TOLERANCE_METERS:
                        wanted.add((source, target))
            if not wanted:
                continue
            wanted_sources = {source for source, _ in wanted}
            wanted_targets = {target for _, target in wanted}
            block_sources = [source for source in sources if source in wanted_sources]
            block_targets = [target for target in targets if target in wanted_targets]
            if self.call_limit is not None and self.stats.calls >= self.call_limit:
                raise MatrixLimitReached
            costs, stats = await matrix_block(
                self._provider,
                tuple(self._points[source] for source in block_sources),
                tuple(self._points[target] for target in block_targets),
                costing=self._costing,
                departure_at=self._departure_at,
                allow_highways=self._allow_highways,
            )
            self.stats += stats
            for source, row in zip(block_sources, costs, strict=True):
                for target, cost in zip(block_targets, row, strict=True):
                    if (
                        cost is not None
                        and (source, target) in wanted
                        and cost.distance_meters <= self._range_meters
                    ):
                        rows[source][target] = cost
        for source, row in rows.items():
            self._rows[source, group] = dict(sorted(row.items()))


async def search_itinerary(
    provider: RoutingProvider,
    *,
    candidates: tuple[EligibleDetourCandidate, ...],
    first_eligible: tuple[EligibleDetourCandidate, ...],
    departure_at: datetime,
    full_usable_range_km: float,
    enrichments: dict[int, CandidateEnrichment],
    ranking_policy: RankingPolicy,
    include_closed: bool,
    dwell_seconds_per_refueling_stop: int,
    costing: str,
    batch_size: int,
    allow_highways: bool,
    waypoint_route: WaypointRoute | None,
    limits: ItinerarySearchLimits,
    earliest_last_stop: bool = False,
    costs: LegCosts | None = None,
    waypoint_dwell_seconds: tuple[float, ...] = (),
) -> ItinerarySearchResult:
    """Find the plan with the fewest stops, then the shortest total duration.

    With ``earliest_last_stop`` the plan that reaches its last stop first wins instead: CNG and
    LPG have always compared itineraries this way.

    Labels advance one stop at a time. The tank is full after every stop, so two arrivals at a
    station differ only in time. Time matters only for opening hours: arrivals are merged per
    15 minutes when any hours are known, and entirely otherwise. A merged arrival could have found
    a later station open, so a failure is not proven once a station was refused as closed.

    ``costs`` shares road costs with a later search over a longer range. The candidates must be
    its first group. ``waypoint_dwell_seconds`` holds, for each leg between mandatory waypoints,
    the time already spent at the earlier ones.
    """
    range_meters = full_usable_range_km * 1_000
    index_of = {item.station.station_id: index for index, item in enumerate(candidates)}
    costs = costs or LegCosts(
        provider,
        candidates,
        range_meters=range_meters,
        costing=costing,
        batch_size=batch_size,
        departure_at=departure_at,
        allow_highways=allow_highways,
        waypoint_route=waypoint_route,
        call_limit=limits.matrix_calls,
    )
    hours_matter = not include_closed and any(
        (enrichment := enrichments.get(item.station.station_id)) is not None
        and enrichment.opening_hours is not None
        for item in candidates
    )
    allowed: dict[tuple[int, datetime], bool] = {}

    def is_allowed(index: int, elapsed_seconds: float) -> bool:
        if not hours_matter:
            return True
        # Opening hours have minute resolution.
        arrival = (departure_at + timedelta(seconds=elapsed_seconds)).replace(
            second=0, microsecond=0
        )
        key = (index, arrival)
        if key not in allowed:
            allowed[key] = station_is_allowed(
                candidates[index].station, arrival, enrichments, ranking_policy,
                include_closed=include_closed,
            )
        return allowed[key]

    def waypoint_dwell(index: int) -> float:
        if not waypoint_dwell_seconds:
            return 0.0
        return waypoint_dwell_seconds[candidates[index].itinerary_leg_index]

    def state(index: int, elapsed_seconds: float) -> tuple[int, int]:
        return index, int(elapsed_seconds // ARRIVAL_BUCKET_SECONDS) if hours_matter else 0

    frontier: dict[tuple[int, int], _Label] = {}
    for item in first_eligible:
        index = index_of[item.station.station_id]
        cost = MatrixCost(
            item.distance_from_previous_waypoint_meters,
            item.duration_from_previous_waypoint_seconds,
        )
        elapsed = cost.duration_seconds + waypoint_dwell(index)
        frontier[state(index, elapsed)] = _Label(elapsed, (index,), (cost,))
    seen = set(frontier)
    explored = 0
    arrivals_merged = station_refused = False

    def result(path: ItineraryPath | None, *, exhausted: bool) -> ItinerarySearchResult:
        return ItinerarySearchResult(path, costs.stats, explored, exhausted)

    for stop_count in range(1, MAX_CNG_ITINERARY_STOPS + 1):
        explored += len(frontier)
        arrivals = [
            (
                label.elapsed_seconds + (
                    0.0 if earliest_last_stop else (
                        last.station_to_destination_duration_seconds
                        - waypoint_dwell(label.path[-1])
                    )
                ),
                label,
            )
            for label in frontier.values()
            for last in (candidates[label.path[-1]],)
            if last.station_to_destination_distance_meters <= range_meters
        ]
        if arrivals:
            _, best = min(arrivals, key=lambda item: item[0])
            last = candidates[best.path[-1]]
            return result(
                ItineraryPath(
                    best.path,
                    best.leg_costs,
                    MatrixCost(
                        last.station_to_destination_distance_meters,
                        last.station_to_destination_duration_seconds,
                    ),
                    explored,
                ),
                exhausted=True,
            )
        if stop_count == MAX_CNG_ITINERARY_STOPS or not frontier:
            break
        following: dict[tuple[int, int], _Label] = {}
        for label in sorted(frontier.values(), key=lambda item: item.elapsed_seconds):
            # Let the server answer other requests during a long search.
            await asyncio.sleep(0)
            try:
                onward = await costs.leaving(label.path[-1])
            except MatrixLimitReached:
                return result(None, exhausted=False)
            for target, cost in onward.items():
                if cost.distance_meters > range_meters:
                    continue
                elapsed = (
                    label.elapsed_seconds + dwell_seconds_per_refueling_stop
                    + cost.duration_seconds
                    + (waypoint_dwell(target) - waypoint_dwell(label.path[-1]))
                )
                key = state(target, elapsed)
                known = following.get(key)
                if not is_allowed(target, elapsed):
                    station_refused = True
                    continue
                if key in seen or known is not None:
                    arrivals_merged = True
                    if key in seen or known.elapsed_seconds <= elapsed:
                        continue
                following.pop(key, None)  # Ties are resolved in discovery order.
                following[key] = _Label(elapsed, (*label.path, target), (*label.leg_costs, cost))
            if explored + len(following) > limits.labels:
                return result(None, exhausted=False)
        seen.update(following)
        frontier = following
    return result(None, exhausted=not frontier and not (arrivals_merged and station_refused))
