import os
import shutil
import subprocess
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "tag-android-release.sh"
GRADLE = "android/app/build.gradle.kts"


class Repository:
    def __init__(self, root, monkeypatch):
        self.root = root / "work"
        self.log = root / "gh.log"
        self.log.touch()
        self.monkeypatch = monkeypatch
        subprocess.run(["git", "init", "-q", "--bare", root / "origin"], check=True)
        subprocess.run(["git", "init", "-q", "-b", "main", self.root], check=True)
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.invalid")
        self.git("remote", "add", "origin", str(root / "origin"))
        (self.root / "scripts").mkdir()
        (self.root / GRADLE).parent.mkdir(parents=True)
        shutil.copy(SCRIPT, self.root / "scripts")
        self.gate("exit 0")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()

    def gate(self, body):
        (self.root / "scripts/require-backend-security-gates.sh").write_text(f"{body}\n")

    def commit(self, version, code):
        (self.root / GRADLE).write_text(
            f'        versionCode = {code}\n        versionName = "{version}"\n',
        )
        self.git("add", ".")
        self.git("commit", "-q", "--allow-empty", "-m", version)

    def release(self, version, code):
        self.commit(version, code)
        self.git("tag", "-a", f"v{version}", "-m", version)
        self.git("push", "-q", "origin", f"v{version}")

    def run(self, runs=0):
        self.monkeypatch.setenv("GITHUB_SHA", self.git("rev-parse", "HEAD"))
        self.monkeypatch.setenv("RUNS", str(runs))
        return subprocess.run(
            ["bash", "scripts/tag-android-release.sh"],
            cwd=self.root, capture_output=True, text=True, timeout=20, check=False,
        )

    def remote_tags(self):
        return self.git("ls-remote", "--tags", "--refs", "origin")

    def dispatches(self):
        return [line for line in self.log.read_text().splitlines() if line.startswith("workflow")]


@pytest.fixture
def repository(tmp_path, monkeypatch):
    binaries = tmp_path / "bin"
    binaries.mkdir()
    gh = binaries / "gh"
    gh.write_text('#!/bin/bash\necho "$*" >> "$GH_LOG"\n[[ $1 != api ]] || echo "$RUNS"\n')
    gh.chmod(0o700)
    monkeypatch.setenv("PATH", f"{binaries}:{os.environ['PATH']}")
    monkeypatch.setenv("GH_LOG", str(tmp_path / "gh.log"))
    monkeypatch.setenv("GITHUB_REPOSITORY", "example/compass")
    monkeypatch.setenv("GITHUB_REF", "refs/heads/main")
    repo = Repository(tmp_path, monkeypatch)
    repo.release("0.9.0", 9)
    return repo


def test_new_version_is_tagged_and_published_from_its_tag(repository):
    repository.commit("0.10.0", 10)
    result = repository.run()
    assert result.returncode == 0, result.stderr
    assert "refs/tags/v0.10.0" in repository.remote_tags()
    assert repository.git("cat-file", "-t", "v0.10.0") == "tag"
    assert repository.git("rev-parse", "v0.10.0^{commit}") == repository.git("rev-parse", "HEAD")
    assert repository.dispatches() == [
        "workflow run android-release.yml --repo example/compass --ref v0.10.0 -f source=build",
    ]


def test_build_change_without_a_new_version_does_nothing(repository):
    repository.commit("0.9.0", 9)
    assert repository.run().returncode == 0
    assert repository.dispatches() == []


@pytest.mark.parametrize(("runs", "dispatched"), [(0, 1), (1, 0)])
def test_rerun_dispatches_only_a_release_that_never_started(repository, runs, dispatched):
    assert repository.run(runs).returncode == 0
    assert len(repository.dispatches()) == dispatched


@pytest.mark.parametrize(("version", "code"), [("0.8.1", 10), ("0.10.0", 9), ("0.10", 10)])
def test_unpublishable_version_fails_before_the_tag(repository, version, code):
    repository.commit(version, code)
    assert repository.run().returncode != 0
    assert repository.remote_tags().count("refs/tags/") == 1
    assert repository.dispatches() == []


def test_failed_security_gates_block_the_tag(repository):
    repository.gate("exit 1")
    repository.commit("0.10.0", 10)
    assert repository.run().returncode != 0
    assert "v0.10.0" not in repository.remote_tags()
    assert repository.dispatches() == []
