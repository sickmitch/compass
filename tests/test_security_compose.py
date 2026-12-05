"""Render the deployment with synthetic settings, without contacting a daemon."""
import json
import shutil
import subprocess
from pathlib import Path

import pytest


@pytest.mark.skipif(not shutil.which("docker"), reason="requires Docker Compose CLI")
def test_production_service_boundaries():
    root = Path(__file__).resolve().parents[1]
    args = [
        "docker", "compose", "--env-file", ".env.example",
        "-f", "compose.yaml", "--profile", "*",
        "config", "--format", "json",
    ]
    services = json.loads(subprocess.check_output(args, cwd=root))["services"]
    assert "api-test" not in services
    assert all(not service.get("ports") for service in services.values())
    api = services["api"]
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
    assert inputs == {"/workspace/compose.yaml", "/workspace/.env",
                      "/workspace/tools/valhalla-datasets.py",
                      "/workspace/tools/configure-valhalla-runtime.py"}
    for volume in scheduler["volumes"]:
        if volume["target"].startswith("/workspace/"):
            assert volume["read_only"]
    assert all(volume["target"] != "/var/run/docker.sock"
               for name, service in services.items() if name != "scheduled-updates"
               for volume in service.get("volumes", []))
