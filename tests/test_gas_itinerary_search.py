"""CNG and LPG keep their itinerary choice while the multi-stop search stays bounded."""

import asyncio
import heapq
import random
from dataclasses import replace
from itertools import count

import pytest
from test_liquid_fuel_planning import (
    DEPARTURE,
    LineProvider,
    _candidate,
    _evaluate,
    _search,
    _stops,
)

from compass.fuels import FuelType
from compass.predictive.itinerary_search import ItinerarySearchLimits


def _every_sequence(candidates, provider, *, first_km, full_km):
    """Reference: the unbounded enumeration CNG and LPG used before this search."""
    serial, queue = count(), []
    for index, item in enumerate(candidates):
        if item.distance_from_previous_waypoint_meters <= first_km * 1_000:
            elapsed = item.duration_from_previous_waypoint_seconds
            heapq.heappush(queue, (1, elapsed, next(serial), (index,)))
    while queue:
        stops, elapsed, _, path = heapq.heappop(queue)
        last = candidates[path[-1]]
        if last.station_to_destination_distance_meters <= full_km * 1_000:
            return path
        for index, item in enumerate(candidates):
            cost = provider.cost(last.station, item.station)
            if cost.distance_meters <= full_km * 1_000 and (
                item.station_to_destination_distance_meters
                < last.station_to_destination_distance_meters - 1
            ):
                heapq.heappush(queue, (
                    stops + 1, elapsed + 600 + cost.duration_seconds, next(serial),
                    (*path, index),
                ))
    return None


def test_choice_matches_the_previous_enumeration():
    generator = random.Random(11)
    multi_stop = impossible = 0
    for _ in range(150):
        length = generator.uniform(150, 400)
        kms = [generator.uniform(5, length - 5) for _ in range(12)]
        candidates = [
            _candidate(i, km, length_km=length, extra_seconds=generator.uniform(0, 1_200))
            for i, km in enumerate(kms, 1)
        ]
        provider = LineProvider({
            (round(a.station.latitude, 6), round(b.station.latitude, 6)):
                generator.uniform(0, 900)
            for a in candidates for b in candidates
        })
        first, full = generator.uniform(30, 90), generator.uniform(50, 120)
        expected = _every_sequence(candidates, provider, first_km=first, full_km=full)
        result, _ = _search(candidates, first_km=first, full_km=full, provider=provider,
                            batch_size=5, earliest_last_stop=True)
        assert (result.path and result.path.candidate_indexes) == expected
        multi_stop += expected is not None and len(expected) > 1
        impossible += expected is None
    assert multi_stop > 50 and impossible > 10


def test_earliest_last_stop_ignores_the_final_leg():
    # Station 2 is reached first, but leaving it for the destination takes longer.
    candidates = [
        _candidate(1, 50, length_km=200), _candidate(2, 120, length_km=200, extra_seconds=900),
        _candidate(3, 125, length_km=200),
    ]
    options = {"first_km": 60, "full_km": 90}
    gas, _ = _search(candidates, **options, earliest_last_stop=True)
    liquid, _ = _search(candidates, **options)
    assert _stops(gas, candidates) == [1, 2]
    assert _stops(liquid, candidates) == [1, 3]


@pytest.mark.parametrize("fuel_type", [FuelType.CNG, FuelType.LPG])
def test_long_trip_through_many_stations_is_planned(monkeypatch, fuel_type):
    # 200 stations and seven stops: the previous enumeration would try billions of sequences.
    kms = tuple(2.4 * index for index in range(1, 201))
    result = _evaluate(monkeypatch, kms, remaining_km=80, full_km=105, fuel_type=fuel_type)
    assert result.suggestion_state == "suggested"
    assert len(result.itinerary.stops) == 7
    assert result.reachability.itinerary_search_labels < 1_000


@pytest.mark.parametrize("fuel_type", [FuelType.CNG, FuelType.LPG])
def test_reached_limit_uses_a_state_known_to_current_clients(monkeypatch, fuel_type):
    result = _evaluate(
        monkeypatch, (20, 90, 180, 270, 360, 450), remaining_km=60, fuel_type=fuel_type,
        limits=ItinerarySearchLimits(labels=2),
    )
    assert result.suggestion_state == "no_complete_itinerary"
    assert result.itinerary is None


def test_gas_search_is_not_stopped_by_the_liquid_matrix_limit(monkeypatch):
    result = _evaluate(
        monkeypatch, tuple(range(10, 500, 5)), remaining_km=60, fuel_type=FuelType.CNG,
        limits=ItinerarySearchLimits(matrix_calls=1),
    )
    assert result.suggestion_state == "suggested"
    assert result.reachability.pairwise_matrix_calls > 1


def test_road_slightly_shorter_than_the_great_circle_is_kept():
    # Snapping to the road can shorten a leg: 101 km in a straight line, 99 km by road.
    class Provider(LineProvider):
        def cost(self, source, target):
            cost = super().cost(source, target)
            return replace(cost, distance_meters=cost.distance_meters - 2_000)

    candidates = [_candidate(1, 50, length_km=240), _candidate(2, 151, length_km=240)]
    result, _ = _search(candidates, first_km=60, full_km=100, provider=Provider(),
                        earliest_last_stop=True)
    assert _stops(result, candidates) == [1, 2]


def test_other_requests_run_during_a_search():
    candidates = [_candidate(i, i * 2.4) for i in range(1, 201)]
    turns = 0

    async def scenario():
        nonlocal turns
        search = asyncio.create_task(_search_async(candidates))
        while not search.done():
            turns += 1
            await asyncio.sleep(0)
        return await search

    async def _search_async(items):
        from compass.predictive.itinerary_search import search_itinerary
        from compass.ranking.domain import RankingPolicy

        return await search_itinerary(
            LineProvider(), candidates=tuple(items), first_eligible=tuple(items[:20]),
            departure_at=DEPARTURE, full_usable_range_km=75, enrichments={},
            ranking_policy=RankingPolicy(), include_closed=False,
            dwell_seconds_per_refueling_stop=600, costing="auto", batch_size=40,
            allow_highways=True, waypoint_route=None, limits=ItinerarySearchLimits(),
            earliest_last_stop=True,
        )

    assert asyncio.run(scenario()).path is not None
    assert turns > 100
