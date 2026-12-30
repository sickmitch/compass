"""Run the routing benchmark against a fake router, without any network."""

import asyncio
import importlib.util
import json
from functools import partial

import httpx
import pytest

from compass.candidates.geometry import encode_polyline6
from compass.routing.domain import Coordinate


def test_benchmark_measures_the_matrices_of_a_plan(monkeypatch, capsys) -> None:
    spec = importlib.util.spec_from_file_location(
        "bench_routing", "docker_host/scripts/bench-routing.py"
    )
    bench = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(bench)
    shape = encode_polyline6(tuple(Coordinate(45 - i / 1000, 9 + i / 1000) for i in range(2000)))
    asked, running, most = [], 0, 0

    async def handler(request: httpx.Request) -> httpx.Response:
        nonlocal running, most
        body = json.loads(request.content)
        if request.url.path == "/route":
            return httpx.Response(200, json={"trip": {"legs": [{"shape": shape}]}})
        running += 1
        most = max(most, running)
        await asyncio.sleep(0)
        running -= 1
        asked.append((len(body["sources"]), len(body["targets"])))
        return httpx.Response(200, json={})

    client = partial(httpx.AsyncClient, transport=httpx.MockTransport(handler))
    monkeypatch.setattr(bench.httpx, "AsyncClient", client)
    asyncio.run(bench.main(["--parallel", "3"]))

    assert asked[:12] == [(1, 20)] * 3 + [(20, 1)] * 3 + [(20, 20)] * 3 + [(40, 40)] * 3
    assert sorted(asked[12:]) == [(1, 20)] * 10 + [(20, 1)] * 10
    assert most == 3
    assert "200 stations, 20 per matrix" in capsys.readouterr().out


def test_benchmark_stops_when_the_router_refuses(monkeypatch) -> None:
    spec = importlib.util.spec_from_file_location(
        "bench_routing", "docker_host/scripts/bench-routing.py"
    )
    bench = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(bench)
    transport = httpx.MockTransport(lambda _request: httpx.Response(503))
    monkeypatch.setattr(bench.httpx, "AsyncClient", partial(httpx.AsyncClient, transport=transport))
    with pytest.raises(SystemExit, match="HTTP 503"):
        asyncio.run(bench.main([]))
