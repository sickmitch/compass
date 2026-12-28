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
    # The balancer is the public entrance; the gateway serves other hosts on a private link.
    published = {name: service["ports"] for name, service in services.items()
                 if service.get("ports")}
    assert set(published) == {"balancer", "gateway"}
    assert all(port["host_ip"] == "127.0.0.1" for port in published["gateway"])
    assert services["gateway"]["profiles"] == ["hosts"]
    assert [name for name, service in services.items()
            if "proxy" in (service.get("networks") or {})] == ["balancer"]
    assert services["balancer"]["networks"]["proxy"]["aliases"] == ["compass-api"]
    for name in ("api", "valhalla"):
        replica = services[f"{name}-2"]
        assert replica["profiles"] == ["replicas"]
        assert {**replica, "container_name": "", "profiles": []} == {
            **services[name], "container_name": "", "profiles": []}
    assert {name: service.get("container_name") for name, service in services.items()} == {
        name: f"compass-{name}" for name in services
    }
    port, = published["balancer"]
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
    assert set(api["networks"]) == {"compass-backend"}
    assert len({services[name]["environment"]["DATABASE_URL"]
                for name in ("api", "migrate", "etl")}) == 3
    assert api["command"] == ["sh", "/etc/compass/api/serve.sh"]
    api_config, = [v for v in api["volumes"] if v["target"] == "/etc/compass/api"]
    assert api_config["read_only"]
    serve = (Path(api_config["source"]) / "serve.sh").read_text()
    assert "exec python -m compass.runtime" in serve
    assert api["environment"]["API_LIMIT_CONCURRENCY"] == "1000"
    assert api["environment"]["API_WORKERS"] == "0"
    assert api["depends_on"]["valkey"]["condition"] == "service_healthy"
    assert api["environment"]["SHARED_STATE_URL"] == "valkey://:CHANGE_ME@valkey:6379/0"
    assert api["environment"]["DATABASE_POOLER"] == "pgbouncer:6432"
    assert api["environment"]["VALHALLA_URL"] == "http://valhalla-balancer:8002"
    assert float(services["valhalla-balancer"]["environment"]["VALHALLA_NODE_CALLS"]) == float(
        services["valhalla"]["cpus"]
    )
    for name in ("valhalla-balancer", "graph-share"):
        assert services[name]["environment"]["VALHALLA_WORKERS"] == ""
    assert services["etl"]["environment"]["VALHALLA_URL"] == "http://valhalla:8002"
    assert "DATABASE_POOLER" not in services["etl"]["environment"]
    valkey = services["valkey"]
    assert set(valkey["networks"]) == {"compass-backend"} and not valkey.get("ports")
    assert valkey["read_only"] and valkey["cap_drop"] == ["ALL"] and valkey["user"] != "0"
    assert "@sha256:" in valkey["image"]
    assert "VALKEY_PASSWORD" not in api["environment"]
    assert api["read_only"] and api["cap_drop"] == ["ALL"]
    for name in ("db", "valkey", "pgbouncer", "valhalla", "valhalla-balancer", "gateway",
                 "graph-share", "api", "etl", "migrate"):
        assert "proxy" not in services[name]["networks"]
    scheduler = services["scheduled-updates"]
    assert scheduler["network_mode"] == "none"
    assert all(v["target"] != "/workspace" for v in scheduler["volumes"])
    inputs = {v["target"] for v in scheduler["volumes"] if v["target"].startswith("/workspace/")}
    assert inputs == {
        "/workspace/compose.yaml", "/workspace/compose.services.yaml", "/workspace/.env",
        "/workspace/tools/valhalla-datasets.py", "/workspace/tools/configure-valhalla-runtime.py",
        "/workspace/tools/build-valhalla-graph.py", "/workspace/config/env",
        "/workspace/deploy/valhalla",
    }
    for volume in scheduler["volumes"]:
        if volume["target"].startswith("/workspace/"):
            assert volume["read_only"]
    watchdog = services["watchdog"]
    assert watchdog["image"] == scheduler["image"]
    assert watchdog["profiles"] == ["routing"]
    assert watchdog["restart"] == "unless-stopped" and not watchdog.get("depends_on")
    assert watchdog["read_only"] and watchdog["cap_drop"] == ["ALL"]
    assert not watchdog.get("privileged") and not watchdog.get("ports")
    assert set(watchdog["networks"]) == {"watchdog-egress"}
    assert all(key.startswith("WATCHDOG_") for key in watchdog["environment"])
    assert {v["target"] for v in watchdog["volumes"] if v["type"] == "bind"} == {
        "/var/run/docker.sock", "/workspace/compose.yaml", "/workspace/compose.services.yaml",
        "/workspace/config/env", "/workspace/.env",
    }
    assert all(v["read_only"] for v in watchdog["volumes"] if v["type"] == "bind")
    assert "POSTGRES_PASSWORD" not in api["environment"]
    assert "SECURITY_IDENTITY_KEY" not in services["etl"]["environment"]
    assert all(volume["target"] != "/var/run/docker.sock"
               for name, service in services.items()
               if name not in {"scheduled-updates", "watchdog"}
               for volume in service.get("volumes", []))


@pytest.mark.skipif(not shutil.which("docker"), reason="requires Docker Compose CLI")
def test_private_deployment_overrides_resolve_inside_service_env_files(tmp_path):
    root = Path(__file__).resolve().parents[1]
    deployment = tmp_path / "operator.env"
    deployment.write_text((root / ".env.example").read_text() + """
POSTGRES_WORK_MEM=12MB
VALHALLA_RUNTIME_THREADS=5
VALHALLA_BUILD_THREADS=9
COMPASS_OFFLINE_THREADS=8
DESTINATION_SEARCH_MIN_CHARS=4
RECONCILIATION_MAX_DISTANCE_METERS=300
VALHALLA_URL=http://routing.example.test:8002
HTTP_USER_AGENT=compass-test
""")
    raw = subprocess.check_output(
        ["docker", "compose", "--env-file", str(deployment), "-f", "compose.yaml",
         "--profile", "*", "config", "--format", "json"],
        cwd=root,
    )
    services = json.loads(raw)["services"]
    assert services["db"]["environment"]["POSTGRES_WORK_MEM"] == "12MB"
    assert services["valhalla"]["environment"]["server_threads"] == "5"
    assert services["valhalla-tiles"]["environment"]["server_threads"] == "9"
    assert services["offline-assets"]["environment"]["server_threads"] == "8"
    assert services["api"]["environment"]["DESTINATION_SEARCH_MIN_CHARS"] == "4"
    assert services["etl"]["environment"]["RECONCILIATION_MAX_DISTANCE_METERS"] == "300"
    for name in ("api", "etl"):
        assert services[name]["environment"]["VALHALLA_URL"] == "http://routing.example.test:8002"
        assert services[name]["environment"]["HTTP_USER_AGENT"] == "compass-test"
