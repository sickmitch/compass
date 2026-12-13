import fcntl
import importlib.util
import subprocess
from datetime import datetime
from types import SimpleNamespace

import pytest

spec = importlib.util.spec_from_file_location("scheduled_update", "scripts/scheduled-update.py")
assert spec and spec.loader
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


@pytest.mark.parametrize("fails", [False, True])
def test_hourly_cng_uses_one_container_and_propagates_failure(monkeypatch, fails):
    calls = []

    def compose(*args, **kwargs):
        calls.append(args)
        if fails:
            raise subprocess.CalledProcessError(1, args)

    monkeypatch.setattr(module, "compose", compose)
    if fails:
        with pytest.raises(subprocess.CalledProcessError):
            module.update_cng()
    else:
        module.update_cng()
    assert calls == [("run", "--rm", "--no-deps", "etl", "cng")]


@pytest.mark.parametrize("import_fails", [False, True])
def test_enforcement_always_associates_all_even_after_download_failure(monkeypatch, import_fails):
    calls = []

    def compose(*args):
        calls.append(args)
        if args[-1] == "enforcement" and import_fails:
            raise subprocess.CalledProcessError(1, args)

    monkeypatch.setattr(module, "compose", compose)
    if import_fails:
        with pytest.raises(subprocess.CalledProcessError):
            module.update_enforcement()
    else:
        module.update_enforcement()
    assert calls == [
        ("run", "--rm", "--no-deps", "etl", "enforcement"),
        ("run", "--rm", "--no-deps", "etl", "enforcement-associate", "--all", "--limit", "500"),
    ]


@pytest.mark.parametrize("failed_job", [None, "map", "enforcement"])
def test_nightly_order_and_independent_success_markers(tmp_path, monkeypatch, failed_job):
    monkeypatch.setattr(module, "STATE", tmp_path)
    calls = []

    def action(name):
        calls.append(name)
        if name == failed_job:
            raise RuntimeError(name)

    monkeypatch.setattr(module, "update_map", lambda: action("map"))
    monkeypatch.setattr(module, "update_enforcement", lambda: action("enforcement"))
    if failed_job:
        with pytest.raises(RuntimeError, match=failed_job):
            module.execute("map")
    else:
        module.execute("map")
    assert calls == ["map", "enforcement"]
    for job in calls:
        assert (tmp_path / f"{job}.last-success").exists() == (job != failed_job)


@pytest.mark.parametrize("job", ["map", "enforcement"])
def test_map_and_enforcement_share_lock_but_cng_is_independent(tmp_path, monkeypatch, job):
    monkeypatch.setattr(module, "STATE", tmp_path)
    calls = []
    monkeypatch.setattr(module, "update_map", lambda: calls.append("map"))
    monkeypatch.setattr(module, "update_enforcement", lambda: calls.append("enforcement"))
    monkeypatch.setattr(module, "update_cng", lambda: calls.append("cng"))
    with (tmp_path / "routing-maintenance.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        module.execute(job)
        module.execute("cng")
    assert calls == ["cng"]
    module.execute("enforcement")
    assert calls == ["cng", "enforcement"]


@pytest.mark.parametrize(
    "fail_at", ["build", "probe", "activation", "confirm_response", "cleanup", None],
)
def test_map_update_keeps_volume_and_env_and_restores_graph(tmp_path, monkeypatch, fail_at):
    monkeypatch.setattr(module, "ROOT", tmp_path)
    env = tmp_path / ".env"
    original = "VALHALLA_VOLUME_NAME=existing\nAPI_AUTH_PASSWORD=example\n"
    env.write_text(original)
    state = {"schema_version": 1, "active": "legacy", "previous": None}
    actions, calls = [], []

    def dataset(action, generation=None):
        nonlocal state
        actions.append(action)
        if action == "activate":
            state = {"schema_version": 1, "active": generation, "previous": state["active"],
                     "pending": state}
        elif action == "abort":
            state = state["pending"]
        elif action == "confirm":
            state.pop("pending")
            if fail_at == "confirm_response":
                raise RuntimeError("lost response after commit")
        return dict(state)

    def compose(*args, **kwargs):
        calls.append(args)
        if args[0] == "ps":
            return "running"
        if "valhalla-tiles" in args and fail_at == "build":
            raise RuntimeError("build failed")
        return ""

    def run(*args, **kwargs):
        if args[1] == "rm" and fail_at == "cleanup":
            raise RuntimeError("cleanup failed")
        return '{"trip":{"status":1}}' if fail_at == "probe" else '{"trip":{"status":0}}'

    health_calls = []

    def healthy(container):
        health_calls.append(container)
        if container == "running" and fail_at == "activation" and len(health_calls) == 2:
            raise TimeoutError("activation failed")

    monkeypatch.setattr(module, "compose", compose)
    monkeypatch.setattr(module, "dataset", dataset)
    monkeypatch.setattr(module, "run", run)
    monkeypatch.setattr(module, "wait_healthy", healthy)
    if fail_at:
        with pytest.raises((RuntimeError, TimeoutError)):
            module.update_map()
    else:
        module.update_map()
    assert env.read_text() == original
    assert not any("volume" in call for call in calls)
    assert not any("VALHALLA_VOLUME_NAME" in str(call) for call in calls)
    if fail_at in {"build", "probe", "activation"}:
        assert state["active"] == "legacy"
        assert "discard" in actions
        if fail_at == "activation":
            assert "abort" in actions
            assert health_calls[-1] == "running"
    else:
        assert state["active"].startswith("map-")
        assert state["previous"] == "legacy"
        assert "pending" not in state
        assert "discard" not in actions
        if fail_at is None:
            assert actions[-1] == "prune"
    if fail_at in {"build", "probe"}:
        assert not any(call[0] == "up" for call in calls)


def test_rollback_probes_previous_graph_and_reassociates_controls(monkeypatch):
    state = {"active": "map-now", "previous": "map-before"}
    monkeypatch.setattr(module, "dataset", lambda action: state)
    activated, commands = [], []
    monkeypatch.setattr(module, "activate_graph", lambda *args: activated.append(args))
    monkeypatch.setattr(module, "compose", lambda *args: commands.append(args))
    module.rollback_map()
    assert activated == [("map-before", state)]
    assert commands == [
        ("run", "--rm", "--no-deps", "etl", "enforcement-associate", "--all", "--limit", "500"),
    ]


def test_dataset_commands_capture_only_the_manager_output(monkeypatch):
    calls = []
    def compose(*args, **kwargs):
        calls.append((args, kwargs))
        return '{"active":"map-ready"}'
    monkeypatch.setattr(module, "compose", compose)
    assert module.dataset("activate", "map-ready") == {"active": "map-ready"}
    assert calls == [(("run", "--rm", "--no-deps", "-T", "valhalla-config", "activate",
                      "--generation", "map-ready"), {"capture": True})]


@pytest.mark.parametrize(
    ("instant", "jobs"),
    [
        ("2026-10-28T02:00:00+00:00", ["map"]),
        ("2026-07-28T01:00:00+00:00", ["map"]),
        ("2026-10-28T06:00:00+00:00", ["cng"]),
        ("2026-10-28T19:00:00+00:00", ["cng"]),
        ("2026-10-28T20:00:00+00:00", []),
        ("2026-10-28T05:00:00+00:00", []),
        ("2026-10-28T06:01:00+00:00", []),
        ("2026-03-29T01:00:00+00:00", ["map"]),
        ("2026-10-25T02:00:00+00:00", ["map"]),
    ],
)
def test_schedule_uses_rome_hours_including_dst(instant, jobs):
    assert [job for job, slot in module.due_jobs(datetime.fromisoformat(instant))] == jobs


def test_all_fourteen_cng_hours_are_scheduled():
    for hour in range(7, 21):
        instant = datetime.fromisoformat(f"2026-10-28T{hour:02d}:00:00+01:00")
        assert module.due_jobs(instant) == [("cng", f"2026-10-28T{hour:02d}")]


def test_scheduler_restart_does_not_repeat_attempt_in_same_slot(tmp_path, monkeypatch):
    monkeypatch.setattr(module, "STATE", tmp_path)
    monkeypatch.setattr(module, "initialize", lambda: None)
    monkeypatch.setattr(
        module,
        "datetime",
        SimpleNamespace(
            now=lambda tz: datetime.fromisoformat("2026-10-28T06:00:00+00:00"),
            fromisoformat=datetime.fromisoformat,
        ),
    )
    (tmp_path / "offline-lfs.last-success").write_text("2026-10-25T01:00:00+02:00")
    calls = []
    monkeypatch.setattr(module, "execute", calls.append)

    def stop_loop(seconds):
        raise RuntimeError("end loop for test")

    monkeypatch.setattr(module.time, "sleep", stop_loop)
    for _ in range(2):
        with pytest.raises(RuntimeError, match="end loop"):
            module.serve()
    assert calls == ["cng"]
    assert (tmp_path / "heartbeat").exists()


def test_sibling_compose_uses_host_bind_paths_and_container_config(monkeypatch, tmp_path):
    monkeypatch.setattr(module, "ROOT", tmp_path)
    monkeypatch.setenv("COMPASS_HOST_REPOSITORY", "/host/compass")
    calls = []
    monkeypatch.setattr(module, "run", lambda *args, **kw: calls.append(args))
    module.compose("ps", "-q", "valhalla")
    args = calls[0]
    assert args[args.index("--project-directory") + 1] == "/host/compass"
    assert args[args.index("-f") + 1] == str(tmp_path / "compose.yaml")
    assert args[args.index("--env-file") + 1] == str(tmp_path / ".env")


def test_docker_socket_directory_is_rejected(tmp_path, monkeypatch):
    monkeypatch.setattr(module, "Path", lambda path: tmp_path)
    with pytest.raises(RuntimeError, match="not a Unix socket"):
        module.check_docker_connection()


def test_missing_docker_socket_has_actionable_error(tmp_path, monkeypatch):
    monkeypatch.setattr(module, "Path", lambda path: tmp_path / "missing")
    with pytest.raises(RuntimeError, match="COMPASS_DOCKER_SOCKET"):
        module.check_docker_connection()


def test_startup_failure_stays_unhealthy_without_running_jobs(tmp_path, monkeypatch):
    monkeypatch.setattr(module, "STATE", tmp_path)
    (tmp_path / "heartbeat").write_text("old")

    def unavailable():
        raise RuntimeError("daemon unavailable")

    def stop_retry(seconds):
        assert seconds == 30
        raise InterruptedError("stop test")

    monkeypatch.setattr(module, "initialize", unavailable)
    monkeypatch.setattr(module.time, "sleep", stop_retry)
    with pytest.raises(InterruptedError):
        module.serve()
    assert not (tmp_path / "heartbeat").exists()
    assert not list(tmp_path.glob("*.last-attempt-slot"))


@pytest.mark.parametrize("failure", [None, "copy", "probe", "confirm"])
def test_import_probes_copy_without_restarting_existing_router(monkeypatch, failure):
    state = {"schema_version": 1, "active": None, "previous": None}
    calls = []

    def dataset(action, generation=None):
        nonlocal state
        calls.append((action, generation))
        if action == "activate":
            state = {"schema_version": 1, "active": generation, "previous": None, "pending": state}
        elif action == "confirm":
            if failure == "confirm":
                raise RuntimeError("confirm failed")
            state.pop("pending")
        elif action == "abort":
            state = state["pending"]
        return dict(state)

    def compose(*args, **kwargs):
        calls.append(args)
        if args[0] == "ps":
            return "old-router"
        if "import" in args and failure == "copy":
            raise RuntimeError("copy failed")
        return ""

    def run(*args, **kwargs):
        calls.append(args)
        if args[1] == "inspect":
            return '[{"Type":"volume","Name":"old-dated-volume","Destination":"/custom_files"}]'
        return ""

    def probe(candidate):
        assert candidate.startswith("compass-map-check-")
        if failure == "probe":
            raise RuntimeError("probe failed")

    monkeypatch.setattr(module, "dataset", dataset)
    monkeypatch.setattr(module, "compose", compose)
    monkeypatch.setattr(module, "run", run)
    monkeypatch.setattr(module, "wait_healthy", lambda _: None)
    monkeypatch.setattr(module, "probe_route", probe)
    if failure:
        with pytest.raises(RuntimeError):
            module.import_map()
        assert state["active"] is None
        assert any(call[0] == "discard" for call in calls)
    else:
        module.import_map()
        assert state["active"].startswith("map-import-")
        assert "pending" not in state
    assert not any(call[0] in {"up", "stop"} for call in calls)
    inspection = calls.index(("docker", "volume", "inspect", "old-dated-volume"))
    copy = next(i for i, call in enumerate(calls) if "import" in call)
    assert inspection < copy
    assert "old-dated-volume:/legacy:ro" in calls[copy]


def test_import_existing_store_is_idempotent(monkeypatch):
    monkeypatch.setattr(module, "dataset", lambda _: {"active": "map-existing"})
    monkeypatch.setattr(module, "compose", lambda *a, **kw: pytest.fail("must not recreate"))
    module.import_map()


@pytest.mark.parametrize("source", ["compass_valhalla_datasets", "bad:/host", "does-not-exist"])
def test_import_invalid_or_missing_source_never_starts_copy(monkeypatch, source):
    monkeypatch.setattr(module, "dataset", lambda _: {"active": None})
    monkeypatch.setattr(module, "compose", lambda *a, **kw: pytest.fail("must not copy"))

    def missing(*args, **kwargs):
        assert args == ("docker", "volume", "inspect", source)
        raise subprocess.CalledProcessError(1, args)

    monkeypatch.setattr(module, "run", missing)
    with pytest.raises((ValueError, subprocess.CalledProcessError)):
        module.import_map(source)


def dataset_compose_fixture():
    manager = "/usr/local/bin/valhalla-datasets.py"
    config = {
        "volumes": {"valhalla_data": {"name": "compass_valhalla_datasets"}},
        "networks": {"compass-backend": {"external": True}, "proxy": {"external": True}},
        "services": {name: {
            "entrypoint": ["python3", manager], "command": [command],
            "networks": {"compass-backend": {}},
            "volumes": [
                {"type": "bind", "target": manager},
                {"type": "bind", "target": "/usr/local/bin/configure-valhalla-runtime.py"},
                {"type": "volume", "source": "valhalla_data", "target": "/custom_files",
                 "read_only": name == "valhalla"},
            ],
        } for name, command in (("valhalla-config", "prepare"), ("valhalla-tiles", "build"),
                               ("valhalla", "serve"))},
    }

    services = config["services"]
    services["offline-assets"] = {
        "entrypoint": ["python3", "/opt/compass/build-offline-assets.py"], "volumes": [],
    }
    for name in ("valhalla-tiles", "offline-assets"):
        services[name]["entrypoint"][0:0] = ["sh", "/etc/compass/with-build-lock.sh"]
        services[name]["volumes"].extend([
            {"type": "volume", "source": "valhalla_build_lock", "target": "/build-lock"},
            {"type": "bind", "target": "/opt/compass/build-valhalla-graph.py", "read_only": True},
            {"type": "bind", "target": "/etc/compass/with-build-lock.sh", "read_only": True},
        ])
    return config


@pytest.mark.parametrize(
    "failure", [None, "old_compose", "missing_mount", "writable", "missing_tool", "split_lock"],
)
def test_dataset_preflight_accepts_custom_networks_and_rejects_incompatible_compose(
    monkeypatch, tmp_path, failure,
):
    import json

    config = dataset_compose_fixture()
    (tmp_path / "tools").mkdir()
    for tool in ("valhalla-datasets.py", "configure-valhalla-runtime.py",
                 "build-valhalla-graph.py"):
        (tmp_path / "tools" / tool).touch()
    monkeypatch.setattr(module, "ROOT", tmp_path)
    if failure == "old_compose":
        config["volumes"]["valhalla_data"]["name"] = "compass_valhalla_data-scheduled-20261113"
        config["services"]["valhalla-config"]["entrypoint"] = [
            "python3", "/usr/local/bin/configure-valhalla-runtime.py",
        ]
    elif failure == "missing_mount":
        config["services"]["valhalla-tiles"]["volumes"].pop(0)
    elif failure == "writable":
        config["services"]["valhalla"]["volumes"][-1]["read_only"] = False
    elif failure == "split_lock":
        config["services"]["offline-assets"]["volumes"][0]["source"] = "other"
    elif failure == "missing_tool":
        (tmp_path / "tools" / "valhalla-datasets.py").unlink()

    def compose(*args, **kwargs):
        assert args == ("config", "--format", "json")  # No Docker mutation allowed.
        assert kwargs == {"capture": True}
        return json.dumps(config)

    monkeypatch.setattr(module, "compose", compose)
    if failure:
        with pytest.raises(RuntimeError, match="No dataset operation has started") as error:
            module.validate_dataset_compose()
        if failure == "old_compose":
            assert "volumes.valhalla_data.name" in str(error.value)
            assert "valhalla-config.entrypoint" in str(error.value)
    else:
        module.validate_dataset_compose()


def test_initialize_rejects_mixed_versions_before_job(monkeypatch):
    calls = []
    monkeypatch.setattr(module, "check_docker_connection", lambda: calls.append("docker"))
    monkeypatch.setattr(module, "discover_host_repository", lambda: "/host/compass")
    monkeypatch.setenv("COMPASS_HOST_REPOSITORY", "unused")

    def incompatible():
        calls.append("config")
        raise RuntimeError("incompatible")

    monkeypatch.setattr(module, "validate_dataset_compose", incompatible)
    with pytest.raises(RuntimeError, match="incompatible"):
        module.initialize()
    assert calls == ["docker", "config"]


@pytest.mark.parametrize("instant", [
    "2026-11-22T00:00:00+00:00", "2026-07-25T23:00:00+00:00",
    "2026-03-29T00:00:00+00:00", "2026-10-24T23:00:00+00:00",
])
def test_offline_weekly_schedule_at_sunday_one_including_dst(instant):
    given = datetime.fromisoformat(instant)
    assert module.offline_slot(given) == given
    assert module.offline_slot(given).hour == 1
    assert module.offline_slot(given).weekday() == 6


def test_offline_schedule_recovers_missed_and_failed_attempt(tmp_path, monkeypatch):
    import os
    from datetime import UTC, timedelta

    monkeypatch.setattr(module, "STATE", tmp_path)
    now = datetime.fromisoformat("2026-11-23T12:23:00+01:00")
    slot = module.offline_slot(now)
    assert slot.isoformat() == "2026-11-22T01:00:00+01:00"
    assert module.offline_due(now)
    marker = tmp_path / "offline-assets.last-attempt-slot"
    marker.write_text(slot.astimezone(UTC).isoformat())
    os.utime(marker, (now.timestamp(), now.timestamp()))
    assert not module.offline_due(now)
    assert module.offline_due(now + timedelta(minutes=31))
    (tmp_path / "offline-lfs.last-success").write_text(slot.isoformat())
    assert not module.offline_due(now + timedelta(minutes=31))
    assert module.offline_due(now + timedelta(weeks=1))


@pytest.mark.parametrize("fails", [False, True])
def test_offline_job_refreshes_source_and_records_only_success(tmp_path, monkeypatch, fails):
    monkeypatch.setattr(module, "STATE", tmp_path)
    calls = []

    def compose(*args):
        calls.append(args)
        if fails and "offline-assets" in args:
            raise RuntimeError("build failed")

    monkeypatch.setattr(module, "compose", compose)
    if fails:
        with pytest.raises(RuntimeError, match="build failed"):
            module.execute("offline-assets")
    else:
        module.execute("offline-assets")
    assert calls[0] == ("run", "--rm", "--no-deps", "etl", "osm-cache")
    assert calls[1][:-1] == ("run", "--rm", "--no-deps", "-T", "offline-assets", "--date")
    datetime.strptime(calls[1][-1], "%d%m%Y")
    assert len(calls) == 2
    assert (tmp_path / "offline-assets.last-success").exists() is not fails


@pytest.mark.parametrize("job", ["map", "offline-assets"])
def test_expensive_builds_share_blocking_lock_without_blocking_cng(tmp_path, monkeypatch, job):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Event

    monkeypatch.setattr(module, "STATE", tmp_path)
    waiting, built = Event(), Event()
    real_flock = module.fcntl.flock

    def flock(fd, flags):
        if flags == fcntl.LOCK_EX:
            waiting.set()
        return real_flock(fd, flags)

    monkeypatch.setattr(module.fcntl, "flock", flock)
    monkeypatch.setattr(module, "update_map", built.set)
    def offline_build():
        built.set()
        return module.offline_slot(datetime.now(module.UTC))

    monkeypatch.setattr(module, "update_offline_assets", offline_build)
    monkeypatch.setattr(module, "update_enforcement", lambda: None)
    cng = []
    monkeypatch.setattr(module, "update_cng", lambda: cng.append(True))
    with ThreadPoolExecutor(max_workers=1) as executor:
        with (tmp_path / "graph-build.lock").open("a") as lock:
            real_flock(lock, fcntl.LOCK_EX)
            future = executor.submit(module.execute, job)
            assert waiting.wait(timeout=5)
            assert not built.is_set()
            module.execute("cng")
            assert cng == [True]
        future.result(timeout=5)
    assert built.is_set()
