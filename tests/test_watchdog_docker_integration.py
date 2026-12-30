"""Opt-in fault injection against a dedicated temporary rootless Docker daemon."""

import json
import os
import subprocess
import time
from pathlib import Path
from uuid import uuid4

import pytest

from compass import __version__

pytestmark = pytest.mark.integration
ROOT = Path(__file__).resolve().parents[1]
SERVICES = ("db", "pgbouncer", "valkey", "valhalla", "valhalla-balancer", "api", "balancer",
            "scheduled-updates")


def wait_for(check, *, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if result := check():
            return result
        time.sleep(0.5)
    pytest.fail("isolated watchdog operation timed out")


def test_rootless_watchdog_recovers_missing_container_without_touching_siblings(tmp_path):
    socket = os.environ.get("COMPASS_WATCHDOG_TEST_SOCKET")
    if not socket:
        pytest.skip("set COMPASS_WATCHDOG_TEST_SOCKET to an isolated temporary rootless daemon")
    assert Path(socket).is_socket()
    assert Path(socket).parent.parent.name.startswith("compass-watchdog-docker.")
    env = {**os.environ, "DOCKER_HOST": f"unix://{socket}", "WATCHDOG_DOCKER_SOCKET": socket}

    def docker(*args):
        result = subprocess.run(
            ("docker", *args), cwd=tmp_path, env=env, text=True, timeout=30,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=False,
        )
        assert result.returncode == 0, result.stdout
        return result.stdout.strip()

    assert "name=rootless" in docker("info", "--format", "{{json .SecurityOptions}}")
    image = f"ghcr.io/sickmitch/compass-scheduler:{__version__}"
    project = f"watchdog-test-{uuid4().hex[:12]}"
    unrelated = f"{project}-foreign"
    # Start production's watchdog definition and four small synthetic services.
    # No production paths, names, credentials, networks, or volumes are involved.
    config = json.loads(subprocess.check_output(
        ("docker", "compose", "--env-file", "docker_host/.env.example", "--profile", "routing",
         "config", "--format", "json"), cwd=ROOT, env=env, text=True,
    ))
    watchdog = config["services"]["watchdog"]
    for volume in watchdog["volumes"]:
        target = volume["target"]
        if target.startswith("/workspace/"):
            volume["source"] = str(tmp_path / target.removeprefix("/workspace/"))
    watchdog["environment"].update(
        WATCHDOG_ENABLED="true", WATCHDOG_CHECK_INTERVAL="1", WATCHDOG_STARTUP_GRACE_PERIOD="3",
        WATCHDOG_STABILIZATION_PERIOD="10", WATCHDOG_RECOVERY_TIMEOUT="25",
        WATCHDOG_FAILURE_THRESHOLD="3", WATCHDOG_SUCCESS_THRESHOLD="3",
        WATCHDOG_TELEGRAM_BOT_TOKEN="", WATCHDOG_TELEGRAM_CHAT_ID="", WATCHDOG_TZ="Europe/Rome",
    )
    watchdog["image"] = image
    service = {
        "image": image, "pull_policy": "never", "init": True, "entrypoint": ["sleep", "300"],
        "healthcheck": {
            "test": ["CMD-SHELL", "test ! -f /tmp/unhealthy"],
            "interval": "1s", "timeout": "1s", "retries": 1,
        },
    }
    services = {name: service.copy() for name in SERVICES}
    services["db"]["volumes"] = ["test_db:/data"]
    services["api"]["depends_on"] = {"db": {"condition": "service_healthy"}}
    services["scheduled-updates"]["depends_on"] = {
        name: {"condition": "service_healthy"} for name in ("db", "valhalla")
    }
    (tmp_path / "config/env").mkdir(parents=True)
    (tmp_path / ".env").write_text("")
    (tmp_path / "compose.yaml").write_text(
        'include: ["${COMPASS_COMPOSE_SERVICES_FILE:-compose.services.yaml}"]'
    )
    (tmp_path / "compose.services.yaml").write_text(json.dumps({
        "services": {**services, "watchdog": watchdog},
        "volumes": {"watchdog_state": {}, "test_db": {}},
        "networks": {"watchdog-egress": {}},
    }))

    def compose(*args):
        return docker("compose", "-p", project, "--profile", "routing", *args)

    def state(cid, template):
        return docker("inspect", "--format", template, cid)

    try:
        compose("up", "-d", "--no-build", "--pull", "never", "--wait")
        db = compose("ps", "-q", "db")
        api = compose("ps", "-q", "api")
        watchdog_id = compose("ps", "-q", "watchdog")
        before_db = state(db, "{{.State.StartedAt}}")
        compose("exec", "-T", "db", "sh", "-c", "echo retained >/data/proof")
        docker("run", "-d", "--name", unrelated, "--label", "com.docker.compose.project=foreign",
               "--label", "com.docker.compose.service=api", "--label",
               "com.docker.compose.oneoff=False", "--entrypoint", "sleep", image, "300")
        before_foreign = state(unrelated, "{{.State.StartedAt}}")
        one_off = compose("run", "-d", "--no-deps", "--entrypoint", "sleep", "api", "300")
        one_off = one_off.splitlines()[-1]
        before_one_off = state(one_off, "{{.State.StartedAt}}")
        docker("stop", api)
        docker("rm", api)

        try:
            wait_for(lambda: "Coordinated recovery succeeded" in compose("logs", "watchdog"))
        except pytest.fail.Exception:
            pytest.fail(compose("logs", "watchdog"))
        actual_api = docker(
            "ps", "-q", "--no-trunc", "--filter", f"label=com.docker.compose.project={project}",
            "--filter", "label=com.docker.compose.service=api",
            "--filter", "label=com.docker.compose.oneoff=False",
        ).splitlines()
        assert len(actual_api) == 1 and not actual_api[0].startswith(api)
        assert state(db, "{{.State.StartedAt}}") != before_db
        assert compose("exec", "-T", "db", "cat", "/data/proof") == "retained"
        assert state(unrelated, "{{.State.StartedAt}}") == before_foreign
        assert state(one_off, "{{.State.StartedAt}}") == before_one_off
        assert compose("ps", "-q", "watchdog") == watchdog_id
        status = compose("exec", "-T", "watchdog", "python3", "/opt/compass/watchdog.py", "status")
        assert json.loads(status)["notification_states"] == []
    finally:
        compose("down", "--volumes", "--remove-orphans")
        if unrelated in docker("ps", "-a", "--format", "{{.Names}}").splitlines():
            docker("rm", "-f", unrelated)
