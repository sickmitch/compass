"""Bounded search for trips that use gas first and a reserve fuel when gas runs out."""

import asyncio
import heapq
from bisect import bisect_right
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime, timedelta

from compass.detours.domain import EligibleDetourCandidate
from compass.predictive.itinerary_search import (
    ARRIVAL_BUCKET_SECONDS,
    LegCosts,
    MatrixLimitReached,
)
from compass.predictive.legs import station_is_allowed
from compass.predictive.limits import MAX_CNG_ITINERARY_STOPS
from compass.ranking.domain import CandidateEnrichment, RankingPolicy
from compass.routing.domain import MatrixCost, WaypointRoute

ORIGIN = -1
PRIMARY, RESERVE = 0, 1
# Absorbs floating point noise when a leg uses a tank exactly to its reserve.
TOLERANCE_METERS = 1e-6


@dataclass(frozen=True, slots=True)
class Tanks:
    """Metres that each tank can still cover above its reserve."""

    primary: float
    reserve: float

    def drive(self, meters: float) -> tuple["Tanks", float] | None:
        """Burn gas first, then the reserve fuel; also return the metres driven on the latter."""
        on_reserve = max(0.0, meters - self.primary)
        if on_reserve > self.reserve + TOLERANCE_METERS:
            return None
        return Tanks(
            max(0.0, self.primary - meters), max(0.0, self.reserve - on_reserve)
        ), on_reserve


class TripLegs:
    """Split the way between two points at the waypoints where the driver fills the reserve."""

    def __init__(
        self,
        waypoint_route: WaypointRoute | None,
        *,
        total: MatrixCost,
        refuel_waypoint_indexes: tuple[int, ...] = (),
    ) -> None:
        legs = waypoint_route.legs if waypoint_route is not None else ()
        if any(index >= len(legs) - 1 for index in refuel_waypoint_indexes):
            raise ValueError("a reserve fuel waypoint does not exist on this route")
        self.total = total
        self.refuels = tuple(sorted(refuel_waypoint_indexes))
        self._until = [0.0]
        for leg in legs:
            self._until.append(self._until[-1] + leg.distance_meters)

    def waypoint_dwell(self, dwell_seconds: float) -> tuple[float, ...]:
        """Time spent refuelling at waypoints before each leg of the route starts."""
        return tuple(
            dwell_seconds * sum(index < leg for index in self.refuels)
            for leg in range(max(1, len(self._until) - 1))
        )

    def segments(
        self,
        source: EligibleDetourCandidate | None,
        target: EligibleDetourCandidate | None,
        distance_meters: float,
    ) -> list[float]:
        """Distances between reserve-fuel fills; None stands for the origin or destination."""
        first = source.itinerary_leg_index if source is not None else 0
        last = target.itinerary_leg_index if target is not None else len(self._until) - 2
        result: list[float] = []
        covered = 0.0
        for index in self.refuels:
            if not first <= index < last:
                continue
            at_waypoint = self._until[index + 1]
            if source is not None:
                at_waypoint -= self._until[-1] - source.station_to_destination_distance_meters
            result.append(max(0.0, at_waypoint - covered))
            covered = at_waypoint
        result.append(max(0.0, distance_meters - covered))
        return result


@dataclass(frozen=True, slots=True)
class MixedSearchResult:
    # Indexes into the shared candidate list, in visiting order. None means no plan was found.
    path: tuple[int, ...] | None
    labels_explored: int
    # False when a limit or a merged arrival may hide a plan: a missing path proves nothing.
    exhausted: bool


@dataclass(frozen=True, slots=True)
class _Label:
    index: int
    path: tuple[int, ...]
    tanks: Tanks
    reserve_stops: int
    reserve_meters: float
    elapsed_seconds: float
    complete: bool = False


class _LabelLimitReached(Exception):
    pass


async def search_mixed_itinerary(
    costs: LegCosts,
    legs: TripLegs,
    *,
    start: Tanks,
    full: Tanks,
    enrichments: tuple[dict[int, CandidateEnrichment], dict[int, CandidateEnrichment]],
    load_reserve_stations: Callable[[], Awaitable[tuple[EligibleDetourCandidate, ...]]] | None,
    departure_at: datetime,
    ranking_policy: RankingPolicy,
    include_closed: bool,
    dwell_seconds_per_refueling_stop: float,
    label_limit: int,
) -> MixedSearchResult:
    """Find the plan with the fewest reserve stops, then the least reserve distance, then time.

    Reserve-fuel stations are loaded only after every plan with gas stops alone has failed.
    ``enrichments`` holds one mapping per fuel; the loader fills the second one.

    Arrival times matter only for opening hours. Each phase therefore merges all arrivals at a
    station first. It repeats the search with arrivals kept apart per 15 minutes only when it found
    nothing and a merged arrival could have found an open station.
    """
    search = _Search(
        costs, legs, start=start, full=full, enrichments=enrichments, departure_at=departure_at,
        ranking_policy=ranking_policy, include_closed=include_closed,
        dwell_seconds=dwell_seconds_per_refueling_stop, label_limit=label_limit,
    )
    exhausted = True
    try:
        for phase in (PRIMARY, RESERVE):
            if phase == RESERVE:
                if load_reserve_stations is None:
                    break
                costs.add_group(await load_reserve_stations())
            for by_arrival in (False, True):
                path, exhausted = await search.run(phase, by_arrival=by_arrival)
                if path is not None:
                    return MixedSearchResult(path, search.explored, True)
                if exhausted:
                    break
    except (MatrixLimitReached, _LabelLimitReached):
        exhausted = False
    return MixedSearchResult(None, search.explored, exhausted)


class _Search:
    def __init__(
        self,
        costs: LegCosts,
        legs: TripLegs,
        *,
        start: Tanks,
        full: Tanks,
        enrichments: tuple[dict[int, CandidateEnrichment], dict[int, CandidateEnrichment]],
        departure_at: datetime,
        ranking_policy: RankingPolicy,
        include_closed: bool,
        dwell_seconds: float,
        label_limit: int,
    ) -> None:
        self._costs = costs
        self._legs = legs
        self._start = start
        self._full = full
        self._enrichments = enrichments
        self._departure_at = departure_at
        self._ranking_policy = ranking_policy
        self._include_closed = include_closed
        self._dwell_seconds = dwell_seconds
        self._label_limit = label_limit
        self._waypoint_dwell = legs.waypoint_dwell(dwell_seconds)
        # Indexes below this one sell gas; the reserve fuel follows.
        self._reserve_from = len(costs.candidates)
        self._allowed: dict[tuple[int, datetime], bool] = {}
        self._onward: dict[tuple[int, int], list[tuple[int, MatrixCost]]] = {}
        self.explored = 0

    async def run(
        self, phase: int, *, by_arrival: bool
    ) -> tuple[tuple[int, ...] | None, bool]:
        """Return the best path, if any, and whether a missing one is proven.

        Reserve distances are compared in whole kilometres, otherwise a plan could add a stop to
        save a few metres. Labels leave a priority queue in the order of the plan preferences, so
        the first complete trip wins. A label is dropped when an earlier one reached the same
        station with at least as much of both fuels.
        """
        queue: list[tuple[int, int, float, int, _Label]] = []
        kept: dict[tuple[int, int], list[Tanks]] = {}
        pushed = 0
        merged = refused = capped = False

        def dominated(label: _Label) -> bool:
            return any(
                tanks.primary >= label.tanks.primary and tanks.reserve >= label.tanks.reserve
                for tanks in kept.get(key(label), ())
            )

        def key(label: _Label) -> tuple[int, int]:
            bucket = int(label.elapsed_seconds // ARRIVAL_BUCKET_SECONDS) if by_arrival else 0
            return label.index, bucket

        def push(label: _Label) -> None:
            nonlocal pushed
            pushed += 1
            heapq.heappush(queue, (
                label.reserve_stops, round(label.reserve_meters / 1_000), label.elapsed_seconds,
                pushed, label,
            ))

        push(_Label(ORIGIN, (), self._start, 0, 0.0, 0.0))
        while queue:
            *_, label = heapq.heappop(queue)
            if label.complete:
                return label.path, True
            if dominated(label):
                merged = True
                continue
            kept.setdefault(key(label), []).append(label.tanks)
            self.explored += 1
            if self.explored > self._label_limit:
                raise _LabelLimitReached
            # Let the server answer other requests during a long search.
            await asyncio.sleep(0)
            arrival = self._drive(label, None, self._cost_to_destination(label.index))
            if arrival is not None:
                push(arrival)
            if len(label.path) == MAX_CNG_ITINERARY_STOPS:
                capped = True
                continue
            for group in range(phase + 1):
                for target, cost in await self._stations_after(label, group):
                    reached = self._drive(label, target, cost)
                    if reached is None:
                        continue
                    if dominated(reached):
                        merged = True
                    elif self._is_allowed(target, reached.elapsed_seconds - self._dwell_seconds):
                        push(reached)
                    else:
                        refused = True
        return None, not capped and not (merged and refused)

    def _cost_to_destination(self, index: int) -> MatrixCost:
        if index == ORIGIN:
            return self._legs.total
        item = self._costs.candidates[index]
        return MatrixCost(
            item.station_to_destination_distance_meters,
            item.station_to_destination_duration_seconds,
        )

    async def _stations_after(self, label: _Label, group: int) -> list[tuple[int, MatrixCost]]:
        """Next stations of one fuel within the fuel on board."""
        source = (label.index, group)
        if source not in self._onward:
            if label.index == ORIGIN:
                members = (
                    range(self._reserve_from) if group == PRIMARY
                    else range(self._reserve_from, len(self._costs.candidates))
                )
                found = [
                    (target, MatrixCost(
                        item.distance_from_previous_waypoint_meters,
                        item.duration_from_previous_waypoint_seconds,
                    ))
                    for target in members
                    for item in (self._costs.candidates[target],)
                ]
            else:
                found = list((await self._costs.leaving(label.index, group)).items())
            self._onward[source] = sorted(found, key=lambda item: item[1].distance_meters)
        onward = self._onward[source]
        if self._legs.refuels:
            # A waypoint on the way may refill the reserve tank, so distance alone cannot exclude.
            return onward
        reach = label.tanks.primary + label.tanks.reserve + TOLERANCE_METERS
        return onward[: bisect_right(onward, reach, key=lambda item: item[1].distance_meters)]

    def _drive(self, label: _Label, target: int | None, cost: MatrixCost) -> _Label | None:
        """Reach a station and refuel, or reach the destination; None without enough fuel."""
        candidates = self._costs.candidates
        source = candidates[label.index] if label.index != ORIGIN else None
        station = candidates[target] if target is not None else None
        tanks, on_reserve = label.tanks, 0.0
        segments = self._legs.segments(source, station, cost.distance_meters)
        for position, meters in enumerate(segments):
            outcome = tanks.drive(meters)
            if outcome is None:
                return None
            tanks, used = outcome
            on_reserve += used
            if position < len(segments) - 1:
                tanks = Tanks(tanks.primary, self._full.reserve)
        elapsed = (
            label.elapsed_seconds + cost.duration_seconds
            + self._waypoint_dwell[station.itinerary_leg_index if station is not None else -1]
            - self._waypoint_dwell[source.itinerary_leg_index if source is not None else 0]
        )
        reserve_meters = label.reserve_meters + on_reserve
        if target is None:
            return _Label(
                ORIGIN, label.path, tanks, label.reserve_stops, reserve_meters, elapsed, True,
            )
        is_reserve = target >= self._reserve_from
        return _Label(
            target,
            (*label.path, target),
            Tanks(tanks.primary, self._full.reserve) if is_reserve
            else Tanks(self._full.primary, tanks.reserve),
            label.reserve_stops + is_reserve,
            reserve_meters,
            elapsed + self._dwell_seconds,
        )

    def _is_allowed(self, index: int, elapsed_seconds: float) -> bool:
        if self._include_closed:
            return True
        # Opening hours have minute resolution.
        arrival = (self._departure_at + timedelta(seconds=elapsed_seconds)).replace(
            second=0, microsecond=0
        )
        key = (index, arrival)
        if key not in self._allowed:
            self._allowed[key] = station_is_allowed(
                self._costs.candidates[index].station, arrival,
                self._enrichments[index >= self._reserve_from], self._ranking_policy,
                include_closed=False,
            )
        return self._allowed[key]
