import json
import os
import subprocess
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "require-backend-security-gates.sh"
SHA = "1" * 40
REPOSITORY = "example/compass"


def run_record(number, **overrides):
    return {
        "run_number": number,
        "head_sha": SHA,
        "head_branch": "main",
        "head_repository": {"full_name": REPOSITORY},
        "event": "push",
        "status": "completed",
        "conclusion": "success",
        "updated_at": datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "html_url": f"https://github.com/{REPOSITORY}/actions/runs/{number}",
        **overrides,
    }


@pytest.fixture
def check_gate(tmp_path, monkeypatch):
    gh = tmp_path / "gh"
    gh.write_text("""#!/bin/bash
set -eu
endpoint="repos/$GITHUB_REPOSITORY/actions/workflows/security.yml/runs"
query="-f branch=main -f head_sha=$GITHUB_SHA -F per_page=100"
test "$*" = "api --method GET $endpoint $query"
jq -c '.[0]' "$FIXTURE_DIR/response"
if [[ $(jq length "$FIXTURE_DIR/response") -gt 1 ]]; then
    jq '.[1:]' "$FIXTURE_DIR/response" > "$FIXTURE_DIR/next"
    mv "$FIXTURE_DIR/next" "$FIXTURE_DIR/response"
fi
""")
    sleep = tmp_path / "sleep"
    sleep.write_text("#!/bin/sh\nexit 0\n")
    for executable in (gh, sleep):
        executable.chmod(0o700)
    monkeypatch.setenv("PATH", f"{tmp_path}:{os.environ['PATH']}")
    monkeypatch.setenv("FIXTURE_DIR", str(tmp_path))
    monkeypatch.setenv("GITHUB_REPOSITORY", REPOSITORY)
    monkeypatch.setenv("GITHUB_SHA", SHA)

    def invoke(*responses):
        (tmp_path / "response").write_text(
            json.dumps([{"workflow_runs": runs} for runs in responses]),
        )
        return subprocess.run(
            ["bash", str(SCRIPT)], capture_output=True, text=True, timeout=20, check=False,
        )

    return invoke


def test_reuses_success_from_the_dispatched_main_commit(check_gate):
    result = check_gate([
        run_record(2, head_sha="2" * 40),
        run_record(1),
        run_record(3, head_branch="feature"),
        run_record(4, head_repository={"full_name": "fork/compass"}),
        run_record(5, event="pull_request"),
        run_record(6, event="schedule"),
    ])
    assert result.returncode == 0
    assert "/actions/runs/1" in result.stdout


def test_waits_for_matching_main_run_and_accepts_a_manual_rerun(check_gate):
    result = check_gate(
        [run_record(1, head_sha="2" * 40)],
        [run_record(1, status="in_progress", conclusion=None)],
        [run_record(1), run_record(2, event="workflow_dispatch")],
    )
    assert result.returncode == 0
    assert "Waiting" in result.stdout
    assert "/actions/runs/2" in result.stdout


@pytest.mark.parametrize("conclusion", ["failure", "cancelled", "skipped"])
def test_failed_newest_gate_cannot_fall_back_to_an_older_success(check_gate, conclusion):
    result = check_gate([run_record(1), run_record(2, conclusion=conclusion)])
    assert result.returncode != 0
    assert f"ended with {conclusion}" in result.stderr


def test_stale_success_requires_rerunning_the_exact_commit(check_gate):
    yesterday = (datetime.now(UTC) - timedelta(days=2)).strftime("%Y-%m-%dT%H:%M:%SZ")
    result = check_gate([run_record(1, updated_at=yesterday)])
    assert result.returncode != 0
    assert "older than 24 hours" in result.stderr
    assert "/actions/runs/1" in result.stderr
