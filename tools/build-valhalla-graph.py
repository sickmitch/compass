#!/usr/bin/env python3
"""Run the pinned upstream graph builder against the shared Geofabrik snapshot."""

import os
import sys
from pathlib import Path

ENTRYPOINT = "/valhalla/scripts/docker-entrypoint.sh"
CACHED_PBF = "file:///osm-cache/latest/italy.osm.pbf"


def main(folder: Path) -> None:
    threads = int(os.environ["server_threads"])  # noqa: SIM112 (Valhalla image interface)
    if threads < 1:
        raise ValueError("Valhalla build threads must be positive")
    args = [ENTRYPOINT, "build_tiles"]
    if os.environ.get("tile_urls") != CACHED_PBF:  # noqa: SIM112 (Valhalla image interface)
        print(f"Building graph with {threads} threads using configured tile_urls", flush=True)
        os.execv(ENTRYPOINT, args)

    # The upstream image otherwise copies even file:// inputs to CUSTOM_FILES.
    # An inherited fd pins one immutable inode across the upstream build stages,
    # even if ETL advances latest and later removes that snapshot.
    with Path(CACHED_PBF.removeprefix("file://")).open("rb") as pbf:
        os.set_inheritable(pbf.fileno(), True)
        (folder / "italy.osm.pbf").symlink_to(f"/proc/self/fd/{pbf.fileno()}")
        print(f"Building graph with {threads} threads using {os.fstat(pbf.fileno()).st_size} "
              "bytes from the shared Geofabrik cache", flush=True)
        os.execv(ENTRYPOINT, args)


if __name__ == "__main__":
    main(Path(sys.argv[1]))
