import fcntl
import importlib.util
import os
import signal
import subprocess
import sys
from datetime import datetime
from time import monotonic, sleep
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
    (tmp_path / "offline-packages.last-success").write_text("2026-10-25T01:00:00+02:00")
    calls = []
    monkeypatch.setattr(module, "execute", calls.append)

    def stop_loop(seconds):
        raise RuntimeError("end loop for test")

    monkeypatch.setattr(module, "interruptible_wait", stop_loop)
    for _ in range(2):
        with pytest.raises(RuntimeError, match="end loop"):
            module.serve()
    assert calls == ["cng"]
    assert not (tmp_path / "heartbeat").exists()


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


@pytest.mark.parametrize(("age", "daemon_up", "healthy"),
                         [(0, True, True), (0, False, False), (90, True, False)])
def test_scheduler_health_requires_recent_heartbeat_and_daemon(
    tmp_path, monkeypatch, age, daemon_up, healthy,
):
    monkeypatch.setattr(module, "STATE", tmp_path)
    monkeypatch.setattr(sys, "argv", ["scheduled-update.py", "health"])
    (tmp_path / "heartbeat").write_text(str(module.time.time() - age))

    def docker(command, *, timeout, **_kwargs):
        assert command[:2] == ["docker", "version"] and timeout == 3
        assert age < 90
        if not daemon_up:
            raise subprocess.TimeoutExpired(command, timeout)

    monkeypatch.setattr(module.subprocess, "run", docker)
    if healthy:
        module.main()
    else:
        with pytest.raises(SystemExit) as error:
            module.main()
        assert error.value.code == 1


def test_startup_failure_stays_unhealthy_without_running_jobs(tmp_path, monkeypatch):
    monkeypatch.setattr(module, "STATE", tmp_path)
    (tmp_path / "heartbeat").write_text("old")

    def unavailable():
        raise RuntimeError("daemon unavailable")

    def stop_retry(seconds):
        assert seconds == 30
        raise InterruptedError("stop test")

    monkeypatch.setattr(module, "initialize", unavailable)
    monkeypatch.setattr(module, "interruptible_wait", stop_retry)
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
    services["etl"] = {}
    for name in ("etl", "valhalla-config", "valhalla-tiles", "offline-assets"):
        services[name]["init"] = True
    return config


@pytest.mark.parametrize(
    "failure",
    [None, "old_compose", "missing_mount", "writable", "missing_tool", "split_lock", "no_init"],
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
    elif failure == "no_init":
        del config["services"]["etl"]["init"]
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
    (tmp_path / "offline-packages.last-success").write_text(slot.isoformat())
    assert not module.offline_due(now + timedelta(minutes=31))
    assert module.offline_due(now + timedelta(weeks=1))


def test_legacy_lfs_marker_does_not_suppress_republication(tmp_path, monkeypatch):
    """After the release-asset migration the current slot must be published again."""
    monkeypatch.setattr(module, "STATE", tmp_path)
    now = datetime.fromisoformat("2026-12-23T12:00:00+01:00")
    slot = module.offline_slot(now)
    (tmp_path / "offline-lfs.last-success").write_text(slot.isoformat())
    assert module.offline_due(now)
    calls = []
    monkeypatch.setattr(module, "compose", lambda *args: calls.append(args))
    monkeypatch.setattr(module, "ensure_image", lambda service: None)
    monkeypatch.setattr(module, "offline_slot", lambda instant: slot)
    module.execute("offline-assets")
    # The worker receives the same slot date, so build-offline-assets reuses set-20122026.
    assert calls[-1][-2:] == ("--date", "20122026")
    assert (tmp_path / "offline-packages.last-success").read_text().strip() == (
        slot.astimezone(module.UTC).isoformat()
    )
    assert not module.offline_due(now)


@pytest.mark.parametrize("fails", [False, True])
def test_offline_job_refreshes_source_and_records_only_success(tmp_path, monkeypatch, fails):
    monkeypatch.setattr(module, "STATE", tmp_path)
    calls = []

    def compose(*args):
        calls.append(args)
        if fails and "offline-assets" in args:
            raise RuntimeError("build failed")

    monkeypatch.setattr(module, "compose", compose)
    monkeypatch.setattr(module, "ensure_image", lambda service: calls.append(("image", service)))
    if fails:
        with pytest.raises(RuntimeError, match="build failed"):
            module.execute("offline-assets")
    else:
        module.execute("offline-assets")
    assert calls.pop(0) == ("image", "offline-assets")
    assert calls[0] == ("run", "--rm", "--no-deps", "etl", "osm-cache")
    assert calls[1] == ("run", "--rm", "--no-deps", "etl", "offline-streets")
    assert calls[2][:-1] == ("run", "--rm", "--no-deps", "-T", "offline-assets", "--date")
    datetime.strptime(calls[2][-1], "%d%m%Y")
    assert len(calls) == 3
    assert (tmp_path / "offline-assets.last-success").exists() is not fails


@pytest.mark.parametrize("state", ["present", "missing", "unmounted", "daemon down"])
def test_missing_image_is_built_from_the_mounted_context(tmp_path, monkeypatch, state):
    monkeypatch.setattr(module, "ROOT", tmp_path)
    monkeypatch.setenv("COMPASS_HOST_REPOSITORY", "/host/compass")
    context = tmp_path / "deploy/valhalla"
    if state != "unmounted":
        context.mkdir(parents=True)
        (context / "Dockerfile").touch()
    service = {"image": "local:1", "build": {"context": "/host/compass/deploy/valhalla",
                                             "args": {"BASE_IMAGE": "base@sha256:0"}}}
    monkeypatch.setattr(module, "compose", lambda *args, **kwargs: module.json.dumps(
        {"services": {"offline-assets": service}}))
    commands = []

    def run(*args, **kwargs):
        commands.append(args)
        if state == "daemon down":
            raise subprocess.CalledProcessError(1, args)
        return "sha256:1" if state == "present" else ""

    monkeypatch.setattr(module, "run", run)
    if state == "unmounted":
        with pytest.raises(RuntimeError, match="not mounted"):
            module.ensure_image("offline-assets")
    elif state == "daemon down":
        with pytest.raises(subprocess.CalledProcessError):
            module.ensure_image("offline-assets")
    else:
        module.ensure_image("offline-assets")
    assert commands[0] == ("docker", "image", "ls", "--quiet", "local:1")
    assert commands[1:] == ([("docker", "build", "--tag", "local:1", "--build-arg",
                              "BASE_IMAGE=base@sha256:0", str(context))]
                            if state == "missing" else [])


@pytest.mark.parametrize("job", ["map", "offline-assets"])
def test_expensive_builds_share_blocking_lock_without_blocking_cng(tmp_path, monkeypatch, job):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Event

    monkeypatch.setattr(module, "STATE", tmp_path)
    waiting, built = Event(), Event()
    real_flock = module.fcntl.flock

    wait = module.interruptible_wait

    def wait_for_build(seconds):
        waiting.set()
        wait(seconds)

    monkeypatch.setattr(module, "interruptible_wait", wait_for_build)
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


@pytest.mark.parametrize(
    ("scenario", "signal_number", "ready_file"),
    [
        ("idle", signal.SIGTERM, "heartbeat"),
        ("retry", signal.SIGINT, "retrying"),
        ("waiting", signal.SIGTERM, "waiting"),
        ("active", signal.SIGINT, "job-running"),
    ],
)
def test_scheduler_signals_stop_jobs_and_leave_consistent_state(
    tmp_path, scenario, signal_number, ready_file,
):
    fake_docker = tmp_path / "docker"
    fake_docker.write_text(
        f"#!{sys.executable}\n"
        """
import os
import signal
import subprocess
import sys
from pathlib import Path

state = Path(os.environ["COMPASS_UPDATE_STATE"])
args = sys.argv[1:]
if args[0] == "compose":
    name = args[args.index("--name") + 1]
    with (state / "started").open("a") as log:
        print(" ".join(args), file=log)
    # This process is independent of the CLI process group, as a sibling container is.
    child = subprocess.Popen(
        [sys.executable, "-c", "import signal; signal.pause()"],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        start_new_session=True,
    )
    (state / "job-pid").write_text(str(child.pid))
    (state / "job-name").write_text(name)
    (state / "job-running").touch()
    child.wait()
elif args[:5] == ["stop", "--signal", "SIGTERM", "--timeout", "-1"]:
    assert args[5] == (state / "job-name").read_text()
    os.kill(int((state / "job-pid").read_text()), signal.SIGTERM)
    (state / "job-running").unlink()
    (state / "job-stopped").touch()
elif args[0] == "rm":
    assert args[1] == (state / "job-name").read_text()
elif args[0] == "ps":
    if (state / "job-running").exists():
        print("running")
else:
    raise AssertionError(args)
"""
    )
    fake_docker.chmod(0o700)
    scheduler = """
import os
import runpy
import sys

module = runpy.run_path("scripts/scheduled-update.py")
globals_ = module["main"].__globals__
state = module["STATE"]
scenario = sys.argv[1]

def initialize():
    if scenario == "retry":
        (state / "retrying").touch()
        raise RuntimeError("offline")

wait = module["interruptible_wait"]

def interruptible_wait(seconds):
    if seconds == 0.25:
        (state / "waiting").touch()
    wait(seconds)

globals_.update(
    initialize=initialize,
    offline_due=lambda _: scenario == "waiting",
    due_jobs=lambda _: [("map", "scheduled-slot")] if scenario == "active" else [],
    interruptible_wait=interruptible_wait,
)
sys.argv[1:] = ["serve"]
module["main"]()
"""
    env = dict(
        os.environ, COMPASS_UPDATE_STATE=str(tmp_path), PATH=f"{tmp_path}:{os.environ['PATH']}",
    )
    with (tmp_path / "graph-build.lock").open("a") as lock:
        if scenario == "waiting":
            fcntl.flock(lock, fcntl.LOCK_EX)
        (tmp_path / "map.last-success").write_text("last successful graph\n")
        process = subprocess.Popen(
            [sys.executable, "-c", scheduler, scenario],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        try:
            deadline = monotonic() + 10
            while not (tmp_path / ready_file).exists() and process.poll() is None:
                if monotonic() >= deadline:
                    pytest.fail(f"{scenario} never reached {ready_file}")
                sleep(0.02)
            started = monotonic()
            process.send_signal(signal_number)
            output, _ = process.communicate(timeout=10)
            assert process.returncode == 0, output
            assert monotonic() - started < 5
            assert "Scheduler stopped" in output
        finally:
            if process.poll() is None:
                process.terminate()
                process.communicate(timeout=30)
            if (tmp_path / "job-running").exists():
                os.kill(int((tmp_path / "job-pid").read_text()), signal.SIGTERM)
    assert not (tmp_path / "heartbeat").exists()
    assert (tmp_path / "map.last-success").read_text() == "last successful graph\n"
    assert not (tmp_path / "offline-packages.last-success").exists()
    assert not (tmp_path / "enforcement.last-success").exists()
    if scenario == "active":
        assert (tmp_path / "job-stopped").exists()
        assert (tmp_path / "map.last-attempt-slot").read_text() == "scheduled-slot"
        invocations = (tmp_path / "started").read_text().splitlines()
        assert len(invocations) == 1
        assert invocations[0].endswith("etl osm-cache")
    else:
        assert not (tmp_path / "started").exists()
    for name in ("routing-maintenance.lock", "offline-assets.lock", "graph-build.lock"):
        with (tmp_path / name).open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)


def test_router_health_wait_is_interrupted(monkeypatch):
    monkeypatch.setattr(module, "run", lambda *args: '{"Running": true}')
    waits = []

    def interrupted(seconds):
        waits.append(seconds)
        raise module.ShutdownRequested

    monkeypatch.setattr(module, "interruptible_wait", interrupted)
    with pytest.raises(module.ShutdownRequested):
        module.wait_healthy("candidate")
    assert waits == [5]


def test_shutdown_during_graph_activation_restores_the_confirmed_graph(monkeypatch):
    from threading import Event

    monkeypatch.setattr(module, "SHUTDOWN", Event())
    monkeypatch.setattr(module, "shutdown_deadline", float("inf"))
    state = {"active": "old", "previous": None}
    calls = []

    def dataset(action, generation=None):
        calls.append((action, generation))
        if action == "activate":
            state.update(active=generation, pending={"active": "old", "previous": None})
        elif action == "abort":
            previous = state.pop("pending")
            state.update(previous)
        return dict(state)

    def restart(*, verify=True):
        calls.append(("restart", verify))
        if verify:
            module.request_shutdown(signal.SIGTERM, None)
            module.check_shutdown()

    monkeypatch.setattr(module, "dataset", dataset)
    monkeypatch.setattr(module, "compose", lambda *args: "")
    monkeypatch.setattr(module, "wait_healthy", lambda _: None)
    monkeypatch.setattr(module, "probe_route", lambda _: None)
    monkeypatch.setattr(module, "restart_router", restart)
    monkeypatch.setattr(module, "stop_owned_container", lambda name: calls.append(("stop", name)))
    with pytest.raises(module.ShutdownRequested):
        module.activate_graph("new", dict(state))
    assert state == {"active": "old", "previous": None}
    assert calls[:-1] == [
        ("activate", "new"), ("restart", True), ("status", None),
        ("abort", "new"), ("restart", False),
    ]
    assert calls[-1][0] == "stop" and calls[-1][1].startswith("compass-map-check-")


def test_replicas_are_recreated_one_at_a_time(monkeypatch):
    calls = []

    def compose(*args, **_kwargs):
        if args[:2] == ("ps", "-a"):
            return "valhalla-2\nvalhalla\nvalhalla-balancer\nvalhalla-config\napi-2\nvalhalla-10"
        calls.append(args[-1] if args[0] == "up" else f"id-{args[-1]}")
        return f"id-{args[-1]}"

    def healthy(container):
        calls.append(f"healthy {container}")
        if container == "id-valhalla-2":
            raise TimeoutError

    monkeypatch.setattr(module, "compose", compose)
    monkeypatch.setattr(module, "wait_healthy", healthy)
    monkeypatch.setattr(module, "probe_route", lambda container: calls.append(f"probe {container}"))
    assert module.routers() == ["valhalla", "valhalla-10", "valhalla-2"]
    monkeypatch.setattr(module, "routers", lambda: ["valhalla", "valhalla-2", "valhalla-3"])
    with pytest.raises(TimeoutError):
        module.restart_router()
    # A replica that fails stops the update before it reaches the next one.
    assert calls == ["valhalla", "id-valhalla", "healthy id-valhalla", "probe id-valhalla",
                     "valhalla-2", "id-valhalla-2", "healthy id-valhalla-2"]


@pytest.mark.parametrize(("active", "previous", "expected"), [
    ("map-new", None, []),
    ("map-old", None, ["fetch", "activate"]),
    ("map-old", "map-new", ["activate"]),
    (None, None, ["fetch", "activate"]),
])
def test_graph_of_the_main_host_is_copied_only_when_it_changes(
    monkeypatch, active, previous, expected,
):
    calls = []
    state = {"active": active, "previous": previous}

    def dataset(action, generation=None):
        if action == "source":
            return {"generation": "map-new"}
        if action == "fetch":
            calls.append(action)
        return dict(state)

    monkeypatch.setattr(module, "dataset", dataset)
    monkeypatch.setattr(module, "activate_graph", lambda generation, old: calls.append("activate"))
    module.sync_map()
    assert calls == expected


def test_a_host_that_copies_graphs_runs_no_other_job(monkeypatch):
    from datetime import UTC, datetime

    monkeypatch.setenv("GRAPH_SOURCE_URL", "http://192.0.2.1:8003")
    now = datetime(2026, 1, 4, 2, 0, tzinfo=UTC)  # 03:00 in Rome, on a Sunday
    assert [job for job, _slot in module.due_jobs(now)] == ["map-sync"]
    assert module.offline_due(now) is False
