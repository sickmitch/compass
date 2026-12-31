"""Servers clone the docker-host branch and update it with git pull."""

import shutil
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def git(folder, *args):
    return subprocess.check_output(
        ["git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid", *args],
        cwd=folder, text=True, stderr=subprocess.STDOUT,
    ).strip()


def test_releases_reach_a_server_and_leave_its_private_files_alone(tmp_path):
    remote, source, server = (tmp_path / name for name in ("remote", "source", "server"))
    git(tmp_path, "init", "--bare", str(remote))
    git(tmp_path, "init", "--initial-branch=main", str(source))
    git(source, "remote", "add", "origin", str(remote))
    (source / "scripts").mkdir()
    shutil.copy(ROOT / "scripts/publish-host-branch.sh", source / "scripts")
    host = source / "docker_host"
    host.mkdir()
    shutil.copy(ROOT / "docker_host/.gitignore", host)
    (host / ".env.example").write_text("A=1\n")

    def release(version):
        (host / "backend-version.env").write_text(f"COMPASS_BACKEND_VERSION={version}\n")
        git(source, "add", ".")
        git(source, "commit", "--allow-empty", "-m", version)
        return subprocess.check_output(
            ["bash", "scripts/publish-host-branch.sh"], cwd=source, text=True,
            stderr=subprocess.STDOUT)

    release("1.0.0")
    git(tmp_path, "clone", "-b", "docker-host", "--single-branch", str(remote), str(server))
    assert set(git(server, "ls-files").split()) == {
        ".env.example", ".gitignore", "backend-version.env"}
    (server / "offline_assets").mkdir()
    for name in (".env", ".env.old", "offline_assets/a.zip", "compass-offline-publish-token"):
        (server / name).write_text("private")
    assert git(server, "status", "--porcelain") == ""

    assert "already holds" in release("1.0.0")
    release("1.1.0")
    git(server, "pull", "--ff-only")
    assert (server / "backend-version.env").read_text() == "COMPASS_BACKEND_VERSION=1.1.0\n"
    assert (server / ".env").read_text() == "private"
    assert git(server, "log", "--format=%s").splitlines() == [
        "Compass backend 1.1.0", "Compass backend 1.0.0"]
