#!/usr/bin/env python3
"""Persistent, single-attempt Compass stack watchdog."""

import argparse
import fcntl
import json
import logging
import os
import re
import signal
import sys
import time
from dataclasses import dataclass
from datetime import datetime
from enum import StrEnum
from http.client import HTTPException, HTTPSConnection
from pathlib import Path
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from watchdog_docker import SERVICES, Docker, DockerError

LOG = logging.getLogger("watchdog")
STATE_DIR = Path("/watchdog-state")
RECOVERY_ERRORS = (DockerError, KeyError, ValueError)


class ConfigError(ValueError):
    """Safe configuration diagnostics."""


class Phase(StrEnum):
    STARTUP = "STARTUP"
    HEALTHY = "HEALTHY"
    DEGRADED = "DEGRADED"
    RECOVERING = "RECOVERING"
    FAILED = "FAILED"
    STABILIZING = "STABILIZING"
    MAINTENANCE = "MAINTENANCE"


def integer(env, name, default, minimum=1):
    raw = env.get(name, str(default))
    if not re.fullmatch(r"[0-9]{1,6}", raw) or int(raw) < minimum:
        raise ConfigError(f"{name} must be an integer >= {minimum}")
    return int(raw)


@dataclass(frozen=True)
class Settings:
    enabled: bool
    interval: int
    startup_grace: int
    failures: int
    timeout: int
    successes: int
    stabilization: int
    timezone: ZoneInfo

    @classmethod
    def load(cls, env):
        enabled = env.get("WATCHDOG_ENABLED", "true").lower()
        if enabled not in {"true", "false"}:
            raise ConfigError("WATCHDOG_ENABLED must be true or false")
        try:
            timezone = ZoneInfo(env.get("WATCHDOG_TZ", "Europe/Rome"))
        except (ValueError, ZoneInfoNotFoundError):
            raise ConfigError("WATCHDOG_TZ must be an available IANA timezone") from None
        settings = cls(
            enabled == "true", integer(env, "WATCHDOG_CHECK_INTERVAL", 30),
            integer(env, "WATCHDOG_STARTUP_GRACE_PERIOD", 180, 0),
            integer(env, "WATCHDOG_FAILURE_THRESHOLD", 3),
            integer(env, "WATCHDOG_RECOVERY_TIMEOUT", 300),
            integer(env, "WATCHDOG_SUCCESS_THRESHOLD", 3),
            integer(env, "WATCHDOG_STABILIZATION_PERIOD", 600), timezone,
        )
        if (settings.successes - 1) * settings.interval >= settings.timeout:
            raise ConfigError(
                "WATCHDOG_RECOVERY_TIMEOUT must allow WATCHDOG_SUCCESS_THRESHOLD checks"
            )
        return settings


class Telegram:
    def __init__(self, env):
        self.token = env.get("WATCHDOG_TELEGRAM_BOT_TOKEN", "")
        self.chat = env.get("WATCHDOG_TELEGRAM_CHAT_ID", "")
        if self.token or self.chat:
            if not re.fullmatch(r"[0-9]+:[A-Za-z0-9_-]+", self.token):
                raise ConfigError("WATCHDOG_TELEGRAM_BOT_TOKEN missing or invalid")
            if not re.fullmatch(r"-?[0-9]+|@[A-Za-z0-9_]+", self.chat):
                raise ConfigError("WATCHDOG_TELEGRAM_CHAT_ID missing or invalid")

    def send(self, message):
        """Return (result, retry delay). Never log raw responses or exceptions."""
        connection = HTTPSConnection("api.telegram.org", timeout=5)
        try:
            try:
                connection.connect()
            except (OSError, HTTPException):
                return "retry", 0
            try:
                connection.request(
                    "POST", f"/bot{self.token}/sendMessage",
                    json.dumps({"chat_id": self.chat, "text": message}),
                    {"Content-Type": "application/json"},
                )
                with connection.getresponse() as response:
                    payload = response.read(8192)
                    status = response.status
            except (OSError, HTTPException):
                return "uncertain", 0
            try:
                result = json.loads(payload)
                if result.get("ok") is True and status == 200:
                    return "sent", 0
                if status == 429 or result.get("ok") is False and status >= 500:
                    retry = result.get("parameters", {}).get("retry_after", 0)
                    return "retry", retry if isinstance(retry, int) else 0
            except (ValueError, AttributeError):
                return ("retry" if status == 429 else "uncertain"), 0
            return ("rejected" if 400 <= status < 500 else "uncertain"), 0
        finally:
            connection.close()


class Journal:
    def __init__(self, directory):
        self.directory = directory
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.file = directory / "incident.json"
        self.maintenance = directory / "maintenance"
        self.lock = (directory / "watchdog.lock").open("a")
        fcntl.flock(self.lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        self.state = {
            "incident": None, "outbox": [],
        } if not self.file.exists() else json.loads(self.file.read_text())
        if set(self.state) != {"incident", "outbox"} or not isinstance(self.state["outbox"], list):
            raise ValueError("invalid incident journal")

    def save(self):
        candidate = self.file.with_suffix(".tmp")
        with candidate.open("w") as stream:
            json.dump(self.state, stream)
            stream.flush()
            os.fsync(stream.fileno())
        candidate.replace(self.file)
        fd = os.open(self.directory, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def status_text(snapshot):
    return ", ".join(f"{name}={item.status}" for name, item in snapshot.items())


class Watchdog:
    def __init__(self, settings, journal, docker, telegram,
                 monotonic=time.monotonic, wall=time.time):
        self.settings = settings
        self.journal = journal
        self.docker = docker
        self.telegram = telegram
        self.monotonic = monotonic
        self.wall = wall
        self.grace_until = monotonic() + settings.startup_grace
        self.phase = Phase.STARTUP
        self.failures = {}
        self.stable_since = None
        self.successes = 0
        self.last_poll = None
        self.last_status = None
        self.deadline = None
        for notice in journal.state["outbox"]:
            if notice["state"] == "sending":
                notice["state"] = "uncertain"
                journal.save()
                LOG.warning("Telegram delivery interrupted with unknown outcome")

    @property
    def incident(self):
        return self.journal.state["incident"]

    def transition(self, phase):
        if phase != self.phase:
            LOG.info("%s -> %s", self.phase, phase)
            self.phase = phase

    def clear_observations(self):
        self.failures.clear()
        self.stable_since = None
        self.successes = 0

    def tick(self):
        now = self.monotonic()
        if self.last_poll is not None and now - self.last_poll > self.settings.interval * 2:
            self.clear_observations()
        self.last_poll = now
        snapshot = None
        try:
            snapshot = self.docker.snapshot()
            summary = status_text(snapshot)
        except RECOVERY_ERRORS as error:
            detail = str(error) if isinstance(error, DockerError) else "invalid Docker response"
            summary = f"Docker observations unavailable ({detail})"
            self.clear_observations()
        if summary != self.last_status:
            LOG.info("Services: %s", summary)
            self.last_status = summary

        if self.journal.maintenance.exists():
            if self.incident and self.incident["phase"] == Phase.RECOVERING:
                self.fail(snapshot, "recovery interrupted by maintenance")
            self.clear_observations()
            self.transition(Phase.MAINTENANCE)
            return
        if self.phase == Phase.MAINTENANCE:
            self.grace_until = now + self.settings.startup_grace
        if self.incident and self.incident["phase"] == Phase.RECOVERING:
            self.transition(Phase.RECOVERING)
            self.recover(snapshot)
        elif self.incident:
            if snapshot and all(item.ready for item in snapshot.values()):
                if self.stable_since is None:
                    self.stable_since = now
                self.transition(Phase.STABILIZING)
                if now - self.stable_since >= self.settings.stabilization:
                    LOG.info("Stack stable for %s seconds; autohealing rearmed",
                             self.settings.stabilization)
                    self.finish()
            else:
                self.stable_since = None
                self.transition(Phase.FAILED)
        elif now < self.grace_until:
            self.transition(Phase.STARTUP)
        else:
            self.observe(snapshot)
        if self.phase != Phase.RECOVERING:
            self.deliver()

    def observe(self, snapshot):
        if snapshot is None:
            self.transition(Phase.DEGRADED)
            return
        all_ready = all(item.ready for item in snapshot.values())
        self.transition(Phase.HEALTHY if all_ready else Phase.DEGRADED)
        for name, item in snapshot.items():
            previous_id, count = self.failures.get(name, (None, 0))
            self.failures[name] = (
                item.container, (count if item.container == previous_id else 0) + 1
            ) if item.faulty else (item.container, 0)
        causes = {
            name: snapshot[name].status for name, (_, count) in self.failures.items()
            if count >= self.settings.failures
        }
        if not causes or self.journal.maintenance.exists():
            return
        try:
            current = self.docker.snapshot(sample=False)
        except RECOVERY_ERRORS:
            self.clear_observations()
            return
        if any(current[name].container != item.container for name, item in snapshot.items()):
            self.clear_observations()
            return
        causes = {
            name: status for name, status in causes.items()
            if current[name].faulty or status == "restart loop"
        }
        if not causes or self.journal.maintenance.exists():
            return
        self.journal.state["incident"] = {
            "phase": Phase.RECOVERING, "causes": causes, "errors": [],
            "deadline": self.wall() + self.settings.timeout,
            "issued_starts": [], "stop_completed": False,
        }
        self.deadline = self.monotonic() + self.settings.timeout
        self.journal.save()  # The single attempt is consumed before any mutation.
        self.transition(Phase.RECOVERING)
        LOG.warning("Coordinated recovery attempt 1/1 for %s", causes)
        try:
            if any(item.status == "ambiguous" for item in snapshot.values()):
                raise DockerError("multiple regular containers for a monitored service")
            with self.docker.budget(self.remaining()):
                missing = [name for name, item in snapshot.items() if not item.container]
                self.docker.verify_missing(missing)
        except RECOVERY_ERRORS as error:
            message = str(error) if isinstance(error, DockerError) else "invalid deployment config"
            self.fail(snapshot, message)
            return
        for name in reversed(SERVICES):
            if self.journal.maintenance.exists() or self.remaining() <= 0:
                return
            try:
                with self.docker.budget(self.remaining()):
                    self.docker.stop(name, snapshot[name], self.remaining())
            except DockerError as error:
                self.record_error(str(error))
                # Do not stop a dependency when its dependent could still be active.
                break
        self.incident["stop_completed"] = True
        self.journal.save()
        self.recover(None)

    def remaining(self):
        if self.deadline is None:
            self.deadline = self.monotonic() + min(
                self.settings.timeout, max(0, self.incident["deadline"] - self.wall())
            )
        return self.deadline - self.monotonic()

    def record_error(self, message):
        LOG.warning("%s", message)
        self.incident["errors"].append(message)
        self.journal.save()

    def recover(self, snapshot):
        if self.remaining() <= 0:
            self.fail(snapshot, "recovery verification timeout")
            return
        if self.journal.maintenance.exists():
            return
        if not self.incident["stop_completed"]:
            self.incident["stop_completed"] = True
            self.record_error("watchdog interrupted during stop phase; resuming startup only")
        if snapshot is None:
            try:
                with self.docker.budget(self.remaining()):
                    snapshot = self.docker.snapshot(sample=False)
            except RECOVERY_ERRORS:
                self.successes = 0
                return
        if all(item.ready for item in snapshot.values()):
            self.successes += 1
            LOG.info("Recovery health check %s/%s passed", self.successes, self.settings.successes)
            if self.successes >= self.settings.successes:
                LOG.info("Coordinated recovery succeeded")
                self.finish()
            return
        self.successes = 0
        for name in SERVICES:
            if name in self.incident["issued_starts"] or snapshot[name].status not in {
                "missing", "created", "exited", "dead",
            }:
                continue
            if name in {"api", "scheduled-updates"} and not snapshot["db"].ready:
                continue
            if name == "api" and not snapshot["valkey"].ready:
                continue
            if name == "scheduled-updates" and not snapshot["valhalla"].ready:
                continue
            if self.journal.maintenance.exists() or self.remaining() <= 0:
                return
            self.incident["issued_starts"].append(name)
            self.journal.save()
            try:
                with self.docker.budget(self.remaining()):
                    self.docker.start(name, snapshot[name], self.remaining())
            except RECOVERY_ERRORS as error:
                message = str(error) if isinstance(error, DockerError) else f"invalid {name} config"
                self.record_error(message)

    def finish(self):
        self.journal.state["incident"] = None
        self.journal.save()
        self.deadline = None
        self.clear_observations()
        self.transition(Phase.HEALTHY)

    def fail(self, snapshot, reason):
        self.incident["phase"] = Phase.FAILED
        self.incident["errors"].append(reason)
        moment = datetime.fromtimestamp(self.wall(), self.settings.timezone)
        causes = "\n".join(
            f"🔴 {name} — {status}" for name, status in self.incident["causes"].items()
        )
        snapshot = snapshot or {}
        results = "\n".join(
            f"{'🟢' if item and item.ready else '🔴'} {name} — {item.status if item else 'unknown'}"
            for name in SERVICES for item in [snapshot.get(name)]
        )
        errors = "\n".join(self.incident["errors"])
        message = (
            f"🚨 COMPASS — AUTOHEALING FAILED\n\n"
            f"Project: {self.docker.project}\n🖥 Host: {self.docker.hostname}\n"
            f"🕐 {moment:%d/%m/%Y %H:%M:%S %Z} ({self.settings.timezone.key})\n\n"
            f"Anomaly:\n{causes}\n\nCoordinated recovery attempt: 1/1 consumed\n\n"
            f"Current status:\n{results}\n\n{errors}\n\n"
            "⚠️ Automatic recovery failed. Further restarts suspended. Manual intervention required."
        )
        self.journal.state["outbox"].append({
            "message": message, "state": "pending", "attempts": 0, "next": self.wall(),
        })
        self.journal.save()
        LOG.error("Coordinated recovery failed: %s; further restarts blocked", reason)
        self.transition(Phase.FAILED)

    def deliver(self):
        if not self.telegram.token:
            return
        for notice in self.journal.state["outbox"]:
            if notice["state"] == "pending":
                if self.wall() < notice["next"]:
                    break
                notice["state"] = "sending"
                self.journal.save()
                result, delay = self.telegram.send(notice["message"])
                if result == "retry":
                    notice["attempts"] += 1
                    backoff = min(3600, 60 * 2 ** min(6, notice["attempts"] - 1))
                    wait = max(backoff, delay)
                    notice.update(state="pending", next=self.wall() + wait)
                    LOG.warning("Telegram temporarily unavailable; retry in %ss", wait)
                else:
                    notice["state"] = result
                    LOG.log(logging.INFO if result == "sent" else logging.WARNING,
                            "Telegram notification: %s", result)
                self.journal.save()
                break


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", nargs="?", default="serve",
                        choices=("serve", "status", "maintenance", "reset", "telegram-test"))
    parser.add_argument("setting", nargs="?", choices=("on", "off"))
    args = parser.parse_args()
    if (args.command == "maintenance") != (args.setting is not None):
        parser.error("maintenance requires on or off")
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    os.umask(0o077)
    maintenance = STATE_DIR / "maintenance"
    if args.command == "maintenance":
        STATE_DIR.mkdir(mode=0o700, parents=True, exist_ok=True)
        if args.setting == "on":
            maintenance.touch()
        else:
            maintenance.unlink(missing_ok=True)
        print(f"Maintenance {args.setting}")
        return
    if args.command == "status":
        file = STATE_DIR / "incident.json"
        state = json.loads(file.read_text()) if file.exists() else {"incident": None, "outbox": []}
        print(json.dumps({
            "maintenance": maintenance.exists(), "incident": state["incident"],
            "notification_states": [notice["state"] for notice in state["outbox"]],
        }, indent=2))
        return
    if args.command == "reset":
        if not maintenance.exists():
            raise ConfigError("enable maintenance before resetting the incident")
        journal = Journal(STATE_DIR)
        journal.state["incident"] = None
        journal.save()
        print("Incident reset; maintenance remains active")
        return
    settings = Settings.load(os.environ)
    telegram = Telegram(os.environ)
    if args.command == "telegram-test":
        if not telegram.token:
            raise ConfigError("configure WATCHDOG_TELEGRAM_BOT_TOKEN and WATCHDOG_TELEGRAM_CHAT_ID")
        result, _ = telegram.send("Compass watchdog — test Telegram (no recovery triggered)")
        print(f"Telegram test: {result}")
        sys.exit(result != "sent")
    def stop(_signal, _frame):
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    LOG.info("Startup %s; Telegram=%s", settings, "configured" if telegram.token else "disabled")
    if settings.enabled and not telegram.token:
        LOG.warning("Telegram credentials absent; failures will be queued locally")
    if not settings.enabled:
        while True:
            signal.pause()
    watchdog = Watchdog(settings, Journal(STATE_DIR), Docker(), telegram)
    while True:
        watchdog.tick()
        next_poll = time.monotonic() + settings.interval
        if watchdog.phase == Phase.RECOVERING:
            next_poll = min(next_poll, time.monotonic() + max(0, watchdog.remaining()))
        time.sleep(max(0, next_poll - time.monotonic()))


if __name__ == "__main__":
    try:
        main()
    except BlockingIOError:
        sys.exit("Watchdog state is locked by the running service")
    except ConfigError as error:
        sys.exit(str(error))
    except (OSError, ValueError, KeyError, TypeError):
        sys.exit("Watchdog startup/state error; check configuration and persistent state")
