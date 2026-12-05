"""Render the actual Compose merge with synthetic settings, without contacting a daemon."""
import json
import shutil
import subprocess
from pathlib import Path

import pytest


@pytest.mark.skipif(not shutil.which("docker"), reason="requires Docker Compose CLI")
def test_production_service_boundaries():
    root = Path(__file__).resolve().parents[1]
    args = [
        "docker", "compose", "--env-file", "deploy/security/public.env.example",
        "-f", "compose.yaml", "-f", "compose.production.yaml", "--profile", "*",
        "config", "--format", "json",
    ]
    services = json.loads(subprocess.check_output(args, cwd=root))["services"]
    probe = services["api-test"]
    assert probe["profiles"] == ["oidc-test"]
    assert probe["labels"]["traefik.enable"] == "false"
    assert [(p["target"], p["published"]) for p in probe["ports"]] == [(8000, "8100")]
    for field in ("environment", "healthcheck", "command", "user", "networks", "read_only"):
        assert probe[field] == services["api"][field]
    assert all(not service.get("ports") for name, service in services.items() if name != "api-test")
    api = services["api"]
    assert api["environment"]["ENVIRONMENT"] == "production"
    assert api["environment"]["AUTH_MODE"] == "oidc"
    assert "--no-proxy-headers" in api["command"]
    assert api["read_only"] and api["cap_drop"] == ["ALL"]
    for name in ("db", "valhalla", "etl", "migrate"):
        assert "proxy" not in services[name]["networks"]
    scheduler = services["scheduled-updates"]
    assert scheduler["network_mode"] == "none"
    assert all(v["target"] != "/workspace" for v in scheduler["volumes"])
    for volume in scheduler["volumes"]:
        if volume["target"].startswith("/workspace/"):
            assert volume["read_only"]
    assert all(volume["target"] != "/var/run/docker.sock"
               for name, service in services.items() if name != "scheduled-updates"
               for volume in service.get("volumes", []))
