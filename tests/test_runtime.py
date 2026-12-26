"""The API sizes itself from the limits of its container."""

import runpy
from pathlib import Path

import pytest

from compass.runtime import Resources, available_resources, capacity, command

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
    module = runpy.run_path("scripts/resource-profile.py")
    services = Path("compose.services.yaml").read_text() + "".join(
        path.read_text() for path in Path("config/env").iterdir()
    )
    for cpus, memory in ((28, 32), (64, 256)):
        values = module["profile"](cpus, memory, 14)
        assert all("${" + name + ":-" in services for name in values)
        used = sum(int(value[:-1]) for name, value in values.items() if name.endswith("_MEMORY"))
        assert used <= (memory - 14 - 3) * 1024
        assert int(values["VALHALLA_RUNTIME_CPUS"]) == cpus * 3 // 4
    with pytest.raises(ValueError, match="build-gib"):
        module["profile"](8, 16, 14)
