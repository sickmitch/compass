#!/usr/bin/env python3
"""Publish a verified catalog using an isolated Git checkout and a read-only secret file."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
from datetime import datetime
from pathlib import Path

REMOTE = "https://github.com/sickmitch/compass.git"
REF = "refs/heads/offline-assets"
ZIP = re.compile(r"(nord-ovest|nord-est|centro|sud-isole)_[0-9]{8}\.zip")
MAX_BYTES = 2_000_000_000
ATTRIBUTES = "offline_assets/*.zip filter=lfs diff=lfs merge=lfs -text\n"
ATTRIBUTES += "offline_assets/*.json text eol=lf\n"
POINTER = re.compile(
    rb"version https://git-lfs.github.com/spec/v1\noid sha256:([a-f0-9]{64})\nsize (\d+)\n"
)


def publish(root: Path, record: dict, token_file: Path, budget: int, remote: str = REMOTE) -> None:
    files = record["files"]
    aliases = {name.split("_")[0] for name in files}
    if len(files) != 4 or aliases != {"nord-ovest", "nord-est", "centro", "sud-isole"}:
        raise ValueError("Expected a complete four-region Git LFS publication")
    if len({name.rpartition("_")[2] for name in files}) != 1:
        raise ValueError("Regional ZIPs do not share the same date")
    for name, metadata in files.items():
        if not ZIP.fullmatch(name) or not 0 < metadata["bytes"] <= MAX_BYTES:
            raise ValueError(f"Invalid offline ZIP or Git LFS size: {name}")
        path = root / name
        if path.is_symlink() or path.stat().st_size != metadata["bytes"]:
            raise ValueError(f"Offline ZIP changed: {name}")
        with path.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != metadata["sha256"]:
                raise ValueError(f"Offline ZIP SHA-256 mismatch: {name}")

    if remote == REMOTE and (not token_file.is_file() or not token_file.stat().st_size):
        raise RuntimeError("Provision the offline Git LFS token before publication")
    with tempfile.TemporaryDirectory(prefix=".compass-lfs-", dir=root) as temp:
        sandbox = Path(temp)
        checkout = sandbox / "repo"
        checkout.mkdir()
        askpass = sandbox / "askpass"
        askpass.write_text(
            '#!/bin/sh\ncase "$1" in *Username*) echo x-access-token;; '
            '*) cat "$COMPASS_LFS_TOKEN_PATH";; esac\n'
        )
        askpass.chmod(0o700)
        env = {
            "PATH": os.environ["PATH"], "HOME": temp, "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_TERMINAL_PROMPT": "0", "GIT_ASKPASS": str(askpass),
            "GIT_LFS_SKIP_SMUDGE": "1", "COMPASS_LFS_TOKEN_PATH": str(token_file),
        }

        def git(*args: str, retries: int = 1) -> bytes:
            for attempt in range(retries):
                try:
                    result = subprocess.run(
                        ["git", *args], cwd=checkout, env=env, capture_output=True,
                        timeout=3600, check=True,
                    )
                    return result.stdout.strip()
                except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
                    if attempt + 1 == retries:
                        raise RuntimeError(f"Git LFS publication failed at '{args[0]}'") from error
                    print(f"Git '{args[0]}' retry {attempt + 1}", flush=True)
                    time.sleep(2**attempt)
            raise AssertionError("Invalid retry count")

        git("init", "--initial-branch=offline-assets")
        git("config", "user.name", "Compass Offline Assets")
        git("config", "user.email", "compass-offline-assets@users.noreply.github.com")
        git("lfs", "install", "--local")
        git("remote", "add", "origin", remote)
        history = {}
        if git("ls-remote", "origin", REF, retries=3):
            git("fetch", "--no-tags", "origin", REF, retries=3)
            git("reset", "--hard", "FETCH_HEAD")
            current = checkout / "offline_assets/latest.json"
            if current.exists() and datetime.fromisoformat(
                json.loads(current.read_text())["created_at"]
            ) > datetime.fromisoformat(record["created_at"]):
                raise RuntimeError("The remote already contains a newer publication")
            for line in git("rev-list", "--objects", "HEAD").splitlines():
                oid, _, path = line.partition(b" ")
                if not path.startswith(b"offline_assets/") or not path.endswith(b".zip"):
                    continue
                if int(git("cat-file", "-s", oid.decode())) > 1024:
                    continue
                match = POINTER.fullmatch(git("cat-file", "blob", oid.decode()) + b"\n")
                if match is not None:
                    history[match[1].decode()] = int(match[2])
        for details in record["files"].values():
            history[details["sha256"]] = details["bytes"]
        total = sum(history.values())
        if budget > 0 and total > budget:
            raise RuntimeError(f"Historical Git LFS budget exceeded: {total} > {budget} bytes")
        print(f"Git LFS reachable ZIP objects after publish: {total} bytes", flush=True)

        output = checkout / "offline_assets"
        if output.exists():
            shutil.rmtree(output)
        output.mkdir()
        (checkout / ".gitattributes").write_text(ATTRIBUTES)
        for name in record["files"]:
            os.link(root / name, output / name)
        (output / "latest.json").write_text(json.dumps(record, indent=2) + "\n")
        git("add", "-A", "--", ".gitattributes", "offline_assets")
        for name, details in record["files"].items():
            blob = git("show", f":offline_assets/{name}")
            expected = f"oid sha256:{details['sha256']}\nsize {details['bytes']}".encode()
            if blob != b"version https://git-lfs.github.com/spec/v1\n" + expected:
                raise RuntimeError(f"Git index does not contain the expected LFS pointer: {name}")
        if git("diff", "--cached", "--name-only"):
            git("commit", "-m", f"Publish regional packages {record['created_at'][:10]}")
        git("push", "origin", f"HEAD:{REF}", retries=3)
        print(f"Offline publication committed to {REF}: {git('rev-parse', 'HEAD').decode()}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("marker", type=Path)
    args = parser.parse_args()
    publish(
        args.marker.parent, json.loads(args.marker.read_text()),
        Path("/run/secrets/compass_offline_lfs_token"),
        int(os.environ.get("COMPASS_OFFLINE_LFS_BUDGET_BYTES", str(10 * 1024**3))),
    )
