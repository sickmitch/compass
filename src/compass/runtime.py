"""Start the API with as many processes as its container can use, and stop it without losses."""

import math
import os
import signal
import subprocess
import tempfile
import threading
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path

from compass.config import get_settings

CGROUP = Path("/sys/fs/cgroup")
# Measured on long plans with room for growth. Fewer processes start when memory is short.
WORKER_MEMORY_BYTES = 384 * 1024**2
MAX_POOL_SIZE = 20
# The balancer notices a node that is leaving within 3 seconds: see docker_host/config/balancer.
DRAIN_SECONDS = 4
DRAIN_VARIABLE = "COMPASS_DRAIN_FILE"


@dataclass(frozen=True)
class Resources:
    cpus: float
    memory_bytes: int


@dataclass(frozen=True)
class Capacity:
    workers: int
    database_pool_size: int


def available_resources(cgroup: Path = CGROUP) -> Resources:
    """The limits of this container, or the whole host when it has none."""
    cpus = float(len(os.sched_getaffinity(0)))
    memory = os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES")
    try:
        quota, period = (cgroup / "cpu.max").read_text().split()
        if quota != "max":
            cpus = min(cpus, int(quota) / int(period))
    except (OSError, ValueError):
        pass
    try:
        limit = (cgroup / "memory.max").read_text().strip()
        if limit != "max":
            memory = min(memory, int(limit))
    except (OSError, ValueError):
        pass
    return Resources(cpus, memory)


def capacity(environ: Mapping[str, str], resources: Resources) -> Capacity:
    """Configured values win; 0 or an absent value follows the resources."""

    def configured(name: str, default: int = 0) -> int:
        value = int(environ.get(name) or default)
        if value < 0:
            raise ValueError(f"{name} must not be negative")
        return value

    workers = configured("API_WORKERS") or max(
        1, min(math.ceil(resources.cpus), resources.memory_bytes // WORKER_MEMORY_BYTES)
    )
    connections = configured("DATABASE_CONNECTIONS", 40)
    pool = configured("DATABASE_POOL_SIZE") or max(1, min(MAX_POOL_SIZE, connections // workers))
    return Capacity(workers, pool)


def command(environ: Mapping[str, str], workers: int) -> list[str]:
    # Every address of the container. Compose decides what is published outside it.
    return [
        "uvicorn", "compass.api.main:app",
        "--host", "0.0.0.0", "--port", "8000",  # nosec B104
        "--workers", str(workers), "--no-proxy-headers", "--no-access-log", "--no-server-header",
        "--limit-concurrency", environ.get("API_LIMIT_CONCURRENCY") or "1000",
        "--timeout-keep-alive", "5",
    ]


def draining() -> bool:
    """Whether this container is about to stop and must not receive new requests."""
    marker = os.environ.get(DRAIN_VARIABLE)
    return bool(marker) and os.path.exists(marker)


def serve(arguments: Sequence[str], environ: Mapping[str, str]) -> int:
    """Run the API. When asked to stop, report unhealthy first, then finish what is running.

    Uvicorn keeps its port open until every process ends, so requests that arrive while it stops
    would wait for an answer that never comes.
    """
    stopping = threading.Event()
    for number in (signal.SIGTERM, signal.SIGINT):
        signal.signal(number, lambda *_: stopping.set())
    with tempfile.TemporaryDirectory() as directory:
        marker = Path(directory) / "draining"
        process = subprocess.Popen(arguments, env={**environ, DRAIN_VARIABLE: str(marker)})
        while process.poll() is None and not stopping.wait(0.5):
            pass
        if process.poll() is None:
            marker.touch()
            try:
                process.wait(DRAIN_SECONDS)
            except subprocess.TimeoutExpired:
                process.terminate()
        return process.wait()


def main() -> None:
    resources = available_resources()
    size = capacity(os.environ, resources)
    print(f"Starting {size.workers} API processes with {size.database_pool_size} database "
          f"connections each ({resources.cpus:g} CPUs, "
          f"{resources.memory_bytes // 1024**2} MiB available)", flush=True)
    get_settings()  # Stop here on a wrong setting: Uvicorn would restart its processes forever.
    arguments = command(os.environ, size.workers)
    raise SystemExit(serve(arguments, {
        **os.environ, "DATABASE_POOL_SIZE": str(size.database_pool_size),
    }))


if __name__ == "__main__":
    main()
