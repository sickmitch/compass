"""Simulate watchdog state, Docker selection and Telegram without a live deployment."""

import importlib
import json
from contextlib import nullcontext
from dataclasses import replace
from http.client import RemoteDisconnected
from types import SimpleNamespace
from unittest.mock import Mock

import pytest


@pytest.fixture
def modules(monkeypatch):
    monkeypatch.syspath_prepend("scripts")
    return importlib.import_module("watchdog"), importlib.import_module("watchdog_docker")


class Clock:
    elapsed = 0

    def monotonic(self):
        return self.elapsed

    def wall(self):
        return 1_800_000_000 + self.elapsed


class FakeDocker:
    project = "compass-test"
    hostname = "test-host"

    def __init__(self, adapter):
        self.Service = adapter.Service
        self.services = {name: self.Service("healthy", name) for name in adapter.SERVICES}
        self.stopped = []
        self.started = []
        self.missing_checks = []
        self.start_status = "healthy"
        self.interrupt = False
        self.unavailable = False
        self.DockerError = adapter.DockerError

    def budget(self, _remaining):
        return nullcontext()

    def snapshot(self, *, sample=True):
        if self.unavailable:
            raise self.DockerError("inspection unavailable")
        return self.services.copy()

    def verify_missing(self, names):
        self.missing_checks.extend(names)

    def put(self, name, status):
        self.services[name] = self.Service(status, "" if status == "missing" else name)

    def stop(self, name, _original, _remaining):
        if self.services[name].status in {"exited", "missing"}:
            return
        self.stopped.append(name)
        self.put(name, "exited")
        if self.interrupt:
            self.interrupt = False
            raise KeyboardInterrupt

    def start(self, name, _current, _remaining):
        self.started.append(name)
        self.put(name, self.start_status if name == "api" else "healthy")


@pytest.fixture
def lab(modules, tmp_path):
    module, adapter = modules
    clock = Clock()
    docker = FakeDocker(adapter)
    telegram = Mock(token="configured")
    telegram.send.return_value = ("sent", 0)
    settings = replace(module.Settings.load({}), startup_grace=0, timeout=150)
    journal = module.Journal(tmp_path)
    watchdog = module.Watchdog(settings, journal, docker, telegram, clock.monotonic, clock.wall)

    def ticks(count):
        for _ in range(count):
            watchdog.tick()
            clock.elapsed += settings.interval

    def restart():
        watchdog.journal.lock.close()
        watchdog.__init__(settings, module.Journal(tmp_path), docker, telegram,
                          clock.monotonic, clock.wall)

    yield SimpleNamespace(
        module=module, watchdog=watchdog, docker=docker, telegram=telegram, ticks=ticks,
        restart=restart, clock=clock, settings=settings, services=adapter.SERVICES,
    )
    watchdog.journal.lock.close()


def test_healthy_stack(lab):
    lab.ticks(20)
    assert lab.watchdog.phase == "HEALTHY"
    assert lab.docker.stopped == []
    lab.telegram.send.assert_not_called()


@pytest.mark.parametrize("anomaly", ["unhealthy", "exited", "missing", "restart loop"])
def test_coordinated_recovery_only_after_three_failures(lab, anomaly):
    lab.docker.put("api", anomaly)
    lab.ticks(2)
    assert lab.watchdog.phase == "DEGRADED"
    assert lab.docker.stopped == []

    lab.ticks(1)
    assert lab.watchdog.phase == "RECOVERING"
    expected_stops = list(reversed(lab.services))
    if anomaly in {"exited", "missing"}:
        expected_stops.remove("api")
    assert lab.docker.stopped == expected_stops
    dependents = ["api", "scheduled-updates"]
    first = [name for name in lab.services if name not in dependents]
    assert lab.docker.started == first
    assert lab.docker.missing_checks == (["api"] if anomaly == "missing" else [])

    lab.ticks(1)
    assert lab.docker.started == first + dependents
    lab.ticks(2)
    assert lab.watchdog.phase == "RECOVERING"
    lab.ticks(1)
    assert lab.watchdog.phase == "HEALTHY"
    assert lab.watchdog.journal.state["incident"] is None
    lab.telegram.send.assert_not_called()


def test_grace_starting_and_spontaneous_recovery(lab):
    lab.watchdog.grace_until = 180
    lab.docker.put("db", "exited")
    lab.ticks(6)
    assert lab.watchdog.phase == "STARTUP"
    lab.docker.put("db", "starting (grace)")
    lab.ticks(7)
    assert lab.docker.stopped == []
    lab.docker.put("db", "starting (timeout)")
    lab.ticks(2)
    lab.docker.put("db", "healthy")
    lab.ticks(1)
    assert lab.watchdog.phase == "HEALTHY"
    assert lab.docker.stopped == []


def test_replacement_and_inspection_error_break_consecutive_failures(lab, modules):
    _, adapter = modules
    lab.docker.put("api", "unhealthy")
    lab.ticks(2)
    lab.docker.services["api"] = adapter.Service("unhealthy", "replacement")
    lab.ticks(1)
    lab.docker.unavailable = True
    lab.ticks(1)
    lab.docker.unavailable = False
    lab.ticks(2)
    assert lab.docker.stopped == []


def fail_recovery(lab):
    lab.docker.put("api", "unhealthy")
    lab.docker.start_status = "unhealthy"
    lab.ticks(9)


def test_failed_recovery_is_persistent_and_notifies_once(lab):
    fail_recovery(lab)
    assert lab.watchdog.phase == "FAILED"
    lab.telegram.send.assert_called_once()
    message = lab.telegram.send.call_args.args[0]
    assert all(field in message for field in ("compass-test", "test-host", "Europe/Rome",
                                               "api — unhealthy", "1/1", "Manual intervention"))
    lab.restart()
    lab.ticks(40)
    assert lab.watchdog.phase == "FAILED"
    assert len(lab.docker.stopped) == len(lab.services)
    lab.telegram.send.assert_called_once()


def test_interrupted_recovery_resumes_startup_without_repeating_stop(lab):
    lab.docker.put("api", "unhealthy")
    lab.docker.interrupt = True
    lab.ticks(2)
    with pytest.raises(KeyboardInterrupt):
        lab.ticks(1)
    assert lab.watchdog.incident["phase"] == "RECOVERING"
    assert lab.docker.stopped == ["scheduled-updates"]
    lab.restart()
    lab.docker.put("api", "healthy")
    lab.ticks(5)
    assert lab.docker.stopped == ["scheduled-updates"]
    assert lab.docker.started == ["scheduled-updates"]
    assert lab.watchdog.phase == "HEALTHY"
    lab.telegram.send.assert_not_called()


def test_expired_recovery_after_restart_fails_without_further_commands(lab):
    lab.docker.put("api", "unhealthy")
    lab.docker.interrupt = True
    lab.ticks(2)
    with pytest.raises(KeyboardInterrupt):
        lab.ticks(1)
    lab.clock.elapsed += 300
    lab.restart()
    lab.ticks(1)
    assert lab.watchdog.phase == "FAILED"
    assert lab.docker.started == []
    lab.telegram.send.assert_called_once()


def test_telegram_retry_is_persistent_and_never_restarts_again(lab):
    lab.telegram.send.return_value = ("retry", 120)
    fail_recovery(lab)
    lab.telegram.send.assert_called_once()
    lab.restart()
    lab.telegram.send.return_value = ("sent", 0)
    lab.ticks(12)
    assert lab.telegram.send.call_count == 2
    assert lab.watchdog.journal.state["outbox"][0]["state"] == "sent"
    assert len(lab.docker.stopped) == len(lab.services)


def test_telegram_unknown_delivery_after_restart_is_not_resent(lab):
    fail_recovery(lab)
    outbox = lab.watchdog.journal.state["outbox"]
    outbox[0]["state"] = "sending"
    lab.watchdog.journal.save()
    lab.restart()
    lab.ticks(6)
    assert lab.watchdog.journal.state["outbox"][0]["state"] == "uncertain"
    lab.telegram.send.assert_called_once()


def test_stabilization_rearms_after_ten_consecutive_minutes(lab):
    fail_recovery(lab)
    lab.docker.put("api", "healthy")
    lab.ticks(20)
    assert lab.watchdog.phase == "STABILIZING"
    lab.docker.put("db", "unhealthy")
    lab.ticks(1)
    assert lab.watchdog.phase == "FAILED"
    lab.docker.put("db", "healthy")
    lab.ticks(21)
    assert lab.watchdog.phase == "HEALTHY"
    lab.docker.put("api", "unhealthy")
    lab.ticks(3)
    assert lab.watchdog.phase == "RECOVERING"
    assert len(lab.docker.stopped) == 2 * len(lab.services)


def test_maintenance_suspends_recovery_after_restart(lab):
    lab.watchdog.journal.maintenance.touch()
    lab.docker.put("db", "exited")
    lab.restart()
    lab.ticks(12)
    assert lab.watchdog.phase == "MAINTENANCE"
    assert lab.docker.stopped == []
    lab.watchdog.journal.maintenance.unlink()
    lab.ticks(3)
    assert lab.watchdog.phase == "RECOVERING"


def docker_record(project, name, cid, *, oneoff="False", restarts=0, health="healthy"):
    return [cid, {
        "com.docker.compose.project": project, "com.docker.compose.service": name,
        "com.docker.compose.oneoff": oneoff,
    }, {
        "Running": True, "Restarting": False, "Status": "running", "Health": {"Status": health},
        "StartedAt": "2026-01-01T10:00:00.000000000Z",
    }, {"StartPeriod": 30_000_000_000, "Interval": 5_000_000_000, "Timeout": 1_000_000_000,
        "Retries": 3}, restarts]


def test_docker_matches_exact_project_services_and_revalidates_mutation(modules, monkeypatch):
    _, adapter = modules
    docker = adapter.Docker()
    docker.project = "compass-test"
    records = [
        docker_record("someone-else", "api", "foreign"),
        docker_record("compass-test", "etl", "etl"),
        docker_record("compass-test", "api", "temporary", oneoff="True"),
        docker_record("compass-test", "watchdog", "self"),
        docker_record("compass-test", "api", "correct"),
    ]
    calls = []

    def run(_action, *args, **_kwargs):
        calls.append(args)
        if args[0] == "ps":
            return "\n".join(f"{r[0]} {r[1]['com.docker.compose.service']}" for r in records)
        if args[0] == "inspect":
            return "\n".join(map(json.dumps, records))
        return ""

    monkeypatch.setattr(docker, "_run", run)
    services = docker.snapshot()
    assert services["api"].container == "correct"
    assert set(services) == set(adapter.SERVICES)
    assert all(services[key].status == "missing" for key in ("db", "valhalla", "scheduled-updates"))
    assert "label=com.docker.compose.project=compass-test" in calls[0]
    docker.stop("api", services["api"], 120)
    assert calls[-1] == ("stop", "correct")
    records[-1][0] = "replacement"
    with pytest.raises(adapter.DockerError, match="changed"):
        docker.stop("api", services["api"], 120)


def test_restart_counts_and_health_start_period(modules, monkeypatch):
    from datetime import UTC, datetime

    _, adapter = modules
    docker = adapter.Docker()
    docker.project = "compass-test"
    record = docker_record("compass-test", "db", "owned", health="starting")
    start = datetime(2026, 1, 1, 10, tzinfo=UTC).timestamp()
    monkeypatch.setattr(adapter.time, "time", lambda: start + 35)
    def run(_action, command, *_args, **_kwargs):
        return "owned db" if command == "ps" else json.dumps(record)

    monkeypatch.setattr(docker, "_run", run)
    assert docker.snapshot()["db"].status == "starting (grace)"
    monkeypatch.setattr(adapter.time, "time", lambda: start + 49)
    assert docker.snapshot()["db"].status == "starting (timeout)"
    record[-1] = 4
    assert docker.snapshot()["db"].status == "restart loop"


@pytest.mark.parametrize(("stage", "result"), [("connect", "retry"), ("post", "uncertain")])
def test_telegram_transport_distinguishes_unreachable_and_ambiguous(modules, monkeypatch,
                                                                  stage, result):
    watchdog, _ = modules
    connection = Mock()
    monkeypatch.setattr(watchdog, "HTTPSConnection", Mock(return_value=connection))
    if stage == "connect":
        connection.connect.side_effect = OSError("private diagnostic")
    else:
        connection.getresponse.side_effect = RemoteDisconnected()
    telegram = watchdog.Telegram({
        "WATCHDOG_TELEGRAM_BOT_TOKEN": "123:synthetic", "WATCHDOG_TELEGRAM_CHAT_ID": "-100",
    })
    assert telegram.send("failure") == (result, 0)
    connection.close.assert_called_once()


def test_configuration_errors_name_only_the_setting(modules):
    watchdog, _ = modules
    with pytest.raises(watchdog.ConfigError, match="WATCHDOG_CHECK_INTERVAL"):
        watchdog.Settings.load({"WATCHDOG_CHECK_INTERVAL": "0"})
    with pytest.raises(watchdog.ConfigError, match="WATCHDOG_TELEGRAM_CHAT_ID"):
        watchdog.Telegram({"WATCHDOG_TELEGRAM_BOT_TOKEN": "123:synthetic"})
