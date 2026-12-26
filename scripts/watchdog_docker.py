"""Compose-scoped Docker observations and recovery operations."""

import json
import os
import re
import subprocess
import time
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

# In start order. Replicas are not here: the balancers already work around a lost one.
SERVICES = ("db", "pgbouncer", "valkey", "valhalla", "valhalla-balancer", "api", "balancer",
            "scheduled-updates")
REQUIRES = {"api": ("db", "pgbouncer", "valkey"), "scheduled-updates": ("db", "valhalla")}
LABEL = "com.docker.compose."
ROOT = Path("/workspace")
INSPECT_FORMAT = (
    '[{{json .Id}},{{json .Config.Labels}},{{json .State}},'
    '{{json (index .Config "Healthcheck")}},{{.RestartCount}}]'
)


class DockerError(RuntimeError):
    """Sanitized diagnostic. Never propagate Compose output or command arguments."""


@dataclass(frozen=True)
class Service:
    status: str
    container: str = ""
    restarts: int = 0

    @property
    def ready(self):
        return self.status in {"healthy", "running"}

    @property
    def faulty(self):
        return not self.ready and self.status != "starting (grace)"


def seconds(value, default):
    return value / 1e9 if value else default


def container_status(state, probe, now, restarted):
    if state["Restarting"] or state["Status"] == "restarting" or restarted:
        return "restart loop"
    if not state["Running"] or state["Status"] != "running":
        return state["Status"] if state["Status"] in {
            "created", "exited", "dead", "paused", "removing"
        } else "not running"
    health = state.get("Health", {}).get("Status")
    if health in {"healthy", None}:
        return health or "running"
    started = datetime.fromisoformat(state["StartedAt"].replace("Z", "+00:00")).timestamp()
    age = now - started
    start_period = seconds(probe.get("StartPeriod"), 0)
    if health == "unhealthy":
        return "starting (grace)" if age < start_period else "unhealthy"
    budget = start_period + (seconds(probe.get("Interval"), 30)
                             + seconds(probe.get("Timeout"), 30)) * (probe.get("Retries") or 3)
    return "starting (grace)" if age < budget else "starting (timeout)"


class Docker:
    def __init__(self):
        self.previous = {}
        self.project = None
        self.deadline = float("inf")

    @contextmanager
    def budget(self, remaining):
        previous = self.deadline
        self.deadline = min(previous, time.monotonic() + remaining)
        try:
            yield
        finally:
            self.deadline = previous

    def _run(self, action, *args, timeout=12, env=None):
        timeout = min(timeout, self.deadline - time.monotonic())
        if timeout <= 0:
            raise DockerError(f"{action}: recovery time expired")
        try:
            return subprocess.run(
                ("docker", *args), timeout=timeout, env=env, stdin=subprocess.DEVNULL,
                capture_output=True, check=True, text=True,
            ).stdout
        except subprocess.TimeoutExpired as error:
            raise DockerError(f"{action}: Docker command timed out") from error
        except (OSError, subprocess.CalledProcessError) as error:
            raise DockerError(f"{action}: Docker command failed") from error

    def initialize(self):
        raw = self._run(
            "watchdog identity", "inspect", "--type", "container", "--format",
            "[{{json .Config.Labels}},{{json .Mounts}}]", os.environ["HOSTNAME"],
        )
        labels, mounts = json.loads(raw)
        project = labels.get(LABEL + "project", "")
        if not re.fullmatch(r"[a-z0-9][a-z0-9_-]*", project) or (
            labels.get(LABEL + "service") != "watchdog"
            or labels.get(LABEL + "oneoff", "").lower() != "false"
        ):
            raise DockerError("watchdog identity: expected a regular Compose watchdog service")
        for mount in mounts:
            if mount["Type"] == "bind" and mount["Destination"] == str(ROOT / "compose.yaml"):
                self.host_path = str(Path(mount["Source"]).parent)
                break
        else:
            raise DockerError("watchdog identity: deployment Compose mount missing")
        self.hostname = os.environ.get("WATCHDOG_HOSTNAME") or self._run(
            "host identification", "info", "--format", "{{.Name}}",
        ).strip()
        self.project = project

    def snapshot(self, *, sample=True):
        if self.project is None:
            self.initialize()
        listed = self._run(
            "list project containers", "ps", "-a", "--no-trunc",
            "--filter", f"label={LABEL}project={self.project}",
            "--filter", f"label={LABEL}oneoff=False",
            "--format", '{{.ID}} {{.Label "com.docker.compose.service"}}',
        )
        ids = [
            cid for line in listed.splitlines()
            for cid, _, service in [line.partition(" ")] if service in SERVICES
        ]
        services = {name: Service("missing") for name in SERVICES}
        # Docker combines label filters differently across endpoints. Revalidate each
        # result using inspected labels, including on every mutation path.
        if not ids:
            if sample:
                self.previous = services
            return services
        raw = self._run("inspect project containers", "inspect", "--type", "container",
                        "--format", INSPECT_FORMAT, *ids)
        now = time.time()
        for line in raw.splitlines():
            cid, labels, state, probe, restarts = json.loads(line)
            name = labels.get(LABEL + "service")
            if (
                name not in services or labels.get(LABEL + "project") != self.project
                or labels.get(LABEL + "oneoff", "").lower() != "false"
            ):
                continue
            if services[name].container:
                services[name] = Service("ambiguous", services[name].container)
                continue
            previous = self.previous.get(name)
            count = int(restarts)
            restarted = sample and previous is not None and (
                previous.container == cid and count > previous.restarts
            )
            status = container_status(state, probe or {}, now, restarted)
            services[name] = Service(status, cid, count)
        if sample:
            self.previous = services
        return services

    def _compose(self, action, *args, timeout=12):
        # The CLI reads private interpolation inputs from /workspace. The daemon
        # resolves bind mounts from the actual deployment path and the same project.
        return self._run(
            action, "compose", "--project-name", self.project,
            "--project-directory", self.host_path, "--env-file", str(ROOT / ".env"),
            "-f", str(ROOT / "compose.yaml"), "--profile", "routing", *args, timeout=timeout,
            env={
                "PATH": os.environ["PATH"],
                "DOCKER_HOST": "unix:///var/run/docker.sock",
                "COMPASS_HOST_REPOSITORY": self.host_path,
                "COMPASS_COMPOSE_SERVICES_FILE": str(ROOT / "compose.services.yaml"),
                "COMPASS_CONFIG_ENV_DIR": str(ROOT / "config/env"),
                "COMPASS_VERSION_FILE": os.environ["COMPASS_VERSION_FILE"],
            },
        )

    def verify_missing(self, names):
        if not names:
            return
        model = json.loads(self._compose("resolve deployment", "config", "--format", "json"))
        if model["name"] != self.project:
            raise DockerError("resolved deployment project mismatch")
        for name in names:
            service = model["services"][name]
            self._run(f"{name} local image", "image", "inspect", "--format", "{{.Id}}",
                      service["image"])
            for mount in service.get("volumes", []):
                if mount["type"] == "volume":
                    volume = model["volumes"][mount["source"]]["name"]
                    self._run(f"{name} existing volume", "volume", "inspect",
                              "--format", "{{.Name}}", volume)
            for key in service.get("networks", {}):
                network = model["networks"][key]["name"]
                self._run(f"{name} existing network", "network", "inspect",
                          "--format", "{{.Name}}", network)

    def stop(self, name, original, remaining):
        current = self.snapshot(sample=False)[name]
        if current == Service("missing") or current.status in {"created", "exited", "dead"}:
            return
        if (not original.container or current.container != original.container
                or current.status == "ambiguous"):
            raise DockerError(f"{name} changed during recovery")
        if current.status == "paused":
            self._run(f"unpause {name}", "unpause", current.container)
        # Never ask Docker to kill PostgreSQL. Bound the CLI wait independently.
        args = ("--timeout", "-1") if name == "db" else ()
        self._run(f"stop {name}", "stop", *args, current.container,
                  timeout=min(remaining, 75 if name == "db" else 45))

    def start(self, name, current, remaining):
        latest = self.snapshot(sample=False)[name]
        if latest.status == "ambiguous" or latest.container != current.container:
            raise DockerError(f"{name} changed during recovery")
        if latest.status in {"missing", "dead"}:
            self.verify_missing([name])
            if latest.status == "dead":
                self._run(f"remove dead {name}", "rm", latest.container)
            self._compose(
                f"create {name}", "up", "-d", "--no-deps", "--no-build",
                "--pull", "never", "--no-recreate", name, timeout=min(remaining, 30),
            )
        elif latest.status in {"created", "exited"}:
            self._run(f"start {name}", "start", latest.container, timeout=min(remaining, 30))
