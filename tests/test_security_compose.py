"""Render the deployment with synthetic settings, without contacting a daemon."""
import json
import os
import shutil
import subprocess
from pathlib import Path

import pytest


@pytest.mark.skipif(not shutil.which("docker"), reason="requires Docker Compose CLI")
@pytest.mark.parametrize("bind_address", [None, "192.0.2.10"])
def test_production_service_boundaries(bind_address):
    root = Path(__file__).resolve().parents[1]
    args = [
        "docker", "compose", "--env-file", ".env.example",
        "-f", "compose.yaml", "--profile", "*",
        "config", "--format", "json",
    ]
    env = os.environ.copy()
    env.pop("API_BIND_ADDRESS", None)
    if bind_address:
        env["API_BIND_ADDRESS"] = bind_address
    services = json.loads(subprocess.check_output(args, cwd=root, env=env))["services"]
    assert "api-test" not in services
    assert {name for name, service in services.items() if service.get("ports")} == {"api"}
    port, = services["api"]["ports"]
    assert (port["host_ip"], str(port["published"]), port["target"], port["protocol"]) == (
        bind_address or "127.0.0.1", "8000", 8000, "tcp"
    )
    from compass import __version__

    api = services["api"]
    for service in ("api", "scheduled-updates"):
        assert services[service]["image"].endswith(":" + __version__)
        assert services[service]["build"]["args"]["COMPASS_BACKEND_VERSION"] == __version__
    assert all(services[service]["image"] == api["image"] for service in ("migrate", "etl"))
    assert api["environment"]["ENVIRONMENT"] == "production"
    assert api["environment"]["AUTH_MODE"] == "oidc"
    assert api["environment"]["API_AUTH_ENABLED"] == "true"
    assert api["environment"]["SECURITY_LIMITS_ENABLED"] == "true"
    assert "API_AUTH_PASSWORD" not in api["environment"]
    assert set(api["networks"]) == {"proxy", "compass-backend"}
    assert len({services[name]["environment"]["DATABASE_URL"]
                for name in ("api", "migrate", "etl")}) == 3
    assert "--no-proxy-headers" in api["command"]
    assert api["read_only"] and api["cap_drop"] == ["ALL"]
    for name in ("db", "valhalla", "etl", "migrate"):
        assert "proxy" not in services[name]["networks"]
    scheduler = services["scheduled-updates"]
    assert scheduler["network_mode"] == "none"
    assert all(v["target"] != "/workspace" for v in scheduler["volumes"])
    inputs = {v["target"] for v in scheduler["volumes"] if v["target"].startswith("/workspace/")}
    assert inputs == {
        "/workspace/compose.yaml", "/workspace/compose.services.yaml", "/workspace/.env",
        "/workspace/tools/valhalla-datasets.py", "/workspace/tools/configure-valhalla-runtime.py",
    }
    for volume in scheduler["volumes"]:
        if volume["target"].startswith("/workspace/"):
            assert volume["read_only"]
    assert all(volume["target"] != "/var/run/docker.sock"
               for name, service in services.items() if name != "scheduled-updates"
               for volume in service.get("volumes", []))
