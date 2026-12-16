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


def test_preparation_and_publication_validation_in_git(tmp_path, monkeypatch):
    monkeypatch.setattr(release, "ROOT", tmp_path)
    version = tmp_path / "src/compass/backend-version.env"
    version.parent.mkdir(parents=True)
    monkeypatch.setattr(release, "VERSION_FILE", version)
    version.write_text("COMPASS_BACKEND_VERSION=0.2.0\n")
    changelog = tmp_path / "CHANGELOG.backend.md"
    monkeypatch.setattr(release, "CHANGELOG", changelog)
    changelog.write_text("# Changelog\n\n## [Unreleased]\n\n## [0.2.0] - 2026-12-13\n\nInitial.\n")

    release.git("init", "--initial-branch=main")
    release.git("config", "user.name", "Compass Test")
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
    with pytest.raises(ValueError, match="prepared backend"):
        release.prepare()
    release.git("add", ".")
    release.git("commit", "-m", "chore(backend): release 0.2.1")
    assert "- Fix a bug." in release.verify("0.2.1")
    with pytest.raises(ValueError, match="checked-in backend"):
        release.verify("0.2.2")
    release.git("tag", "-am", "patch", "backend/v0.2.1")
    assert "- Fix a bug." in release.verify("0.2.1")  # recover after tag creation
