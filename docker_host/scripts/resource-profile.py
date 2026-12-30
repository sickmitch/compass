#!/usr/bin/env python3
"""Print .env limits that let the interactive services use this whole host.

CPU limits are ceilings that services share, so together they may exceed the host. Memory is
divided, after setting aside one heavy build. Review the values, then add them to the private .env.
"""

import argparse
import math
import os

GIB = 1024**3
# Memory of the operating system and of the small services: ETL, scheduler, watchdog, Valkey.
RESERVED_GIB = 3
MINIMUM_GIB = {"api": 1.5, "routing": 4, "database": 4}
SHARE = {"api": 0.2, "routing": 0.6, "database": 0.2}
# Memory of one routing worker after many plans, and of the map pages that all workers share.
ROUTING_WORKER_GIB = 0.3
ROUTING_MAP_GIB = 1.5


def profile(cpus: int, memory_gib: float, build_gib: float, replicas: int = 1) -> dict[str, str]:
    spare = memory_gib - RESERVED_GIB - build_gib
    if spare < sum(MINIMUM_GIB.values()):
        raise ValueError(
            f"{memory_gib:.0f} GiB cannot hold the default services and a {build_gib:g} GiB build; "
            "lower the build memory with --build-gib"
        )
    extra = spare - sum(MINIMUM_GIB.values())
    api, routing, database = (
        math.floor((MINIMUM_GIB[name] + extra * SHARE[name]) * 1024)
        for name in ("api", "routing", "database")
    )
    # The limits apply to each container, so replicas split the share of their service.
    api, routing = api // replicas, routing // replicas
    if routing < MINIMUM_GIB["routing"] * 1024 or api < 512:
        raise ValueError(f"{memory_gib:.0f} GiB cannot hold {replicas} API and routing containers")
    api_cpus = max(1, round(cpus * 0.4 / replicas))
    routing_cpus = max(1, min(
        round(cpus * 0.75 / replicas),
        math.floor((routing / 1024 - ROUTING_MAP_GIB) / ROUTING_WORKER_GIB),
    ))
    return {
        "API_CPUS": str(api_cpus),
        "API_MEMORY": f"{api}m",
        # Each process may use about 80 threads for queries and signals.
        "API_PIDS_LIMIT": str(max(512, 128 * api_cpus)),
        "VALHALLA_RUNTIME_CPUS": str(routing_cpus),
        "VALHALLA_RUNTIME_MEMORY": f"{routing}m",
        "VALHALLA_RUNTIME_PIDS_LIMIT": str(max(128, 16 * routing_cpus)),
        "POSTGRES_CPUS": str(max(1, round(cpus * 0.4))),
        "POSTGRES_MEMORY": f"{database}m",
        "POSTGRES_SHARED_BUFFERS": f"{database // 4}MB",
        "POSTGRES_EFFECTIVE_CACHE_SIZE": f"{database * 3 // 4}MB",
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cpus", type=int, default=len(os.sched_getaffinity(0)))
    parser.add_argument("--memory-gib", type=float,
                        default=os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") / GIB)
    parser.add_argument("--build-gib", type=float, default=14,
                        help="memory limit of one map or offline build")
    parser.add_argument("--replicas", type=int, choices=(1, 2), default=1,
                        help="2 when the replicas profile is active")
    args = parser.parse_args()
    try:
        values = profile(args.cpus, args.memory_gib, args.build_gib, args.replicas)
    except ValueError as error:
        parser.error(str(error))
    print(f"# Host with {args.cpus} CPUs and {args.memory_gib:.0f} GiB")
    for name, value in values.items():
        print(f"{name}={value}")


if __name__ == "__main__":
    main()
