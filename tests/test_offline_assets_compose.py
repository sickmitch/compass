"""Resolve bind mounts with Compose locally; no Docker daemon or live build required."""

import json
import os
import shutil
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1] / "docker_host"


def test_valhalla_images_use_a_pinned_ca_bundle_without_git_tooling():
    dockerfile = (ROOT / "deploy/valhalla/Dockerfile").read_text()
    stages = [line.split()[1] for line in dockerfile.splitlines() if line.startswith("FROM ")]
    assert stages[0].startswith("alpine:") and "@sha256:" in stages[0]
    assert "COPY --from=ca-certificates /etc/ssl/certs/ca-certificates.crt" in dockerfile
    assert "install -y --no-install-recommends ca-certificates" in dockerfile
    for retired in ("git-lfs", "golang", "OFFLINE_LFS", " git "):
        assert retired not in dockerfile


def compose_config(env):
    docker = shutil.which("docker")
    if docker is None:
        pytest.skip("Docker Compose CLI is not installed")
    environment = {k: v for k, v in os.environ.items() if not k.startswith("COMPASS_OFFLINE")}
    result = subprocess.run(
        [docker, "compose", "--env-file", str(ROOT / ".env.example"), "-f",
         str(ROOT / "compose.yaml"), "--profile", "*", "config", "--format", "json"],
        cwd=ROOT, check=True, capture_output=True, text=True, timeout=30,
        env=environment | env,
    )
    return json.loads(result.stdout)["services"]["offline-assets"]


@pytest.mark.parametrize(
    ("env", "source"),
    [
        ({}, "/dev/null"),
        ({"COMPASS_OFFLINE_LFS_TOKEN_FILE": "/srv/legacy-token"}, "/srv/legacy-token"),
        ({"COMPASS_OFFLINE_LFS_TOKEN_FILE": "/srv/legacy-token",
          "COMPASS_OFFLINE_PUBLISH_TOKEN_FILE": "/srv/publish-token"}, "/srv/publish-token"),
    ],
)
def test_publication_token_mount_prefers_neutral_name_with_legacy_fallback(env, source):
    worker = compose_config(env)
    token, = [m for m in worker["volumes"]
              if m["target"] == "/run/secrets/compass_offline_publish_token"]
    assert token["source"] == source and token["read_only"]
    assert "args" not in worker["build"] or "OFFLINE_LFS" not in worker["build"]["args"]
    assert "COMPASS_OFFLINE_LFS_BUDGET_BYTES" not in worker["environment"]
    assert any(m["target"] == "/opt/compass/publish-offline-packages.py"
               for m in worker["volumes"])


@pytest.mark.parametrize("sibling_job", [False, True])
def test_output_bind_is_in_deployment_project_even_with_legacy_override(tmp_path, sibling_job):
    docker = shutil.which("docker")
    if docker is None:
        pytest.skip("Docker Compose CLI is not installed")
    project = tmp_path / "host deployment" if sibling_job else ROOT
    args = [
        docker,
        "compose",
        "--env-file",
        str(ROOT / ".env.example"),
        "-f",
        str(ROOT / "compose.yaml"),
    ]
    if sibling_job:
        # Scheduler reads /workspace/compose.yaml but resolves binds on the Docker host.
        args.extend(["--project-directory", str(project)])
    args.extend(["--profile", "*", "config", "--format", "json"])
    result = subprocess.run(
        args,
        cwd=ROOT,
        check=True,
        capture_output=True,
        text=True,
        timeout=30,
        env=dict(os.environ, COMPASS_CONFIG_ENV_DIR=str(ROOT / "config" / "env"),
                 COMPASS_HOST_REPOSITORY=str(project),
                 COMPASS_COMPOSE_SERVICES_FILE=str(ROOT / "compose.services.yaml"),
                 COMPASS_VERSION_FILE=str(ROOT / "backend-version.env")),
    )
    config = json.loads(result.stdout)
    worker = config["services"]["offline-assets"]
    assert worker["command"] == []  # do not inherit the image's build_tiles argument
    output = next(m for m in worker["volumes"] if m["target"] == "/offline_assets")
    assert output["type"] == "bind"
    assert output["source"] == str(project / "offline_assets")
    # Compose may omit the default true value from normalized JSON.
    assert output["bind"].get("create_host_path", True) is True
    api_output = next(
        m for m in config["services"]["api"]["volumes"] if m["target"] == "/offline_assets"
    )
    assert api_output["source"] == output["source"]
    assert api_output["read_only"] is True
    for name in ("valhalla-tiles", "offline-assets"):
        wrapper, = [v for v in config["services"][name]["volumes"]
                    if v["target"] == "/etc/compass/with-build-lock.sh"]
        assert wrapper["source"] == str(project / "config/valhalla/with-build-lock.sh")
        assert wrapper["read_only"]
    scheduler = config["services"]["scheduled-updates"]
    env_mount, = [m for m in scheduler["volumes"] if m["target"] == "/workspace/config/env"]
    assert env_mount["source"] == str(project / "config/env")
    assert env_mount["read_only"]
    # The scheduler finds the build context of a missing image below its own /workspace.
    context = Path(worker["build"]["context"]).relative_to(project)
    build, = [m for m in scheduler["volumes"] if m["target"] == str(Path("/workspace") / context)]
    assert build["source"] == worker["build"]["context"]
    assert build["read_only"]
    socket = next(m for m in scheduler["volumes"] if m["target"] == "/var/run/docker.sock")
    # Compose v2 omits the false boolean from normalized long-form bind options.
    assert socket["type"] == "bind"
    assert socket.get("bind", {}).get("create_host_path", False) is False


def test_routing_jobs_use_the_patched_engine_for_their_graph_version():
    if not shutil.which("docker"):
        pytest.skip("Docker Compose CLI is not installed")
    raw = subprocess.check_output(
        ["docker", "compose", "--env-file", ".env.example", "-f", "compose.yaml",
         "--profile", "*", "config", "--format", "json"],
        cwd=ROOT,
        env={
            k: v for k, v in os.environ.items() if k not in {"VALHALLA_IMAGE", "VALHALLA_TILE_URLS"}
        },
    )
    services = json.loads(raw)["services"]
    server = services["valhalla"]
    for name in ("valhalla-config", "valhalla-tiles"):
        assert services[name]["image"] == server["image"]
        assert services[name]["build"] == server["build"]
    offline = services["offline-assets"]
    for service in ("valhalla-tiles", "offline-assets", "etl"):
        cache, = [mount for mount in services[service]["volumes"]
                  if mount["target"] == "/osm-cache"]
        assert cache["source"] == "osm_cache"
        assert cache.get("read_only", False) == (service != "etl")
        if service != "etl":
            assert services[service]["environment"]["tile_urls"] == (
                "file:///osm-cache/latest/italy.osm.pbf"
            )
    assert offline["image"] != server["image"]
    for service, version in ((server, "3.8.3"), (offline, "3.9.0")):
        assert Path(service["build"]["context"]) == ROOT / "deploy/valhalla"
        assert f":{version}@sha256:" in service["build"]["args"]["BASE_IMAGE"]
        assert service["pull_policy"] == "never"
