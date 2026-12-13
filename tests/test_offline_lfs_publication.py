import hashlib
import importlib.util
import json
import shutil
import subprocess

import pytest

spec = importlib.util.spec_from_file_location("offline_lfs", "tools/publish-offline-lfs.py")
publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publisher)


def test_git_lfs_publication_rotates_branch_and_counts_historical_objects(tmp_path):
    if not shutil.which("git-lfs"):
        pytest.skip("Git LFS executable not installed")
    remote = tmp_path / "remote.git"
    subprocess.run(["git", "init", "--bare", str(remote)], check=True, capture_output=True)

    def publication(date: str, day: int):
        record = {"schema_version": 1, "graph_family": "a" * 64,
                  "created_at": f"2026-12-{day:02d}T12:00:00+01:00", "files": {}}
        for area in ("nord-ovest", "nord-est", "centro", "sud-isole"):
            name = f"{area}_{date}.zip"
            body = name.encode()
            (tmp_path / name).write_bytes(body)
            record["files"][name] = {
                "bytes": len(body), "sha256": hashlib.sha256(body).hexdigest(),
            }
        return record

    def git(*args):
        return subprocess.check_output(["git", f"--git-dir={remote}", *args], text=True)

    first = publication("13122026", 13)
    second = publication("20122026", 20)
    publisher.publish(tmp_path, first, tmp_path / "unused", 0, remote=str(remote))
    before = git("rev-parse", publisher.REF)
    first_sha = next(iter(first["files"].values()))["sha256"]
    assert (remote / "lfs/objects" / first_sha[:2] / first_sha[2:4] / first_sha).exists()
    latest_bytes = sum(item["bytes"] for item in second["files"].values())
    with pytest.raises(RuntimeError, match="Historical Git LFS budget"):
        publisher.publish(tmp_path, second, tmp_path / "unused", latest_bytes, remote=str(remote))
    assert git("rev-parse", publisher.REF) == before
    publisher.publish(tmp_path, second, tmp_path / "unused", 0, remote=str(remote))
    files = git("ls-tree", "-r", "--name-only", publisher.REF).splitlines()
    assert set(files) == {
        ".gitattributes", "offline_assets/latest.json",
        *(f"offline_assets/{name}" for name in second["files"]),
    }
    assert json.loads(git("show", f"{publisher.REF}:offline_assets/latest.json")) == second
    assert git("for-each-ref", "--format=%(refname)", "refs/heads").splitlines() == [publisher.REF]
    checkout = tmp_path / "consumer"
    subprocess.run(
        ["git", "-c", "filter.lfs.required=true", "-c", "filter.lfs.smudge=git-lfs smudge -- %f",
         "clone", "--branch", "offline-assets", str(remote), str(checkout)],
        check=True, capture_output=True,
    )
    for name in second["files"]:
        assert (checkout / "offline_assets" / name).read_bytes() == (tmp_path / name).read_bytes()

    after = git("rev-parse", publisher.REF)
    publisher.publish(tmp_path, second, tmp_path / "unused", 0, remote=str(remote))
    assert git("rev-parse", publisher.REF) == after
    with pytest.raises(RuntimeError, match="newer publication"):
        publisher.publish(tmp_path, first, tmp_path / "unused", 0, remote=str(remote))
