#!/usr/bin/env python3
"""Container-owned scheduled Docker jobs, using Europe/Rome wall-clock time."""

from __future__ import annotations

import argparse
import fcntl
import json
import os
import re
import signal
import socket
import stat
import subprocess
import sys
import time
import uuid
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, suppress
from datetime import UTC, datetime, timedelta
from pathlib import Path
from threading import Event, local
from zoneinfo import ZoneInfo

ROOT = Path(os.environ.get("COMPASS_REPOSITORY", Path(__file__).resolve().parents[1]))
STATE = Path(os.environ.get("COMPASS_UPDATE_STATE", ROOT / ".scheduled-updates"))


SHUTDOWN = Event()
SHUTDOWN_BUDGET = 25.0
POLL_SECONDS = 0.2
shutdown_deadline = float("inf")
command_context = local()


class ShutdownRequested(Exception):
    """The scheduler is draining and ordinary jobs must unwind."""


def request_shutdown(_signal: int, _frame: object) -> None:
    global shutdown_deadline
    if shutdown_deadline == float("inf"):
        # Signal handlers may interrupt the main thread while it holds Event's lock.
        shutdown_deadline = time.monotonic() + SHUTDOWN_BUDGET


def shutdown_requested() -> bool:
    if shutdown_deadline != float("inf") and not SHUTDOWN.is_set():
        SHUTDOWN.set()
    return SHUTDOWN.is_set()


def check_shutdown() -> None:
    if shutdown_requested() and not getattr(command_context, "cleanup", False):
        raise ShutdownRequested


@contextmanager
def cleanup_commands():
    """Allow only existing rollback and cleanup work to use the remaining budget."""
    previous = getattr(command_context, "cleanup", False)
    command_context.cleanup = True
    try:
        yield
    finally:
        command_context.cleanup = previous


def interruptible_wait(seconds: float) -> None:
    deadline = time.monotonic() + seconds
    while not shutdown_requested():
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return
        SHUTDOWN.wait(min(POLL_SECONDS, remaining))
    raise ShutdownRequested


def stop_owned_container(name: str) -> None:
    # Docker containers are daemon-owned siblings. Cancelling the attached CLI
    # alone cannot stop them. Only target this invocation's unique name.
    with cleanup_commands():
        try:
            stop_deadline = time.monotonic() + 8
            for _ in range(3):
                try:
                    # Bound the CLI wait without asking the daemon to escalate to SIGKILL.
                    run("docker", "stop", "--signal", "SIGTERM", "--timeout", "-1", name,
                        deadline=stop_deadline)
                    break
                except subprocess.CalledProcessError:
                    # A stop can race --rm or a create request already sent to Docker.
                    continue
            else:
                if not run("docker", "ps", "-aq", "--filter", f"name=^/{name}$"):
                    return
            with suppress(subprocess.CalledProcessError):
                run("docker", "rm", name)
            if run("docker", "ps", "-aq", "--filter", f"name=^/{name}$"):
                print(f"Could not stop scheduler job container {name}", flush=True)
        except (OSError, ShutdownRequested, subprocess.CalledProcessError):
            print(f"Could not verify shutdown of scheduler job container {name}", flush=True)


def run(*args: str, env: dict[str, str] | None = None, capture: bool = True,
        owned_container: str | None = None, deadline: float = float("inf")) -> str:
    check_shutdown()
    if time.monotonic() >= min(deadline, shutdown_deadline):
        raise ShutdownRequested
    process = subprocess.Popen(
        args, cwd=ROOT, env=env, text=True, start_new_session=True,
        stdout=subprocess.PIPE if capture else None,
    )
    try:
        while True:
            check_shutdown()
            remaining = min(deadline, shutdown_deadline) - time.monotonic()
            if remaining <= 1:
                raise ShutdownRequested
            try:
                output, _ = process.communicate(timeout=min(POLL_SECONDS, remaining - 1))
            except subprocess.TimeoutExpired:
                continue
            check_shutdown()
            if process.returncode:
                raise subprocess.CalledProcessError(process.returncode, args, output=output)
            return (output or "").strip()
    except ShutdownRequested:
        with suppress(ProcessLookupError):
            os.killpg(process.pid, signal.SIGTERM)
        with suppress(subprocess.TimeoutExpired):
            process.communicate(timeout=min(0.5, max(0, shutdown_deadline - time.monotonic())))
        if owned_container is not None:
            stop_owned_container(owned_container)
        raise
    finally:
        if process.stdout is not None:
            process.stdout.close()


def compose(*args: str, capture: bool | None = None) -> str:
    owned_container = None
    if args[0] == "run" and "--rm" in args:
        owned_container = f"compass-scheduled-job-{uuid.uuid4().hex}"
        args = ("run", "--name", owned_container, *args[1:])
    return run(
        "docker",
        "compose",
        "--project-directory",
        os.environ.get("COMPASS_HOST_REPOSITORY", str(ROOT)),
        "--env-file",
        str(ROOT / ".env"),
        "-f",
        str(ROOT / "compose.yaml"),
        "--profile",
        "routing",
        "--profile",
        "jobs",
        "--profile",
        "routing-build",
        "--profile",
        "offline-build",
        "--profile",
        "replicas",
        *args,
        env=dict(
            os.environ,
            COMPASS_COMPOSE_SERVICES_FILE=str(ROOT / "compose.services.yaml"),
            COMPASS_CONFIG_ENV_DIR=str(ROOT / "config" / "env"),
        ),
        capture=(args[0] == "ps") if capture is None else capture,
        owned_container=owned_container,
    )


def update_cng() -> None:
    compose("run", "--rm", "--no-deps", "etl", "cng")


def refresh_osm_for_graph() -> None:
    try:
        compose("run", "--rm", "--no-deps", "etl", "osm-cache")
    except subprocess.CalledProcessError:
        print("Geofabrik refresh failed; using the last available graph input",
              flush=True)


def ensure_image(service: str) -> None:
    """Build a local image that is missing, for example after `docker image prune -a`."""
    config = json.loads(compose("config", "--format", "json", capture=True))
    definition = config["services"][service]
    image = definition["image"]
    # An empty list means a missing image; a daemon failure raises instead.
    if run("docker", "image", "ls", "--quiet", image):
        return
    build = definition["build"]
    # Compose names the context by its path on the host. Only this folder is mounted here.
    context = ROOT / Path(build["context"]).relative_to(os.environ["COMPASS_HOST_REPOSITORY"])
    if not (context / "Dockerfile").is_file():
        raise RuntimeError(f"{image} is missing and {context} is not mounted; recreate the "
                           f"scheduler or run `docker compose build {service}` on the host")
    print(f"Image {image} is missing: building it", flush=True)
    arguments = [part for name, value in build.get("args", {}).items()
                 for part in ("--build-arg", f"{name}={value}")]
    # This image has no buildx plugin; the Dockerfile needs no BuildKit feature.
    run("docker", "build", "--tag", image, *arguments, str(context),
        env=dict(os.environ, DOCKER_BUILDKIT="0"), capture=False)
    print(f"Image {image} built", flush=True)


def update_offline_assets() -> datetime:
    # The only image that no permanent container keeps from being pruned.
    ensure_image("offline-assets")
    refresh_osm_for_graph()
    # Streets and localities come from the same snapshot as the graph; reused when current.
    compose("run", "--rm", "--no-deps", "etl", "offline-streets")
    slot = offline_slot(datetime.now(UTC))
    compose("run", "--rm", "--no-deps", "-T", "offline-assets", "--date", slot.strftime("%d%m%Y"))
    return slot


def update_enforcement() -> None:
    import_error = None
    try:
        compose("run", "--rm", "--no-deps", "etl", "enforcement")
    except subprocess.CalledProcessError as error:
        import_error = error
        print("Enforcement import failed; associating retained inventory to the active graph",
              flush=True)
    compose("run", "--rm", "--no-deps", "etl", "enforcement-associate", "--all", "--limit", "500")
    if import_error is not None:
        # Association recovery is not a successful source refresh.
        raise import_error


def dataset(action: str, generation: str | None = None) -> dict:
    args = ("--generation", generation) if generation is not None else ()
    output = compose("run", "--rm", "--no-deps", "-T", "valhalla-config", action, *args,
                     capture=True)
    return json.loads(output) if output.strip() else {}


def wait_healthy(container: str, timeout: int = 600) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        state = json.loads(run("docker", "inspect", "--format", "{{json .State}}", container))
        if state.get("Health", {}).get("Status") == "healthy":
            return
        if not state.get("Running"):
            raise RuntimeError("Candidate routing service exited")
        interruptible_wait(5)
    raise TimeoutError("Routing health check timed out")


def probe_route(container: str) -> None:
    probe = os.environ.get(
        "COMPASS_MAP_PROBE_LOCATIONS",
        '[{"lat":45.4642,"lon":9.1900},{"lat":45.4857,"lon":9.2045}]',
    )
    payload = json.dumps({"locations": json.loads(probe), "costing": "auto"})
    response = json.loads(run("docker", "exec", container, "curl", "--fail", "--silent",
                              "--show-error", "--max-time", "60",
                              "-H", "Content-Type: application/json", "--data", payload,
                              "http://127.0.0.1:8002/route"))
    if response.get("trip", {}).get("status") != 0:
        raise RuntimeError("Graph failed routing validation")


def routers() -> list[str]:
    """The main router, then the replicas that exist on this host."""
    services = set(compose("ps", "-a", "--format", "{{.Service}}").split())
    return ["valhalla", *sorted(name for name in services if re.fullmatch(r"valhalla-\d+", name))]


def restart_router(*, verify: bool = True) -> None:
    """Recreate one router at a time: the others keep answering through the balancer."""
    for service in routers():
        compose("up", "-d", "--no-deps", "--force-recreate", service)
        if verify:
            current = compose("ps", "-q", service)
            wait_healthy(current)
            probe_route(current)


def activate_graph(generation: str, old_state: dict, *, restart: bool = True) -> None:
    candidate = f"compass-map-check-{uuid.uuid4().hex[:12]}"
    activation_attempted = False
    confirmed = False
    try:
        compose("run", "-d", "--name", candidate, "--no-deps", "valhalla",
                "serve", "--generation", generation)
        wait_healthy(candidate)
        probe_route(candidate)
        # Set this before the command: the manifest may be committed even if CLI output fails.
        activation_attempted = True
        dataset("activate", generation)
        if restart:
            restart_router()
        dataset("confirm", generation)
        confirmed = True
        print(f"Map activated: {generation}; previous={old_state['active']}", flush=True)
    except BaseException:
        with cleanup_commands():
            if activation_attempted:
                state = dataset("status")
                # If confirm succeeded but its response was lost, never undo a confirmed activation.
                confirmed = state["active"] == generation and "pending" not in state
                if state["active"] == generation and "pending" in state:
                    dataset("abort", generation)
                    if not restart:
                        pass  # Import preparation must leave the existing deployment untouched.
                    elif old_state["active"] is not None:
                        restart_router(verify=not shutdown_requested())
                    elif shutdown_requested():
                        compose("stop", "--timeout", "-1", *routers())
                    else:
                        compose("stop", *routers())
        raise
    finally:
        with cleanup_commands():
            if shutdown_requested():
                stop_owned_container(candidate)
            else:
                run("docker", "rm", "-f", candidate)
    if confirmed:
        dataset("prune")


def update_map() -> None:
    # recover also adopts an existing flat volume, without changing .env or copying its files.
    refresh_osm_for_graph()
    old_state = dataset("recover")
    generation = f"map-{datetime.now(UTC):%Y%m%dT%H%M%SZ}-{uuid.uuid4().hex[:12]}"
    publish_graph(generation, old_state, lambda: compose(
        "run", "--rm", "--no-deps", "valhalla-tiles", "build", "--generation", generation,
    ))


def sync_map() -> None:
    """Copy the graph that another host has confirmed, instead of building one here."""
    old_state = dataset("recover")
    generation = dataset("source")["generation"]
    if generation == old_state["active"]:
        print(f"Map already current: {generation}", flush=True)
        return
    # After a rollback on the other host, its graph may still be here as the previous one.
    publish_graph(generation, old_state, lambda: (
        None if generation == old_state["previous"] else dataset("fetch", generation)
    ))


def publish_graph(generation: str, old_state: dict, prepare: Callable[[], object]) -> None:
    try:
        prepare()
        activate_graph(generation, old_state)
    except ShutdownRequested:
        raise
    except BaseException:
        state = dataset("status")
        if "pending" not in state and generation not in (state["active"], state["previous"]):
            dataset("discard", generation)
        raise


def import_map(source_volume: str | None = None) -> None:
    state = dataset("recover")
    if state["active"] is not None:
        print("Dataset store already initialized; nothing copied or replaced", flush=True)
        return
    if source_volume is None:
        current = compose("ps", "-a", "-q", "valhalla")
        if not current:
            raise RuntimeError("No existing router; specify map-import --source-volume NAME")
        mounts = json.loads(run("docker", "inspect", "--format", "{{json .Mounts}}", current))
        sources = [m["Name"] for m in mounts
                   if m.get("Type") == "volume" and m.get("Destination") == "/custom_files"]
        if len(sources) != 1:
            raise RuntimeError("Cannot identify source volume; specify --source-volume NAME")
        source_volume = sources[0]
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]+", source_volume):
        raise ValueError("Invalid Docker volume name")
    if source_volume == "compass_valhalla_datasets":
        raise ValueError("Source is the new store; specify the old volume with --source-volume")
    # Inspect first: Docker must not silently create an empty volume for a misspelled source.
    run("docker", "volume", "inspect", source_volume)
    generation = f"map-import-{uuid.uuid4().hex[:12]}"
    print(f"Copying {source_volume} read-only into compass_valhalla_datasets", flush=True)
    try:
        compose("run", "--rm", "--no-deps", "-T", "--volume", f"{source_volume}:/legacy:ro",
                "valhalla-config", "import", "--generation", generation)
        # Probe the copy and publish it for the next deployment. Do not recreate the old router.
        activate_graph(generation, state, restart=False)
    except ShutdownRequested:
        raise
    except BaseException:
        current_state = dataset("status")
        if "pending" not in current_state and generation not in (
            current_state["active"], current_state["previous"],
        ):
            dataset("discard", generation)
        raise
    print("Import verified; recreate valhalla to use the permanent store. Old volume retained.",
          flush=True)


def rollback_map() -> None:
    state = dataset("recover")
    if state["previous"] is None:
        raise RuntimeError("No previous graph available")
    activate_graph(state["previous"], state)
    compose("run", "--rm", "--no-deps", "etl", "enforcement-associate", "--all", "--limit", "500")


def execute(job: str, source_volume: str | None = None) -> None:
    check_shutdown()
    STATE.mkdir(mode=0o700, exist_ok=True)
    # Map activation and association must not race, including manual scheduler runs.
    routing_jobs = {"map", "map-import", "map-rollback", "map-sync", "enforcement"}
    lock_name = "routing-maintenance" if job in routing_jobs else job
    with (STATE / f"{lock_name}.lock").open("w") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            print("Update already running; skipped", flush=True)
            return
        jobs = ("map", "enforcement") if job == "map" else (job,)
        actions = {"map": update_map, "map-rollback": rollback_map, "cng": update_cng,
                   "offline-assets": update_offline_assets,
                   "enforcement": update_enforcement,
                   "map-sync": sync_map,
                   "map-import": lambda: import_map(source_volume)}
        errors = []
        for current in jobs:
            check_shutdown()
            print(f"{current} update started at {datetime.now(UTC).isoformat()}", flush=True)
            try:
                if current in {"map", "offline-assets"}:
                    # Queue expensive builds instead of skipping the daily map refresh.
                    # A third worker keeps CNG responsive while one build waits for the other.
                    with (STATE / "graph-build.lock").open("a") as build_lock:
                        print(f"{current} waiting for graph build slot", flush=True)
                        while True:
                            check_shutdown()
                            try:
                                fcntl.flock(build_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                                break
                            except BlockingIOError:
                                interruptible_wait(0.25)
                        check_shutdown()
                        completed_slot = actions[current]()
                else:
                    actions[current]()
                timestamp = datetime.now(UTC).isoformat() + "\n"
                write_state(f"{current}.last-success", timestamp)
                if current == "offline-assets":
                    slot = completed_slot.astimezone(UTC).isoformat()
                    write_state("offline-packages.last-success", slot + "\n")
            except ShutdownRequested:
                raise
            except Exception as error:
                # A RuntimeError here is our own message; other errors were logged by their command.
                detail = str(error) if isinstance(error, RuntimeError) else type(error).__name__
                print(f"{current} update failed: {detail}; see job logs", flush=True)
                errors.append(error)
        if errors:
            raise errors[0]


def offline_slot(now: datetime) -> datetime:
    local = now.astimezone(ZoneInfo("Europe/Rome"))
    sunday = local.date() - timedelta(days=(local.weekday() + 1) % 7)
    slot = local.replace(year=sunday.year, month=sunday.month, day=sunday.day,
                         hour=1, minute=0, second=0, microsecond=0)
    return slot if slot <= local else slot - timedelta(weeks=1)


def offline_due(now: datetime) -> bool:
    if os.environ.get("GRAPH_SOURCE_URL"):
        return False  # The host that builds the graphs also builds these packages.
    slot = offline_slot(now).astimezone(UTC)
    try:
        recorded = (STATE / "offline-packages.last-success").read_text().strip()
        success = datetime.fromisoformat(recorded)
        if success >= slot:
            return False
    except (OSError, ValueError, TypeError):
        pass
    marker = STATE / "offline-assets.last-attempt-slot"
    try:
        since_attempt = now.timestamp() - marker.stat().st_mtime
        return marker.read_text() != slot.isoformat() or since_attempt >= 1800
    except FileNotFoundError:
        return True


def due_jobs(now: datetime) -> list[tuple[str, str]]:
    local = now.astimezone(ZoneInfo("Europe/Rome"))
    if local.minute != 0:
        return []
    slot = local.strftime("%Y-%m-%dT%H")
    if os.environ.get("GRAPH_SOURCE_URL"):
        return [("map-sync", slot)]
    if local.hour == 3:
        return [("map", slot)]
    if 7 <= local.hour <= 20:
        return [("cng", slot)]
    return []


def check_docker_connection() -> None:
    path = Path("/var/run/docker.sock")
    try:
        mode = path.stat().st_mode
    except FileNotFoundError as error:
        raise RuntimeError(
            "Docker socket missing; check COMPASS_DOCKER_SOCKET bind source"
        ) from error
    if not stat.S_ISSOCK(mode):
        raise RuntimeError("/var/run/docker.sock is not a Unix socket; correct the bind source")
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(5)
            client.connect(str(path))
    except PermissionError as error:
        raise RuntimeError(
            "Docker socket access denied; check daemon/user-namespace permissions"
        ) from error
    except OSError as error:
        raise RuntimeError(
            "Docker socket connection failed; check daemon and socket path, then recreate "
            "scheduled-updates to refresh its bind mount"
        ) from error
    try:
        run("docker", "version", "--format", "{{.Server.Version}}")
    except subprocess.CalledProcessError as error:
        raise RuntimeError("Docker API check failed; inspect the Docker CLI error above") from error


def validate_dataset_compose() -> None:
    """Reject mixed scheduler/Compose versions before touching datasets or containers."""
    config = json.loads(compose("config", "--format", "json", capture=True))
    problems = []
    volume_name = config.get("volumes", {}).get("valhalla_data", {}).get("name")
    if volume_name != "compass_valhalla_datasets":
        problems.append("volumes.valhalla_data.name must be compass_valhalla_datasets")
    for name in ("etl", "valhalla-config", "valhalla-tiles", "offline-assets"):
        if config.get("services", {}).get(name, {}).get("init") is not True:
            problems.append(f"{name}.init must be true to forward shutdown signals")
    manager = "/usr/local/bin/valhalla-datasets.py"
    lock_script = "/etc/compass/with-build-lock.sh"
    build_lock = ["sh", lock_script]
    for name, command in (("valhalla-config", "prepare"), ("valhalla-tiles", "build"),
                          ("valhalla", "serve")):
        service = config.get("services", {}).get(name, {})
        entrypoint = ["python3", manager]
        if name == "valhalla-tiles":
            entrypoint = [*build_lock, *entrypoint]
        if service.get("entrypoint") != entrypoint:
            problems.append(f"{name}.entrypoint must be {entrypoint}")
        if service.get("command") != [command]:
            problems.append(f"{name}.command must be {command}")
        mounts = {mount.get("target"): mount for mount in service.get("volumes", [])}
        for target in (manager, "/usr/local/bin/configure-valhalla-runtime.py"):
            if mounts.get(target, {}).get("type") != "bind":
                problems.append(f"{name} must mount {target}")
        data = mounts.get("/custom_files", {})
        if data.get("type") != "volume" or data.get("source") != "valhalla_data":
            problems.append(f"{name} must mount valhalla_data at /custom_files")
        if name == "valhalla" and not data.get("read_only"):
            problems.append("valhalla must mount /custom_files read-only")
    graph_builder = "/opt/compass/build-valhalla-graph.py"
    for name in ("valhalla-tiles", "offline-assets"):
        service = config.get("services", {}).get(name, {})
        mounts = {mount.get("target"): mount for mount in service.get("volumes", [])}
        slot = mounts.get("/build-lock", {})
        if (slot.get("type"), slot.get("source")) != ("volume", "valhalla_build_lock"):
            problems.append(f"{name} must mount the shared build lock at /build-lock")
        for target in (lock_script, graph_builder):
            mount = mounts.get(target, {})
            if mount.get("type") != "bind" or not mount.get("read_only"):
                problems.append(f"{name} must mount {target} read-only")
        if name == "offline-assets" and service.get("entrypoint") != [
            *build_lock, "python3", "/opt/compass/build-offline-assets.py",
        ]:
            problems.append(f"{name} must acquire the shared build lock before running")
    for filename in (
        "valhalla-datasets.py", "configure-valhalla-runtime.py", "build-valhalla-graph.py",
    ):
        if not (ROOT / "tools" / filename).is_file():
            problems.append(f"tools/{filename} is missing from the mounted repository")
    if problems:
        raise RuntimeError(
            "Scheduler/Compose dataset configuration mismatch: " + "; ".join(problems)
            + ". Synchronize the dataset service settings and tools in the mounted repository, "
            "preserving custom networks. No dataset operation has started."
        )


def initialize() -> None:
    check_docker_connection()
    os.environ["COMPASS_HOST_REPOSITORY"] = discover_host_repository()
    validate_dataset_compose()


def discover_host_repository() -> str:
    # Sibling containers resolve bind mounts on the daemon host, not /workspace.
    mounts = json.loads(
        run("docker", "inspect", "--format", "{{json .Mounts}}", os.environ["HOSTNAME"])
    )
    for mount in mounts:
        if mount["Type"] == "bind":
            if mount["Destination"] == str(ROOT / "compose.yaml"):
                return str(Path(mount["Source"]).parent)
            if mount["Destination"] == str(ROOT):
                return mount["Source"]
    raise RuntimeError("Cannot locate the deployment repository from scheduler bind mounts")


def write_state(name: str, value: str) -> None:
    target = STATE / name
    candidate = STATE / f".{name}.{uuid.uuid4().hex}"
    try:
        candidate.write_text(value)
        candidate.replace(target)
    finally:
        candidate.unlink(missing_ok=True)


def serve() -> None:
    STATE.mkdir(mode=0o700, exist_ok=True)
    (STATE / "heartbeat").unlink(missing_ok=True)
    try:
        serve_until_shutdown()
    except ShutdownRequested:
        pass
    finally:
        (STATE / "heartbeat").unlink(missing_ok=True)
    print("Scheduler stopped", flush=True)


def serve_until_shutdown() -> None:
    while not shutdown_requested():
        try:
            initialize()
            break
        except (
            RuntimeError,
            subprocess.CalledProcessError,
            OSError,
            KeyError,
            StopIteration,
        ) as error:
            print(f"Scheduler unavailable: {error}; retry in 30 seconds", flush=True)
            interruptible_wait(30)
    check_shutdown()
    if os.environ.get("GRAPH_SOURCE_URL"):
        print("Scheduler ready: copies the graph of the main host every hour", flush=True)
    else:
        print("Scheduler ready: Europe/Rome; map 03:00 then enforcement; CNG hourly 07:00–20:00; "
              "offline-assets Sunday 01:00",
              flush=True)
    running = {}
    with ThreadPoolExecutor(max_workers=3) as executor:
        try:
            while not shutdown_requested():
                write_state("heartbeat", str(time.time()))
                for job, future in list(running.items()):
                    if future.done():
                        try:
                            future.result()
                        except ShutdownRequested:
                            pass
                        except Exception as error:
                            print(
                                f"{job} update failed: {type(error).__name__}; see job logs",
                                flush=True,
                            )
                        del running[job]
                instant = datetime.now(UTC)
                if "offline-assets" not in running and offline_due(instant):
                    check_shutdown()
                    write_state("offline-assets.last-attempt-slot",
                                offline_slot(instant).astimezone(UTC).isoformat())
                    running["offline-assets"] = executor.submit(execute, "offline-assets")
                for job, slot in due_jobs(instant):
                    marker = STATE / f"{job}.last-attempt-slot"
                    if job in running or (marker.exists() and marker.read_text() == slot):
                        continue
                    check_shutdown()
                    write_state(marker.name, slot)
                    running[job] = executor.submit(execute, job)
                interruptible_wait(15)
        finally:
            for future in running.values():
                future.cancel()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("job", choices=["map", "map-import", "map-status", "map-rollback",
                                        "map-sync", "cng", "enforcement", "offline-assets",
                                        "serve", "health"])
    parser.add_argument("--source-volume",
                        help="Existing Docker volume to copy once (map-import only)")
    args = parser.parse_args()
    if args.source_volume and args.job != "map-import":
        parser.error("--source-volume is only valid for map-import")
    if args.job == "health":
        try:
            age = time.time() - float((STATE / "heartbeat").read_text())
            if not 0 <= age < 90:
                sys.exit(1)
            subprocess.run(
                ["docker", "version", "--format", "{{.Server.Version}}"],
                timeout=3, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
        except (OSError, ValueError, subprocess.SubprocessError):
            sys.exit(1)
        return
    signal.signal(signal.SIGTERM, request_shutdown)
    signal.signal(signal.SIGINT, request_shutdown)
    if args.job == "serve":
        serve()
        return
    try:
        if os.environ.get("COMPASS_REPOSITORY"):
            initialize()
        if args.job == "map-status":
            print(json.dumps(dataset("status"), sort_keys=True))
        else:
            execute(args.job, args.source_volume)
    except ShutdownRequested:
        print("Scheduler command stopped", flush=True)


if __name__ == "__main__":
    main()
