#!/usr/bin/env python3
"""Measure how fast the router answers the matrices of a CNG or LPG plan.

Run it on the server while nobody else plans a trip:

    docker compose exec -T api python - < scripts/bench-routing.py

It only asks for routes and costs between points derived from one trip, so it needs no
credentials and no station data. Add ``- --help`` after ``python`` for the options.
"""

import argparse
import asyncio
import statistics
import time

import httpx

from compass.candidates.geometry import decode_polyline6

MILAN, ROME = (45.4642, 9.1900), (41.9028, 12.4964)
STATIONS = 200
OPTIONS = {
    "costing": "auto",
    "costing_options": {"auto": {"speed_types": ["constrained", "freeflow"]}},
    "units": "kilometers",
    "verbose": False,
    "shape_format": "no_shape",
}


def location(point: tuple[float, float]) -> dict[str, float]:
    return {"lat": point[0], "lon": point[1]}


class Router:
    def __init__(self, url: str, client: httpx.AsyncClient) -> None:
        self._url, self._client = url.rstrip("/"), client

    async def ask(self, path: str, body: dict) -> dict:
        response = await self._client.post(self._url + path, json=body)
        if response.status_code != 200:
            raise SystemExit(f"error: {path} returned HTTP {response.status_code}")
        return response.json()

    async def matrix(self, sources: list[dict], targets: list[dict]) -> float:
        began = time.perf_counter()
        await self.ask("/sources_to_targets", {"sources": sources, "targets": targets, **OPTIONS})
        return time.perf_counter() - began


async def points_along_the_trip(router: Router) -> list[dict]:
    """Evenly spaced points up to about 10 km beside the route, always the same ones."""
    answer = await router.ask("/route", {
        "locations": [location(MILAN), location(ROME)], "costing": "auto",
        "directions_type": "none", "shape_format": "polyline6",
    })
    shape = decode_polyline6(answer["trip"]["legs"][0]["shape"], max_points=1_000_000)
    points = []
    for number in range(STATIONS):
        base = shape[(number + 1) * len(shape) // (STATIONS + 2)]
        offset = (number * 7 % 21 - 10) * 0.009
        points.append(location((base.latitude + offset, base.longitude + offset)))
    return points


async def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--url", default="http://valhalla:8002", help="router to measure")
    parser.add_argument("--batch", type=int, default=20, help="stations in each detour matrix")
    parser.add_argument("--parallel", type=int, nargs="+", default=[2, 6, 12, 20],
                        help="matrices requested at the same time")
    arguments = parser.parse_args(argv)
    async with httpx.AsyncClient(timeout=120, limits=httpx.Limits(max_connections=None)) as client:
        router = Router(arguments.url, client)
        points = await points_along_the_trip(router)
        origin, destination = [location(MILAN)], [location(ROME)]
        print("One matrix at a time (median of 3)")
        for sources, targets in (
            (origin, points[::10]), (points[::10], destination),
            (points[:100:5], points[100::5]), (points[:80:2], points[100:180:2]),
        ):
            seconds = [await router.matrix(sources, targets) for _ in range(3)]
            print(f"  {len(sources):3} x {len(targets):<3} {statistics.median(seconds):6.2f} s")
        print(f"All the detours of one plan: {STATIONS} stations, {arguments.batch} per matrix")
        batches = [points[start::STATIONS // arguments.batch]
                   for start in range(STATIONS // arguments.batch)]
        for parallel in arguments.parallel:
            slots = asyncio.Semaphore(parallel)

            async def bounded(
                sources: list[dict], targets: list[dict], slots: asyncio.Semaphore = slots
            ) -> float:
                async with slots:
                    return await router.matrix(sources, targets)

            began = time.perf_counter()
            seconds = await asyncio.gather(
                *(bounded(origin, batch) for batch in batches),
                *(bounded(batch, destination) for batch in batches),
            )
            print(f"  {parallel:3} at a time {time.perf_counter() - began:6.2f} s, "
                  f"slowest matrix {max(seconds):.2f} s", flush=True)


if __name__ == "__main__":
    asyncio.run(main())
