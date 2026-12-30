import fcntl
import importlib.util
import io
import json
import os
import subprocess
import sys
import tarfile
import threading
from http.server import BaseHTTPRequestHandler
from pathlib import Path

import pytest


@pytest.fixture
def datasets(tmp_path, monkeypatch):
    spec = importlib.util.spec_from_file_location(
        "datasets", "docker_host/tools/valhalla-datasets.py"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    monkeypatch.setattr(module, "ROOT", tmp_path)
    return module


def make_graph(module, generation="legacy", *, ready=True):
    folder = module.generation_path(generation)
    folder.mkdir(parents=True, exist_ok=True)
    with tarfile.open(folder / "valhalla_tiles.tar", "w") as archive:
        tile = tarfile.TarInfo("2/000/000.gph")
        tile.size = 4
        archive.addfile(tile, io.BytesIO(b"tile"))
    (folder / "valhalla.json").write_text(json.dumps({
        "mjolnir": {"tile_extract": str(folder / "valhalla_tiles.tar")},
    }))
    if ready:
        module.mark_ready(generation)
    return folder


def test_legacy_adoption_is_idempotent_without_copying_tiles(datasets):
    folder = make_graph(datasets, ready=False)
    archive = folder / "valhalla_tiles.tar"
    before = archive.stat()
    state = datasets.recover(require_active=True)
    assert state == {"schema_version": 1, "active": "legacy", "previous": None}
    assert datasets.recover(require_active=True) == state
    assert archive.stat().st_ino == before.st_ino
    assert archive.stat().st_mtime_ns == before.st_mtime_ns
    assert json.loads((folder / "valhalla.json").read_text())["service_limits"][
        "allow_hard_exclusions"
    ] is True


def test_empty_store_never_builds_implicitly(datasets, monkeypatch):
    monkeypatch.setattr(datasets.subprocess, "run", lambda *a, **kw: pytest.fail("unexpected"))
    assert datasets.recover()["active"] is None
    with pytest.raises(RuntimeError, match="No prepared graph"):
        datasets.recover(require_active=True)
    with pytest.raises(RuntimeError, match="No active graph"):
        datasets.serve()


@pytest.mark.parametrize("generation", ["../bad", "map-../../bad", "/tmp/foo", "map-x/y", ""])
def test_generation_cannot_escape_store(datasets, generation):
    with pytest.raises(ValueError):
        datasets.generation_path(generation)


def test_reject_symlink_generation_and_archive(datasets, tmp_path):
    (tmp_path / "datasets").symlink_to(tmp_path, target_is_directory=True)
    with pytest.raises(ValueError):
        datasets.generation_path("map-one")
    (tmp_path / "datasets").unlink()
    folder = make_graph(datasets, "map-one")
    archive = folder / "valhalla_tiles.tar"
    archive.rename(folder / "real.tar")
    archive.symlink_to(folder / "real.tar")
    with pytest.raises(ValueError, match="symlinks"):
        datasets.validate_graph("map-one")


def test_builder_pins_cached_input_without_copy_even_after_unlink(tmp_path, monkeypatch):
    spec = importlib.util.spec_from_file_location(
        "build_graph", "docker_host/tools/build-valhalla-graph.py"
    )
    builder = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(builder)
    cache = tmp_path / "cache.osm.pbf"
    cache.write_bytes(b"immutable snapshot")
    folder = tmp_path / "generation"
    folder.mkdir()
    monkeypatch.setattr(builder, "CACHED_PBF", cache.as_uri())
    monkeypatch.setenv("tile_urls", cache.as_uri())
    monkeypatch.setenv("server_threads", "12")

    def native(executable, args):
        assert executable == args[0] == builder.ENTRYPOINT
        assert args[1] == "build_tiles"
        pinned = folder / "italy.osm.pbf"
        assert pinned.is_symlink()
        cache.unlink()
        child = subprocess.check_output(
            [sys.executable, "-c", "import sys; print(open(sys.argv[1]).read())", str(pinned)],
            pass_fds=(int(pinned.readlink().name),),
            text=True,
        )
        assert child.strip() == "immutable snapshot"

    monkeypatch.setattr(builder.os, "execv", native)
    builder.main(folder)


def test_build_is_isolated_and_preserves_active_graph(datasets, monkeypatch):
    old = make_graph(datasets)
    datasets.recover()
    before = (old / "valhalla_tiles.tar").read_bytes()
    calls = []

    def upstream(command, *, env, check):
        calls.append(command)
        assert env["path_extension"] == "datasets/map-new"
        assert env["serve_tiles"] == "False"
        assert env["build_tar"] == "True"
        assert check
        make_graph(datasets, "map-new", ready=False)

    monkeypatch.setattr(datasets.subprocess, "run", upstream)
    datasets.build("map-new")
    assert calls == [["python3", "/opt/compass/build-valhalla-graph.py",
                      str(datasets.generation_path("map-new"))]]
    assert datasets.read_state()["active"] == "legacy"
    assert (old / "valhalla_tiles.tar").read_bytes() == before
    datasets.validate_graph("map-new")
    with pytest.raises(FileExistsError):
        datasets.build("map-new")
    with pytest.raises(ValueError):
        datasets.build("legacy")


def test_failed_builder_never_marks_graph_ready(datasets, monkeypatch):
    def fail(*args, **kwargs):
        raise subprocess.CalledProcessError(1, args[0])
    monkeypatch.setattr(datasets.subprocess, "run", fail)
    with pytest.raises(subprocess.CalledProcessError):
        datasets.build("map-broken")
    assert not (datasets.generation_path("map-broken") / datasets.READY).exists()
    with pytest.raises(FileNotFoundError):
        datasets.activate("map-broken")


def test_builder_lock_rejects_concurrent_job(datasets, monkeypatch):
    with datasets.lock(".dataset-build.lock"), pytest.raises(RuntimeError, match="operation"):
        datasets.build("map-other")


def test_activation_confirmation_and_rollback_are_persistent(datasets):
    make_graph(datasets)
    datasets.recover()
    make_graph(datasets, "map-one")
    datasets.activate("map-one")
    assert datasets.read_state()["pending"]["active"] == "legacy"
    datasets.finish("map-one")
    assert datasets.recover() == {"schema_version": 1, "active": "map-one", "previous": "legacy"}
    datasets.activate("legacy")
    datasets.finish("legacy")
    assert datasets.read_state()["previous"] == "map-one"


def test_interrupted_activation_recovers_last_confirmed_graph(datasets):
    make_graph(datasets)
    state = datasets.recover()
    make_graph(datasets, "map-one")
    datasets.activate("map-one")
    with pytest.raises(RuntimeError, match="Unconfirmed"):
        datasets.activate("legacy")
    assert datasets.recover(require_active=True) == state


def test_failed_first_activation_can_retry_bootstrap(datasets):
    make_graph(datasets, "map-one")
    datasets.activate("map-one")
    assert datasets.finish("map-one", abort=True)["active"] is None
    make_graph(datasets, "map-two")
    datasets.activate("map-two")
    datasets.finish("map-two")
    assert datasets.recover(require_active=True)["active"] == "map-two"


def test_confirmation_cannot_commit_another_transaction(datasets):
    make_graph(datasets, "map-one")
    datasets.activate("map-one")
    with pytest.raises(RuntimeError, match="no longer matches"):
        datasets.finish("map-other")
    assert "pending" in datasets.read_state()


def test_archive_corruption_is_rejected(datasets):
    folder = make_graph(datasets, "map-one")
    (folder / "valhalla_tiles.tar").write_bytes(b"broken")
    with pytest.raises(ValueError, match="changed"):
        datasets.validate_graph("map-one")
    with pytest.raises(tarfile.ReadError):
        datasets.mark_ready("map-one")


def test_no_tiles_or_foreign_config_cannot_be_adopted(datasets):
    folder = make_graph(datasets)
    with tarfile.open(folder / "valhalla_tiles.tar", "w"):
        pass
    with pytest.raises(ValueError, match="No routing tiles"):
        datasets.recover()
    (folder / "valhalla.json").write_text('{"mjolnir":{"tile_extract":"/another/archive"}}')
    with pytest.raises(ValueError, match="outside"):
        datasets.recover()


def test_prune_retains_active_previous_legacy_and_live_reader(datasets):
    make_graph(datasets)
    datasets.recover()
    for name in ("map-live", "map-older", "map-one", "map-two"):
        make_graph(datasets, name)
        datasets.activate(name)
        datasets.finish(name)
    live = datasets.generation_path("map-live")
    with (live / datasets.LEASE).open("rb") as lease:
        fcntl.flock(lease, fcntl.LOCK_SH)
        datasets.prune()
        assert live.exists()
        datasets.discard("map-live")
        assert live.exists()
    datasets.prune()
    assert not live.exists()
    assert not datasets.generation_path("map-older").exists()
    assert datasets.generation_path("map-one").exists()
    assert datasets.generation_path("map-two").exists()
    assert (datasets.ROOT / "valhalla_tiles.tar").exists()
    for protected in ("legacy", "map-one", "map-two"):
        with pytest.raises(RuntimeError):
            datasets.discard(protected)


def test_pending_activation_blocks_pruning(datasets):
    make_graph(datasets, "map-one")
    datasets.activate("map-one")
    with pytest.raises(RuntimeError):
        datasets.prune()
    with pytest.raises(RuntimeError):
        datasets.discard("map-unused")


def test_serve_execs_native_service_with_resolved_immutable_config(datasets, monkeypatch):
    folder = make_graph(datasets, "map-one")
    datasets.activate("map-one")
    datasets.finish("map-one")
    calls = []
    original = (folder / "valhalla.json").read_bytes()

    def native(executable, args):
        assert executable == args[0] == "valhalla_service"
        assert args[2] == "3"
        calls.append(json.loads(Path(args[1]).read_text()))

    monkeypatch.setattr(datasets.os, "execvp", native)
    monkeypatch.setenv("server_threads", "3")
    monkeypatch.setenv("VALHALLA_RUNTIME_CACHE_BYTES", "268435456")
    for name in ("MALLOC_MMAP_THRESHOLD_", "MALLOC_TRIM_THRESHOLD_"):
        monkeypatch.setenv(name, "")  # Restored after the test.
        monkeypatch.delenv(name)
    datasets.serve()
    assert len(calls) == 1
    assert calls[0]["thor"]["clear_reserved_memory"] is True
    assert calls[0]["thor"]["costmatrix"]["allow_second_pass"] is True
    assert datasets.os.environ["MALLOC_MMAP_THRESHOLD_"] == "4194304"
    runtime = calls[0]["mjolnir"]
    assert runtime["concurrency"] == 3
    assert runtime["tile_extract"] == str(folder / "valhalla_tiles.tar")
    assert runtime["max_cache_size"] == 268435456
    assert runtime["global_synchronized_cache"] is False
    assert (folder / "valhalla.json").read_bytes() == original


def test_automatic_threads_follow_the_cpu_quota(datasets, monkeypatch, tmp_path):
    monkeypatch.setattr(datasets.os, "sched_getaffinity", lambda _pid: set(range(16)))
    quota = tmp_path / "cpu.max"
    for text, expected in (("600000 100000", 6), ("50000 100000", 1), ("250000 100000", 3),
                           ("max 100000", 16), ("9900000 100000", 16)):
        quota.write_text(text + "\n")
        assert datasets.available_cpus(quota) == expected
    assert datasets.available_cpus(tmp_path / "absent") == 16

    make_graph(datasets, "map-one")
    datasets.activate("map-one")
    datasets.finish("map-one")
    calls = []
    monkeypatch.setattr(datasets.os, "execvp", lambda _executable, args: calls.append(args[2]))
    monkeypatch.setattr(datasets, "available_cpus", lambda: 7)
    monkeypatch.setenv("server_threads", "auto")
    datasets.serve()
    assert calls == ["7"]


def test_serve_raises_auto_matrix_limit_of_previously_prepared_generation(
    datasets, monkeypatch
):
    # Generations prepared before the limit existed keep Valhalla's 400 km default,
    # which rejects the detour matrix of any longer fuel plan (e.g. Milano -> Roma).
    folder = make_graph(datasets, "map-one")
    config_path = folder / "valhalla.json"
    config = json.loads(config_path.read_text())
    config["service_limits"]["auto"] = {"max_matrix_distance": 400_000.0}
    config_path.write_text(json.dumps(config))
    original = config_path.read_bytes()
    datasets.activate("map-one")
    datasets.finish("map-one")
    calls = []
    monkeypatch.setattr(
        datasets.os, "execvp",
        lambda _executable, args: calls.append(json.loads(Path(args[1]).read_text())),
    )
    datasets.serve()
    assert calls[0]["service_limits"]["auto"]["max_matrix_distance"] == 2_000_000.0
    assert config_path.read_bytes() == original


def test_lease_survives_native_exec(datasets):
    # Exercise the real serve wrapper across exec, substituting a tiny process for Valhalla.
    folder = make_graph(datasets, "map-one")
    datasets.activate("map-one")
    datasets.finish("map-one")
    script = """
import importlib.util, os, sys
from http.server import BaseHTTPRequestHandler
from pathlib import Path
spec = importlib.util.spec_from_file_location('datasets', sys.argv[1])
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)
m.ROOT = Path(sys.argv[2])
def native(*args):
    os.execv(sys.executable, [sys.executable, '-c',
        'import sys; print("ready", flush=True); sys.stdin.read()'])
m.os.execvp = native
m.serve()
"""
    child = subprocess.Popen([sys.executable, "-c", script, datasets.__file__, str(datasets.ROOT)],
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    try:
        assert "Serving graph generation" in child.stdout.readline()
        assert child.stdout.readline().strip() == "ready"
        with (folder / datasets.LEASE).open("rb") as stream, pytest.raises(BlockingIOError):
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
    finally:
        child.communicate(timeout=5)


@pytest.mark.parametrize("source_generation", ["legacy", "map-old"])
def test_import_copies_confirmed_graph_and_relocates_paths(datasets, tmp_path, source_generation):
    source = tmp_path / "old-volume"
    source.mkdir()
    origin = source if source_generation == "legacy" else source / "datasets" / source_generation
    origin.mkdir(parents=True, exist_ok=True)
    with tarfile.open(origin / "valhalla_tiles.tar", "w") as archive:
        tile = tarfile.TarInfo("2/000/000.gph")
        tile.size = 4
        archive.addfile(tile, io.BytesIO(b"tile"))
    suffix = f"/datasets/{source_generation}" if source_generation != "legacy" else ""
    prefix = "/custom_files" + suffix
    config = {"mjolnir": {"tile_extract": prefix + "/valhalla_tiles.tar",
                          "admin": prefix + "/admins.sqlite"},
              "loki": {"logging": {"file_name": prefix + "/service.log"}}}
    (origin / "valhalla.json").write_text(json.dumps(config))
    (origin / "admins.sqlite").write_bytes(b"supporting database")
    (origin / "italy-latest.osm.pbf").write_bytes(b"large source not needed for serving")
    if source_generation != "legacy":
        (source / datasets.MANIFEST).write_text(json.dumps({
            "schema_version": 1, "active": "map-unconfirmed", "previous": source_generation,
            "pending": {"schema_version": 1, "active": source_generation, "previous": None},
        }))
    before = {str(p.relative_to(source)): p.read_bytes() for p in source.rglob("*") if p.is_file()}
    destination = tmp_path / "new-volume"
    destination.mkdir()
    datasets.ROOT = destination
    datasets.import_graph("map-imported", source)
    folder = datasets.generation_path("map-imported")
    imported = json.loads(datasets.validate_graph("map-imported").read_text())
    assert imported["mjolnir"]["admin"] == str(folder / "admins.sqlite")
    assert imported["loki"]["logging"]["file_name"] == str(folder / "service.log")
    assert (folder / "admins.sqlite").read_bytes() == b"supporting database"
    assert not (folder / "italy-latest.osm.pbf").exists()
    assert datasets.read_state()["active"] is None  # A candidate probe is still required.
    assert before == {str(p.relative_to(source)): p.read_bytes()
                      for p in source.rglob("*") if p.is_file()}
    datasets.activate("map-imported")
    datasets.finish("map-imported")
    with pytest.raises(RuntimeError, match="already initialized"):
        datasets.import_graph("map-another", source)


def test_import_rejects_same_store_and_invalid_source(datasets, tmp_path):
    with pytest.raises(ValueError, match="separate source"):
        datasets.import_graph("map-copy", tmp_path)
    source = tmp_path / "source"
    source.mkdir()
    (source / "valhalla.json").write_text('{"mjolnir":{"tile_extract":"/other/tiles.tar"}}')
    with pytest.raises(ValueError, match="outside"):
        datasets.import_graph("map-copy", source)
    assert not datasets.generation_path("map-copy").exists()
    assert datasets.read_state()["active"] is None


@pytest.fixture
def share(datasets, tmp_path, monkeypatch):
    """Another host that shares its confirmed graph, reached over real HTTP."""
    spec = importlib.util.spec_from_file_location(
        "other_host", "docker_host/tools/valhalla-datasets.py"
    )
    other = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(other)
    monkeypatch.setattr(other, "ROOT", tmp_path / "other")
    server = other.ThreadingHTTPServer(("127.0.0.1", 0), other.GraphShare)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setenv("GRAPH_SOURCE_URL", f"http://127.0.0.1:{server.server_port}")
    yield other
    server.shutdown()
    server.server_close()


def test_graph_is_copied_from_another_host_and_verified(datasets, share):
    with pytest.raises(OSError):  # Nothing to share yet.
        datasets.source_manifest()
    source = make_graph(share, "map-one")
    share.activate("map-one")
    with pytest.raises(OSError):  # Not confirmed yet.
        datasets.source_manifest()
    share.finish("map-one")
    # Both hosts mount the store at the same path, unlike the two directories of this test.
    (source / "valhalla.json").write_text(json.dumps({"mjolnir": {
        "tile_extract": str(datasets.generation_path("map-one") / "valhalla_tiles.tar")}}))

    assert datasets.source_manifest()["generation"] == "map-one"
    interrupted = datasets.generation_path("map-one")
    interrupted.mkdir(parents=True)
    (interrupted / "valhalla_tiles.tar").write_bytes(b"partial")
    datasets.fetch("map-one")
    datasets.fetch("map-one")
    assert (interrupted / "valhalla_tiles.tar").read_bytes() == (
        source / "valhalla_tiles.tar").read_bytes()
    # Valhalla reports this time, by which Compass recognizes a graph.
    assert (interrupted / "valhalla_tiles.tar").stat().st_mtime_ns == (
        source / "valhalla_tiles.tar").stat().st_mtime_ns
    assert datasets.read_state()["active"] is None  # Activation is a separate, probed step.


def test_workers_serve_only_with_the_confirmed_graph(datasets, share, monkeypatch):
    status = {}

    class Router(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(json.dumps(status).encode())

        def log_message(self, *_args):
            pass

    router = share.ThreadingHTTPServer(("127.0.0.1", 0), Router)
    threading.Thread(target=router.serve_forever, daemon=True).start()
    node = f"127.0.0.1:{router.server_port}"
    monkeypatch.setenv("VALHALLA_WORKERS", f"127.0.0.1:1*2, {node}*4")

    def serves():
        try:
            with datasets.open_source("workers") as response:
                return response.status == 200
        except OSError as error:
            return error.code

    for number, name in enumerate(("map-one", "map-two"), 1):
        archive = make_graph(share, name) / "valhalla_tiles.tar"
        os.utime(archive, (number * 1000, number * 1000))
        share.mark_ready(name)
    share.activate("map-one")
    share.finish("map-one")
    assert serves() == 503  # No usable answer.
    status["tileset_last_modified"] = 1000
    assert serves() is True
    share.activate("map-two")
    assert serves() is True  # Covers the restart of the routers of the first host.
    share.finish("map-two")
    assert serves() == 503
    status["tileset_last_modified"] = 2000
    assert serves() is True
    status["tileset_last_modified"] = 1000
    router.shutdown()
    router.server_close()
    assert serves() is True  # Like the first one, a stopped worker cannot answer with another map.


def test_damaged_copy_is_removed(datasets, share, monkeypatch):
    make_graph(share, "map-one")
    share.activate("map-one")
    share.finish("map-one")
    datasets.source_manifest()  # The other host remembers the checksums.
    archive = share.generation_path("map-one") / "valhalla_tiles.tar"
    archive.write_bytes(archive.read_bytes()[:-1] + b"x")
    with pytest.raises(ValueError, match="Checksum mismatch"):
        datasets.fetch("map-one")
    assert not datasets.generation_path("map-one").exists()
    monkeypatch.setenv("GRAPH_SOURCE_URL", "file:///etc")
    with pytest.raises(ValueError, match="GRAPH_SOURCE_URL"):
        datasets.fetch("map-one")


def test_share_serves_only_the_two_graph_files(datasets, share):
    make_graph(share, "map-one")
    share.activate("map-one")
    share.finish("map-one")
    (share.ROOT / "secret").write_text("private")
    for path in ("secret", "../secret", "map-one/../../secret", "map-one/compass-ready.json",
                 "map-two/valhalla.json", "", "map-one"):
        with pytest.raises(OSError, match="404"):
            datasets.open_source(path)
