"""The API sizes itself from the limits of its container."""

import os
import runpy
import signal
import sys
from pathlib import Path

import pytest

from compass.runtime import Resources, available_resources, capacity, command, serve

GIB = 1024**3


@pytest.mark.parametrize(("cpus", "memory", "workers", "pool"), [
    (3, 1.5 * GIB, 3, 13),  # Compose defaults
    (0.5, 1.5 * GIB, 1, 20),
    (2.5, 8 * GIB, 3, 13),
    (16, 2 * GIB, 5, 8),  # Memory allows fewer processes than the CPUs.
    (64, 256 * GIB, 64, 1),
    (1, 0.1 * GIB, 1, 20),
])
def test_capacity_follows_the_container(cpus, memory, workers, pool):
    size = capacity({"API_WORKERS": "0", "DATABASE_POOL_SIZE": ""}, Resources(cpus, int(memory)))
    assert (size.workers, size.database_pool_size) == (workers, pool)


def test_configured_values_win():
    configured = {"API_WORKERS": "2", "DATABASE_POOL_SIZE": "5", "API_LIMIT_CONCURRENCY": "50"}
    size = capacity(configured, Resources(16, 64 * GIB))
    assert (size.workers, size.database_pool_size) == (2, 5)
    assert capacity({"DATABASE_CONNECTIONS": "90"}, Resources(9, 64 * GIB)).database_pool_size == 10
    arguments = command(configured, size.workers)
    assert arguments[arguments.index("--workers") + 1] == "2"
    assert arguments[arguments.index("--limit-concurrency") + 1] == "50"
    assert "--no-proxy-headers" in arguments
    with pytest.raises(ValueError, match="API_WORKERS"):
        capacity({"API_WORKERS": "-1"}, Resources(1, GIB))


def test_container_limits_are_read_and_may_be_absent(tmp_path):
    host = available_resources(tmp_path)
    assert host.cpus >= 1 and host.memory_bytes > 0
    (tmp_path / "cpu.max").write_text("50000 100000\n")
    (tmp_path / "memory.max").write_text("104857600\n")
    assert available_resources(tmp_path) == Resources(0.5, 104857600)
    (tmp_path / "cpu.max").write_text("max 100000\n")
    (tmp_path / "memory.max").write_text("max\n")
    assert available_resources(tmp_path) == host


def test_resource_profile_uses_the_host_without_overcommitting_memory():
    module = runpy.run_path("docker_host/scripts/resource-profile.py")
    services = Path("docker_host/compose.services.yaml").read_text() + "".join(
        path.read_text() for path in Path("docker_host/config/env").iterdir()
    )
    # On the first host the memory of the routing workers is the limit, on the second the CPUs.
    for cpus, memory, routing in ((28, 32, 19), (64, 256, 48)):
        values = module["profile"](cpus, memory, 14)
        assert all("${" + name + ":-" in services for name in values)
        used = sum(int(value[:-1]) for name, value in values.items() if name.endswith("_MEMORY"))
        assert used <= (memory - 14 - 3) * 1024
        assert int(values["VALHALLA_RUNTIME_CPUS"]) == routing
    halved = module["profile"](64, 256, 14, 2)
    assert int(halved["VALHALLA_RUNTIME_CPUS"]) == 24
    with pytest.raises(ValueError, match="2 API and routing"):
        module["profile"](8, 32, 14, 2)
    with pytest.raises(ValueError, match="build-gib"):
        module["profile"](8, 16, 14)


def test_a_stopping_api_reports_it_before_it_stops(tmp_path, monkeypatch):
    # A stand-in for Uvicorn that records whether the marker exists when it is asked to stop.
    seen = tmp_path / "seen"
    child = (
        "import os, pathlib, signal, sys, time\n"
        "from compass.runtime import draining\n"
        "def stop(*_):\n"
        f"    pathlib.Path({str(seen)!r}).write_text(str(draining()))\n"
        "    sys.exit(7)\n"
        "signal.signal(signal.SIGTERM, stop)\n"
        "assert not draining()\n"
        "os.kill(os.getppid(), signal.SIGTERM)\n"
        "time.sleep(20)\n"
    )
    monkeypatch.setattr("compass.runtime.DRAIN_SECONDS", 0.2)
    previous = [signal.getsignal(number) for number in (signal.SIGTERM, signal.SIGINT)]
    try:
        assert serve([sys.executable, "-c", child], os.environ) == 7
        assert seen.read_text() == "True"
        assert serve([sys.executable, "-c", "raise SystemExit(3)"], os.environ) == 3
    finally:
        for number, handler in zip((signal.SIGTERM, signal.SIGINT), previous, strict=True):
            signal.signal(number, handler)


def test_liveness_fails_while_draining(tmp_path, monkeypatch):
    from fastapi.testclient import TestClient

    from compass.api.main import app

    marker = tmp_path / "draining"
    monkeypatch.setenv("COMPASS_DRAIN_FILE", str(marker))
    client = TestClient(app)
    assert client.get("/health/live").status_code == 200
    marker.touch()
    assert client.get("/health/live").status_code == 503
