import importlib.util
from pathlib import Path

import pytest

spec = importlib.util.spec_from_file_location(
    "backend_release", Path(__file__).resolve().parents[1] / "scripts/backend-release.py"
)
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


@pytest.mark.parametrize(("commits", "version"), [
    (["fix(api): bug", "perf: reduce requests"], "0.2.1"),
    (["feat(api): new optional field", "fix: bug"], "0.3.0"),
    (["feat(api)!: incompatible requests"], "1.0.0"),
    (["fix: remove data\n\nBREAKING CHANGE: endpoint removed"], "1.0.0"),
])
def test_highest_backend_increment_is_applied_once(commits, version):
    assert release.increment("0.2.0", commits) == version


@pytest.mark.parametrize(("commits", "expected"), [
    (["fix: bug"], "0.4.1"),
    (["feat: field"], "0.5.0"),
    (["feat!: break"], "1.0.0"),
])
def test_retired_transition_index_is_dropped_by_the_next_increment(commits, expected):
    assert release.increment("0.4.0.1", commits) == expected


@pytest.mark.parametrize("version", ["0.4.0.0", "0.4.0.01", "0.4.0.1.2", "0.4", "v0.4.0"])
def test_invalid_backend_versions_are_rejected(version):
    with pytest.raises(ValueError, match="Invalid backend version"):
        release.version_parts(version)


def test_releases_still_require_backend_changes():
    with pytest.raises(ValueError, match="No backend changes"):
        release.increment("0.4.0.1", ["docs: wording"])


def test_preparation_and_publication_validation_in_git(tmp_path, monkeypatch):
    monkeypatch.setattr(release, "ROOT", tmp_path)
    version = tmp_path / "src/compass/backend-version.env"
    version.parent.mkdir(parents=True)
    monkeypatch.setattr(release, "VERSION_FILE", version)
    version.write_text("COMPASS_BACKEND_VERSION=0.2.0\n")
    host_version = tmp_path / "docker_host/backend-version.env"
    host_version.parent.mkdir()
    monkeypatch.setattr(release, "HOST_VERSION_FILE", host_version)
    host_version.write_text(version.read_text())
    changelog = tmp_path / "CHANGELOG.backend.md"
    monkeypatch.setattr(release, "CHANGELOG", changelog)
    changelog.write_text("# Changelog\n\n## [Unreleased]\n\n## [0.2.0] - 2026-12-13\n\nInitial.\n")

    release.git("init", "--initial-branch=main")
    release.git("config", "user.name", "Dromav Test")
    release.git("config", "user.email", "test@example.invalid")
    release.git("add", ".")
    release.git("commit", "-m", "feat(backend): initialize release management")
    assert release.verify("0.2.0") == "Initial."
    release.git("tag", "-am", "initial", "backend/v0.2.0")
    release.git("tag", "v0.28.73")

    android = tmp_path / "android"
    android.mkdir()
    (android / "source").touch()
    release.git("add", "android")
    release.git("commit", "-m", "feat(android)!: unrelated")
    with pytest.raises(ValueError, match="No backend changes"):
        release.expected_next("backend/v0.2.0")
    scripts = tmp_path / "scripts"
    scripts.mkdir()
    (scripts / "require-backend-security-gates.sh").touch()
    (scripts / "publish-android-release.sh").touch()
    (scripts / "tag-android-release.sh").touch()
    release.git("add", "scripts")
    release.git("commit", "-m", "Adjust release gates")
    with pytest.raises(ValueError, match="No backend changes"):
        release.expected_next("backend/v0.2.0")

    config = tmp_path / "config"
    config.mkdir()
    (config / "runtime.conf").touch()
    changelog.write_text(changelog.read_text().replace("## [Unreleased]\n", (
        "## [Unreleased]\n\n### Fixed\n\n- Fix a bug.\n"
    )))
    release.git("add", ".")
    release.git("commit", "-m", "fix(api): fix a bug")
    assert release.prepare() == "0.2.1"
    assert host_version.read_text() == version.read_text()
    with pytest.raises(ValueError, match="prepared backend"):
        release.prepare()
    release.git("add", ".")
    release.git("commit", "-m", "chore(backend): release 0.2.1")
    assert "- Fix a bug." in release.verify("0.2.1")
    host_version.write_text("COMPASS_BACKEND_VERSION=0.2.0\n")
    with pytest.raises(ValueError, match="docker_host/backend-version.env"):
        release.verify("0.2.1")
    host_version.write_text(version.read_text())
    with pytest.raises(ValueError, match="checked-in backend"):
        release.verify("0.2.2")
    release.git("tag", "-am", "patch", "backend/v0.2.1")
    assert "- Fix a bug." in release.verify("0.2.1")  # recover after tag creation

    # A retired transition tag stays readable and the next release is three-part.
    release.git("tag", "-am", "transition", "backend/v0.2.1.1")
    version.write_text("COMPASS_BACKEND_VERSION=0.2.1.1\n")
    (config / "other.conf").touch()
    changelog.write_text(changelog.read_text().replace("## [Unreleased]\n", (
        "## [Unreleased]\n\n### Fixed\n\n- Fix another bug.\n"
    )))
    release.git("add", ".")
    release.git("commit", "-m", "fix(api): fix another bug")
    assert release.previous_tag() == "backend/v0.2.1.1"
    assert release.prepare() == "0.2.2"
    release.git("add", ".")
    release.git("commit", "-m", "chore(backend): release 0.2.2")
    assert "- Fix another bug." in release.verify("0.2.2")
