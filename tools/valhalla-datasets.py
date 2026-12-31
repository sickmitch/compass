#!/usr/bin/env python3
"""Manage immutable graph generations inside one persistent Valhalla volume."""

from __future__ import annotations

import argparse
import fcntl
import hashlib
import http.client
import importlib.util
import json
import math
import os
import re
import shutil
import subprocess
import tarfile
import threading
import urllib.request
from contextlib import closing, contextmanager, suppress
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import ClassVar

ROOT = Path("/custom_files")
MANIFEST = "compass-datasets.json"
READY = "compass-ready.json"
LEASE = ".compass-reader.lock"
SHARED_FILES = ("valhalla.json", "valhalla_tiles.tar")


def generation_path(generation: str) -> Path:
    if generation == "legacy":
        return ROOT
    if not re.fullmatch(r"map-[A-Za-z0-9-]{1,80}", generation):
        raise ValueError("Invalid graph generation")
    path = ROOT / "datasets" / generation
    if path.is_symlink() or (ROOT / "datasets").is_symlink():
        raise ValueError("Graph directories must not be symlinks")
    return path


def empty_state() -> dict:
    return {"schema_version": 1, "active": None, "previous": None}


def read_state() -> dict:
    path = ROOT / MANIFEST
    if not path.exists():
        return empty_state()
    state = json.loads(path.read_text())
    if state.get("schema_version") != 1:
        raise ValueError("Unsupported graph manifest")
    for snapshot in (state, state.get("pending", {})):
        for key in ("active", "previous"):
            if snapshot.get(key) is not None:
                generation_path(snapshot[key])
    return state


def write_json(path: Path, data: dict) -> None:
    temporary = path.with_name(path.name + ".tmp")
    with temporary.open("w") as stream:
        json.dump(data, stream, sort_keys=True)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())
    temporary.replace(path)
    descriptor = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


@contextmanager
def lock(name: str):
    ROOT.mkdir(parents=True, exist_ok=True)
    with (ROOT / name).open("a") as stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise RuntimeError("Another dataset operation is running") from error
        yield


def runtime_policy():
    # Reuse the existing nominal-routing configuration policy.
    source = Path(__file__).with_name("configure-valhalla-runtime.py")
    spec = importlib.util.spec_from_file_location("compass_runtime_config", source)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def configure(path: Path) -> None:
    runtime_policy().enable_hard_exclusions(path)


def validate_graph(generation: str, *, full: bool = False) -> Path:
    folder = generation_path(generation)
    config_path = folder / "valhalla.json"
    archive = folder / "valhalla_tiles.tar"
    if config_path.is_symlink() or archive.is_symlink():
        raise ValueError("Graph config and archive must not be symlinks")
    config = json.loads(config_path.read_text())
    if config.get("mjolnir", {}).get("tile_extract") != str(archive):
        raise ValueError("Graph configuration points outside its generation")
    if archive.stat().st_size == 0:
        raise ValueError("Empty graph archive")
    if full:
        with tarfile.open(archive, "r:") as tiles:
            has_tiles = False
            for member in tiles:
                has_tiles |= member.isfile() and member.name.endswith(".gph") and member.size > 0
            if not has_tiles:
                raise ValueError("No routing tiles in graph archive")
    else:
        ready = json.loads((folder / READY).read_text())
        stat = archive.stat()
        if ready != {"archive_bytes": stat.st_size, "archive_mtime_ns": stat.st_mtime_ns}:
            raise ValueError("Graph archive changed since preparation")
    return config_path


def mark_ready(generation: str) -> None:
    config = validate_graph(generation, full=True)
    configure(config)
    for file in (config, config.parent / "valhalla_tiles.tar"):
        with file.open("rb") as stream:
            os.fsync(stream.fileno())
    (config.parent / LEASE).touch(exist_ok=True)
    stat = (config.parent / "valhalla_tiles.tar").stat()
    write_json(config.parent / READY,
               {"archive_bytes": stat.st_size, "archive_mtime_ns": stat.st_mtime_ns})


def recover(*, require_active: bool = False) -> dict:
    with lock(".dataset-state.lock"):
        state = read_state()
        if "pending" in state:
            # A normal redeploy after interrupted activation uses the last confirmed graph.
            state = state["pending"]
            write_json(ROOT / MANIFEST, state)
        if (state["active"] is None and not (ROOT / MANIFEST).exists()
                and (ROOT / "valhalla.json").exists()):
            # Adopt the operator's current volume in place; no copy or rebuild.
            mark_ready("legacy")
            state["active"] = "legacy"
            write_json(ROOT / MANIFEST, state)
        if state["active"] is not None:
            validate_graph(state["active"])
        elif require_active:
            raise RuntimeError("No prepared graph; run the scheduler map job first")
        return state


def build(generation: str) -> None:
    if generation == "legacy":
        raise ValueError("The adopted graph cannot be rebuilt in place")
    with lock(".dataset-build.lock"):
        folder = generation_path(generation)
        folder.parent.mkdir(exist_ok=True)
        # Refuse even a partial existing generation: every build starts isolated.
        folder.mkdir(exist_ok=False)
        env = dict(os.environ, path_extension=f"datasets/{generation}",
                   serve_tiles="False", force_rebuild="False", build_tar="True")
        try:
            subprocess.run(
                ["python3", "/opt/compass/build-valhalla-graph.py", str(folder)],
                env=env, check=True,
            )
        finally:
            cached_input = folder / "italy.osm.pbf"
            if cached_input.is_symlink():
                cached_input.unlink()
        mark_ready(generation)


def import_graph(generation: str, source: Path = Path("/legacy")) -> None:
    """Copy a read-only legacy volume; never publish an unprobed graph."""
    if generation == "legacy" or source.samefile(ROOT):
        raise ValueError("Import requires a separate source and a new generation")
    with lock(".dataset-build.lock"), lock(".dataset-state.lock"):
        state = read_state()
        if state["active"] is not None or "pending" in state:
            raise RuntimeError("Destination store is already initialized")
        selected = "legacy"
        if (source / MANIFEST).exists():
            source_state = json.loads((source / MANIFEST).read_text())
            if source_state.get("schema_version") != 1:
                raise ValueError("Unsupported source manifest")
            source_state = source_state.get("pending", source_state)
            selected = source_state.get("active")
            if selected != "legacy" and (
                not isinstance(selected, str)
                or not re.fullmatch(r"map-[A-Za-z0-9-]{1,80}", selected)
            ):
                raise ValueError("No valid confirmed source graph")
        origin = source if selected == "legacy" else source / "datasets" / selected
        if origin.is_symlink() or (source / "datasets").is_symlink():
            raise ValueError("Source graph must not contain symlinks")
        config = json.loads((origin / "valhalla.json").read_text())
        old_prefix = "/custom_files" + (f"/datasets/{selected}" if selected != "legacy" else "")
        if config.get("mjolnir", {}).get("tile_extract") != old_prefix + "/valhalla_tiles.tar":
            raise ValueError("Source config points outside the selected graph")
        folder = generation_path(generation)
        folder.parent.mkdir(exist_ok=True)
        folder.mkdir(exist_ok=False)
        ignored = {MANIFEST, READY, LEASE, "datasets"}
        for item in origin.iterdir():
            if (item.name in ignored or item.name.startswith(".dataset-")
                    or item.name.endswith(".pbf")):
                continue
            if (item.is_symlink()
                    or (item.is_dir() and any(p.is_symlink() for p in item.rglob("*")))):
                raise ValueError("Source graph must not contain symlinks")
            if item.is_dir():
                shutil.copytree(item, folder / item.name)
            else:
                shutil.copy2(item, folder / item.name)

        def relocate(value):
            if isinstance(value, dict):
                return {key: relocate(child) for key, child in value.items()}
            if isinstance(value, list):
                return [relocate(child) for child in value]
            if isinstance(value, str) and value.startswith(old_prefix + "/"):
                return str(folder) + value[len(old_prefix):]
            return value

        write_json(folder / "valhalla.json", relocate(config))
        mark_ready(generation)


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def worker_graph(node: str) -> int | None:
    """The time of the graph that a router serves, 0 if unknown, None if it is not running."""
    with closing(http.client.HTTPConnection(node, timeout=3)) as connection:
        try:
            connection.connect()  # Notice soon a computer that is switched off.
            connection.sock.settimeout(20)  # The answer waits behind running calculations.
            connection.request("GET", "/status")
            return int(json.loads(connection.getresponse().read(65536))["tileset_last_modified"])
        except TimeoutError:
            return 0 if connection.sock else None
        except (OSError, http.client.HTTPException):
            return None
        except (ValueError, KeyError, TypeError):
            return 0


class GraphShare(BaseHTTPRequestHandler):
    """Read-only access to the confirmed graph, for the private link between hosts."""

    manifests: ClassVar[dict[str, dict]] = {}
    hashing: ClassVar[threading.Lock] = threading.Lock()
    timeout = 60

    def confirmed(self) -> str:
        state = read_state()
        generation = state.get("pending", state)["active"]
        if generation is None or generation == "legacy":
            raise LookupError("No shareable graph: run the scheduler map job first")
        return generation

    def manifest(self) -> dict:
        generation = self.confirmed()
        with self.hashing:  # Hashing gigabytes once per generation is enough.
            if generation not in self.manifests:
                folder = generation_path(generation)
                files = {name: {"bytes": (folder / name).stat().st_size,
                                "mtime_ns": (folder / name).stat().st_mtime_ns,
                                "sha256": digest(folder / name)} for name in SHARED_FILES}
                self.manifests.clear()
                self.manifests[generation] = {"generation": generation, "files": files}
            return self.manifests[generation]

    def do_GET(self) -> None:
        try:
            if self.path == "/health":
                self.answer(b"ok")
            elif self.path == "/active":
                self.answer(json.dumps(self.manifest()).encode())
            elif self.path == "/workers":
                self.check_workers()
            else:
                generation, _, name = self.path.removeprefix("/").partition("/")
                if name not in SHARED_FILES or generation != self.confirmed():
                    raise LookupError
                with (generation_path(generation) / name).open("rb") as stream:
                    self.send_response(200)
                    self.send_header("Content-Length", str(os.fstat(stream.fileno()).st_size))
                    self.end_headers()
                    shutil.copyfileobj(stream, self.wfile, 1024**2)
        except (LookupError, OSError, ValueError) as error:
            print(f"Request refused: {type(error).__name__}", flush=True)
            with suppress(OSError):
                self.send_error(404)

    def check_workers(self) -> None:
        """Answer 200 unless a listed router serves a graph other than the confirmed one."""
        listed = os.environ.get("VALHALLA_WORKERS", "").replace(",", " ").split()
        found = {worker_graph(worker.partition("*")[0]) for worker in listed}
        # Read the state after the wait, during which the map may have changed. Until a new graph is
        # confirmed, workers with the current one cover the restart of the routers of this host.
        archive = generation_path(self.confirmed()) / "valhalla_tiles.tar"
        same = found <= {None, int(archive.stat().st_mtime)}
        with suppress(OSError):  # The balancer may have stopped waiting.
            self.answer(b"same" if same else b"different", 200 if same else 503)

    def answer(self, body: bytes, status: int = 200) -> None:
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_args) -> None:
        pass


def share(port: int = 8003) -> None:
    # Every address of the container: only the gateway publishes it, on the private link.
    ThreadingHTTPServer(("0.0.0.0", port), GraphShare).serve_forever()  # nosec B104


def open_source(path: str):
    source = os.environ.get("GRAPH_SOURCE_URL", "").rstrip("/")
    if not re.fullmatch(r"https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?", source):
        raise ValueError("GRAPH_SOURCE_URL must be http://host:port of the graph share")
    # The first answer for a new graph waits until the other host has hashed it.
    return urllib.request.urlopen(f"{source}/{path}", timeout=600)  # nosec B310


def source_manifest() -> dict:
    with open_source("active") as response:
        manifest = json.loads(response.read(65536))
    if manifest["generation"] == "legacy" or set(manifest["files"]) != set(SHARED_FILES):
        raise ValueError("Unexpected graph manifest")
    generation_path(manifest["generation"])
    return manifest


def fetch(generation: str) -> None:
    """Copy one graph from another host. Nothing is usable until its checksums match."""
    with lock(".dataset-build.lock"):
        manifest = source_manifest()
        if manifest["generation"] != generation:
            raise RuntimeError("The other host has changed graph; try again")
        folder = generation_path(generation)
        if folder.exists():
            if (folder / READY).is_file():
                validate_graph(generation)
                return
            shutil.rmtree(folder)  # An interrupted copy: never activated, no readers.
        folder.mkdir(parents=True)
        try:
            for name, expected in manifest["files"].items():
                with open_source(f"{generation}/{name}") as response, \
                        (folder / name).open("wb") as stream:
                    shutil.copyfileobj(response, stream, 1024**2)
                if ((folder / name).stat().st_size != expected["bytes"]
                        or digest(folder / name) != expected["sha256"]):
                    raise ValueError(f"Checksum mismatch: {name}")
                if modified := expected.get("mtime_ns"):
                    # Valhalla reports this time, by which Compass recognizes a graph.
                    os.utime(folder / name, ns=(modified, modified))
            mark_ready(generation)
        except BaseException:
            shutil.rmtree(folder)
            raise


def activate(generation: str) -> dict:
    with lock(".dataset-state.lock"):
        state = read_state()
        if "pending" in state:
            raise RuntimeError("Unconfirmed activation; recover it before activating another graph")
        validate_graph(generation)
        if state["active"] == generation:
            raise ValueError("Graph is already active")
        state = {"schema_version": 1, "active": generation, "previous": state["active"],
                 "pending": state}
        write_json(ROOT / MANIFEST, state)
        return state


def finish(generation: str, *, abort: bool = False) -> dict:
    with lock(".dataset-state.lock"):
        state = read_state()
        if state["active"] != generation or "pending" not in state:
            raise RuntimeError("Activation no longer matches the requested generation")
        if abort:
            state = state["pending"]
        else:
            validate_graph(generation)
            state.pop("pending")
        write_json(ROOT / MANIFEST, state)
        return state


def discard(generation: str) -> None:
    with lock(".dataset-build.lock"), lock(".dataset-state.lock"):
        state = read_state()
        if generation == "legacy" or "pending" in state or generation in (
            state["active"], state["previous"],
        ):
            raise RuntimeError("Refusing to remove an active, previous or pending graph")
        path = generation_path(generation)
        if path.exists():
            remove_unused(path)


def remove_unused(path: Path) -> None:
    # Running routers retain a shared lock across exec, including candidate containers.
    # Unfinished builds have no reader lease and are protected by the build lock.
    if not (path / LEASE).exists():
        shutil.rmtree(path)
        return
    with (path / LEASE).open("rb") as stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return
        shutil.rmtree(path)


def prune() -> None:
    with lock(".dataset-build.lock"), lock(".dataset-state.lock"):
        state = read_state()
        if "pending" in state or state["active"] is None:
            raise RuntimeError("Cannot prune before activation has been confirmed")
        for path in (ROOT / "datasets").glob("map-*"):
            if path.name not in (state["active"], state["previous"]) and (path / READY).is_file():
                remove_unused(generation_path(path.name))
        # Never delete adopted root files or other Docker volumes automatically.


def available_cpus(quota: Path = Path("/sys/fs/cgroup/cpu.max")) -> int:
    """Whole CPUs this container may use: its quota, or every CPU it can run on."""
    usable = len(os.sched_getaffinity(0))
    try:
        limit, period = quota.read_text().split()
        if limit != "max":
            return max(1, min(usable, math.ceil(int(limit) / int(period))))
    except (OSError, ValueError):
        pass
    return usable


def serve(generation: str | None = None) -> None:
    generation = generation or read_state()["active"]
    if generation is None:
        raise RuntimeError("No active graph; run dataset preparation or the scheduler map job")
    with (generation_path(generation) / LEASE).open("rb") as lease:
        fcntl.flock(lease, fcntl.LOCK_SH | fcntl.LOCK_NB)
        config = validate_graph(generation)
        configured = os.environ.get("server_threads", "2")  # noqa: SIM112 (upstream image setting)
        threads = available_cpus() if configured == "auto" else int(configured)
        if threads < 1:
            raise ValueError("server_threads must be positive")
        os.set_inheritable(lease.fileno(), True)
        cache_bytes = int(os.environ.get("VALHALLA_RUNTIME_CACHE_BYTES", "67108864"))
        if cache_bytes < 16 * 1024**2:
            raise ValueError("Valhalla runtime cache must be at least 16 MiB")
        runtime = json.loads(config.read_text())
        runtime["mjolnir"].update(
            concurrency=threads, global_synchronized_cache=False, max_cache_size=cache_bytes,
        )
        # Matrices leave large buffers behind. Returning them nearly halves the memory of a worker.
        runtime.setdefault("thor", {})["clear_reserved_memory"] = True
        # Routes retry through destination-only roads. Without the same retry, a matrix finds no way
        # from places that have a route, such as some city centres.
        runtime["thor"].setdefault("costmatrix", {})["allow_second_pass"] = True
        os.environ.setdefault("MALLOC_MMAP_THRESHOLD_", str(4 * 1024**2))
        os.environ.setdefault("MALLOC_TRIM_THRESHOLD_", str(16 * 1024**2))
        # Generations prepared before the limit existed keep Valhalla's 400 km default.
        runtime_policy().raise_auto_matrix_limit(runtime)
        # Keep the generation immutable and configuration out of the service command line.
        with os.fdopen(os.memfd_create("valhalla-runtime"), "w+") as stream:
            json.dump(runtime, stream)
            stream.flush()
            os.set_inheritable(stream.fileno(), True)
            print(f"Serving graph generation {generation} with {threads} workers per stage "
                  f"and {cache_bytes} bytes of tile cache per reader", flush=True)
            os.execvp("valhalla_service",
                      ["valhalla_service", f"/proc/self/fd/{stream.fileno()}", str(threads)])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "recover", "build", "import", "serve",
                                          "status", "activate", "confirm", "abort", "discard",
                                          "prune", "share", "source", "fetch"])
    parser.add_argument("--generation")
    args = parser.parse_args()
    generation_actions = {"build", "import", "activate", "confirm", "abort", "discard", "fetch"}
    if args.action in generation_actions and not args.generation:
        parser.error("--generation is required; use the scheduler map job for automatic builds")
    result = None
    if args.action == "prepare":
        result = recover(require_active=True)
    elif args.action == "recover":
        result = recover()
    elif args.action == "status":
        result = read_state()
    elif args.action == "build":
        build(args.generation)
    elif args.action == "import":
        import_graph(args.generation)
    elif args.action == "serve":
        serve(args.generation)
    elif args.action == "activate":
        result = activate(args.generation)
    elif args.action in {"confirm", "abort"}:
        result = finish(args.generation, abort=args.action == "abort")
    elif args.action == "discard":
        discard(args.generation)
    elif args.action == "prune":
        prune()
    elif args.action == "share":
        share()
    elif args.action == "source":
        result = source_manifest()
    elif args.action == "fetch":
        fetch(args.generation)
    if result is not None:
        print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
