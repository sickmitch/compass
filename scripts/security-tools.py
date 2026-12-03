#!/usr/bin/env python3
"""Install pinned scanners after SHA-256 verification (Linux x86_64 CI/local tooling)."""

import argparse
import hashlib
import io
import os
import tarfile
import urllib.request
from pathlib import Path

# Digests independently read from official release asset metadata; update deliberately.
TOOLS = {
    "gitleaks": (
        "https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/"
        "gitleaks_8.30.1_linux_x64.tar.gz",
        "551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb",
    ),
    "grype": (
        "https://github.com/anchore/grype/releases/download/v0.122.1/"
        "grype_0.122.1_linux_amd64.tar.gz",
        "f1ba7e2917ee1395618de20a98da0aa7c0fb1788927797651047c50502a37538",
    ),
}


def install(name: str, directory: Path) -> Path:
    url, digest = TOOLS[name]
    # URL is a fixed HTTPS release asset above, never caller-supplied.
    with urllib.request.urlopen(url, timeout=60) as response:  # nosec B310
        content = response.read(100 * 1024 * 1024 + 1)
    if hashlib.sha256(content).hexdigest() != digest:
        raise ValueError("Scanner archive checksum mismatch")
    with tarfile.open(fileobj=io.BytesIO(content), mode="r:gz") as archive:
        member = archive.getmember(name)
        if not member.isfile() or member.size > 200 * 1024 * 1024:
            raise ValueError("Invalid scanner archive member")
        stream = archive.extractfile(member)
        if stream is None:
            raise ValueError("Scanner executable missing")
        executable = stream.read()
    directory.mkdir(parents=True, exist_ok=True)
    target = directory / name
    temporary = directory / (name + ".part")
    temporary.write_bytes(executable)
    temporary.chmod(0o755)
    os.replace(temporary, target)
    return target


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tool", choices=TOOLS)
    parser.add_argument("--directory", type=Path, default=Path(".security-tools"))
    args = parser.parse_args()
    print(install(args.tool, args.directory))
