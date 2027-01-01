#!/usr/bin/env python3
"""Read or prepare a backend version in the current Git checkout."""

import argparse
import re
import subprocess
from datetime import UTC, datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VERSION_FILE = ROOT / "src/compass/backend-version.env"
# The copy that servers receive with docker_host. Preparation keeps both files equal.
HOST_VERSION_FILE = ROOT / "docker_host/backend-version.env"
CHANGELOG = ROOT / "CHANGELOG.backend.md"
VERSION_KEY = "COMPASS_BACKEND_VERSION="
TAG_PREFIX = "backend/v"
# MAJOR.MINOR.PATCH. The optional fourth index only parses the retired transition
# releases (backend/v0.4.0.1, ADR 0035); new versions always use three components.
SEMVER = re.compile(
    r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(?:\.([1-9][0-9]*))?"
)
CONVENTIONAL = re.compile(r"([a-z]+)(?:\([^)]+\))?(!)?: .+")
BREAKING = re.compile(r"^BREAKING(?: |-)CHANGE: .+", re.MULTILINE)
UNRELEASED = "## [Unreleased]"
BACKEND_PATHS = (
    "src", "migrations", "alembic.ini", "compose.yaml", "compose.services.yaml",
    "Dockerfile", "config", "deploy", "docker_host", "pyproject.toml", "scripts", "tools",
    ":(exclude)docker_host/README.md",
    ":(exclude)docker_host/.gitignore",
    # Distribution and gate tooling does not change the running backend.
    ":(exclude)scripts/backend-release.py",
    ":(exclude)scripts/publish-backend-release.sh",
    ":(exclude)scripts/publish-host-branch.sh",
    ":(exclude)scripts/require-backend-security-gates.sh",
    ":(exclude)scripts/publish-android-release.sh",
    ":(exclude)scripts/tag-android-release.sh",
    ":(exclude)scripts/verify-release-apk.sh",
)


def git(*args: str) -> str:
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def version_parts(version: str) -> tuple[int, ...]:
    """Return (major, minor, patch, transition); transition is 0 except for retired tags."""
    parsed = SEMVER.fullmatch(version)
    if not parsed:
        raise ValueError(f"Invalid backend version: {version}")
    major, minor, patch, transition = parsed.groups()
    return int(major), int(minor), int(patch), int(transition or 0)


def current_version() -> str:
    assignment = VERSION_FILE.read_text(encoding="utf-8").strip()
    if not assignment.startswith(VERSION_KEY):
        raise ValueError("Invalid backend version file")
    version = assignment.removeprefix(VERSION_KEY)
    version_parts(version)
    return version


def previous_tag(*, publishing: str | None = None) -> str | None:
    tags = git("tag", "--list", f"{TAG_PREFIX}*", "--sort=-version:refname").splitlines()
    current_tag = f"{TAG_PREFIX}{publishing}"
    merged = set(git("tag", "--merged", "HEAD").splitlines())
    for tag in tags:
        version_parts(tag.removeprefix(TAG_PREFIX))
        if git("cat-file", "-t", tag) != "tag":
            raise ValueError(f"Backend release tags must be annotated: {tag}")
    if tags and tags[0] not in merged:
        raise ValueError("Latest backend release tag is outside the current history")
    if current_tag in tags:
        target = git("rev-parse", f"{current_tag}^{{commit}}")
        if tags[0] != current_tag or target != git("rev-parse", "HEAD"):
            raise ValueError("The requested tag already identifies a different release")
        tags = tags[1:]
    return tags[0] if tags else None

def increment(version: str, messages: list[str]) -> str:
    bump = 0
    for message in messages:
        header = CONVENTIONAL.fullmatch(message.splitlines()[0]) if message.strip() else None
        if not header:
            raise ValueError("Use Conventional Commits for all backend changes after the baseline")
        if header[2] or BREAKING.search(message):
            bump = max(bump, 3)
        elif header[1] == "feat":
            bump = max(bump, 2)
        elif header[1] in {"fix", "perf", "revert"}:
            bump = max(bump, 1)
    # A retired transition index is dropped: 0.4.0.1 + fix -> 0.4.1.
    major, minor, patch, _ = version_parts(version)
    if bump == 3:
        return f"{major + 1}.0.0"
    if bump == 2:
        return f"{major}.{minor + 1}.0"
    if bump == 1:
        return f"{major}.{minor}.{patch + 1}"
    raise ValueError("No backend changes requiring a SemVer increment")


def expected_next(tag: str) -> str:
    history = git("log", "--full-history", "--no-merges", "-z", "--format=%B",
                  f"{tag}..HEAD", "--", *BACKEND_PATHS)
    messages = history.rstrip("\0").split("\0") if history else []
    return increment(tag.removeprefix(TAG_PREFIX), messages)


def changelog() -> tuple[str, str, str]:
    text = CHANGELOG.read_text(encoding="utf-8")
    before, heading, rest = text.partition(f"{UNRELEASED}\n")
    if not heading or text.count(UNRELEASED) != 1:
        raise ValueError("Backend changelog must have one Unreleased heading")
    sections = re.split(r"^(?=## \[)", rest, maxsplit=1, flags=re.MULTILINE)
    if len(sections) != 2:
        raise ValueError("Backend changelog needs a released section")
    return before, sections[0].strip(), sections[1]


def prepare() -> str:
    tag = previous_tag()
    if tag is None:
        raise ValueError("Publish the initialized backend release first")
    version = current_version()
    if version != tag.removeprefix(TAG_PREFIX):
        raise ValueError(f"Publish the prepared backend {version} before preparing another")
    updated = expected_next(tag)
    before, notes, released = changelog()
    if not notes:
        raise ValueError("Record backend changes under Unreleased before preparing a release")
    if any(line.startswith(f"## [{updated}]") for line in released.splitlines()):
        raise ValueError(f"Backend {updated} already appears in the changelog")
    date = datetime.now(UTC).date().isoformat()
    body = f"{before}{UNRELEASED}\n\n## [{updated}] - {date}\n\n{notes}\n\n{released}"
    CHANGELOG.write_text(body, encoding="utf-8")
    for file in (VERSION_FILE, HOST_VERSION_FILE):
        file.write_text(f"{VERSION_KEY}{updated}\n", encoding="utf-8")
    return updated


def verify(version: str) -> str:
    if current_version() != version:
        raise ValueError("Requested version differs from the checked-in backend version")
    if HOST_VERSION_FILE.read_bytes() != VERSION_FILE.read_bytes():
        raise ValueError("docker_host/backend-version.env differs from the backend version")
    tag = previous_tag(publishing=version)
    if tag and expected_next(tag) != version:
        raise ValueError("Requested version does not match the computed SemVer increment")
    _, pending, released = changelog()
    heading, _, remainder = released.partition("\n")
    heading_pattern = rf"## \[{re.escape(version)}\] - \d{{4}}-\d{{2}}-\d{{2}}"
    if pending or not re.fullmatch(heading_pattern, heading):
        raise ValueError("Prepare the changelog before publishing this backend version")
    notes = re.split(r"^## \[", remainder, maxsplit=1, flags=re.MULTILINE)[0].strip()
    if not notes:
        raise ValueError("Release notes are empty")
    return notes


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["version", "prepare", "verify"])
    parser.add_argument("--version")
    args = parser.parse_args()
    try:
        if args.command == "version":
            print(current_version())
        elif args.command == "prepare":
            print(prepare())
        else:
            print(verify(args.version or current_version()))
    except (ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")
