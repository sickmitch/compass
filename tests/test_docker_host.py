"""Servers receive only docker_host: it must work without the rest of the repository."""

import json
import os
import re
import shutil
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
HOST = ROOT / "docker_host"
ROUTER_SERVICES = {"valhalla", "valhalla-config", "gateway", "scheduled-updates"}


@pytest.fixture
def deployment(tmp_path):
    """The tracked files of docker_host, copied away from the repository."""
    if not shutil.which("docker"):
        pytest.skip("Docker Compose CLI is not installed")
    tracked = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "docker_host"],
        cwd=ROOT, text=True,
    )
    for name in filter(None, tracked.split("\0")):
        if (ROOT / name).is_file():
            target = tmp_path / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / name, target)
    return tmp_path / "docker_host"


def render(folder):
    env = {name: value for name, value in os.environ.items()
           if not name.startswith(("COMPASS_", "COMPOSE_"))}
    return json.loads(subprocess.check_output(
        ["docker", "compose", "--profile", "*", "config", "--format", "json"],
        cwd=folder, env=env, text=True,
    ))


@pytest.mark.parametrize("template", [".env.example", "router.env.example"])
def test_every_local_input_is_inside_the_folder(deployment, template):
    (deployment / ".env").write_text((deployment / template).read_text())
    config = render(deployment)
    assert config["name"] == "compass"
    # The API creates this folder; the operator provides the Docker socket.
    outside = {"/dev/null", "/run/user/1000/docker.sock"}
    for name, service in config["services"].items():
        for mount in service.get("volumes", []):
            if mount["type"] == "bind" and mount["source"] not in outside:
                source = Path(mount["source"])
                assert source.is_relative_to(deployment), (name, source)
                assert source.exists() or source.name == "offline_assets", (name, source)
        if "build" in service:
            context = Path(service["build"]["context"])
            assert context.is_relative_to(deployment), (name, context)
            assert (context / "Dockerfile").is_file(), (name, context)
        else:
            assert "/" in service["image"], f"{name} can be neither built nor pulled"


def test_builds_of_the_folder_need_no_file_from_outside():
    for dockerfile in HOST.glob("deploy/*/Dockerfile"):
        for sources in re.findall(r"^COPY (?!--from)(.+) \S+$", dockerfile.read_text(), re.M):
            for source in sources.split():
                assert (dockerfile.parent / source).exists(), (dockerfile, source)


def test_server_and_repository_name_the_same_images(deployment):
    from compass import __version__

    assert (HOST / "backend-version.env").read_bytes() == (
        ROOT / "src/compass/backend-version.env").read_bytes()
    (deployment / ".env").write_text((deployment / ".env.example").read_text())
    server = render(deployment)["services"]
    repository = json.loads(subprocess.check_output(
        ["docker", "compose", "--env-file", "docker_host/.env.example", "--profile", "*",
         "config", "--format", "json"], cwd=ROOT, text=True,
    ))["services"]
    assert {name: service["image"] for name, service in server.items()} == {
        name: service["image"] for name, service in repository.items()}
    for name in ("api", "scheduled-updates"):
        assert "build" not in server[name]
        build = repository[name]["build"]
        assert Path(build["context"]) == ROOT
        assert build["args"]["COMPASS_BACKEND_VERSION"] == __version__


def test_router_host_holds_no_secret(deployment):
    template = (deployment / "router.env.example").read_text()
    settings = dict(line.split("=", 1) for line in template.splitlines()
                    if line and not line.startswith("#"))
    secrets = {name for name in settings
               if name.endswith(("PASSWORD", "DATABASE_URL", "_KEY"))}
    assert secrets and {settings[name] for name in secrets} == {"unused"}
    (deployment / ".env").write_text(template)
    services = render(deployment)["services"]
    assert set(services) >= ROUTER_SERVICES
    assert services["scheduled-updates"]["environment"]["GRAPH_SOURCE_URL"].endswith(":8003")
