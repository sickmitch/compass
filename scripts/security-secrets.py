#!/usr/bin/env python3
"""Reject tracked private configuration; emit locations and key names, never secret values.

Complements Gitleaks' token/signature detection. --history audits all reachable Git refs
without rewriting history. --staged scans the index for the pre-commit hook.
"""

import argparse
import json
import re
import subprocess
from pathlib import Path
from urllib.parse import unquote, urlsplit

SENSITIVE = re.compile(r"(?:PASSWORD|SECRET|TOKEN|API_KEY|PRIVATE_KEY|DATABASE_URL)$")
ASSIGNMENT = re.compile(r"^\s*(?:export\s+)?([A-Z][A-Z0-9_]*)\s*=\s*(.*?)\s*$")
PLACEHOLDER = re.compile(r"^(?:|replace[-_].*|change[-_].*|<[^>]+>|\$\{.*\})$", re.I)


def private_path(path: str) -> bool:
    name = Path(path).name
    return (name == ".env" or name.startswith(".env.")) and name != ".env.example"


def env_template(path: str) -> bool:
    return Path(path).name == ".env.example" or path == "deploy/security/public.env.example"


def findings(path: str, content: str) -> list[dict]:
    result = []
    if private_path(path):
        result.append({"path": path, "rule": "private-environment-file"})
    if not (private_path(path) or env_template(path)):
        return result
    for number, line in enumerate(content.splitlines(), 1):
        match = ASSIGNMENT.match(line)
        if match is None or not SENSITIVE.search(match[1]):
            continue
        value = match[2].strip("\"'")
        if match[1].endswith("DATABASE_URL") and "://" in value:
            try:
                password = urlsplit(value).password
            except ValueError:
                password = None
            if password is not None:
                value = unquote(password)
        if not PLACEHOLDER.fullmatch(value):
            result.append(
                {"path": path, "line": number, "key": match[1], "rule": "non-placeholder-secret"}
            )
    return result


def git(*args: str) -> bytes:
    return subprocess.check_output(["git", *args], stderr=subprocess.DEVNULL)


def scan(*, history: bool = False, staged: bool = False) -> list[dict]:
    result = []
    if history:
        seen = set()
        for commit in git("rev-list", "--all").decode().splitlines():
            for row in git("ls-tree", "-rz", commit).split(b"\0"):
                if not row:
                    continue
                meta, raw_path = row.split(b"\t", 1)
                path = raw_path.decode("utf-8", errors="replace")
                if not private_path(path) and not env_template(path):
                    continue
                oid = meta.split()[2].decode()
                if (oid, path) in seen:
                    continue
                seen.add((oid, path))
                content = git("cat-file", "blob", oid).decode("utf-8", errors="replace")
                result.extend(dict(item, commit=commit) for item in findings(path, content))
    else:
        selection = ["--cached"] if staged else ["--cached", "--others", "--exclude-standard"]
        for raw_path in git("ls-files", "-z", *selection).split(b"\0"):
            if not raw_path:
                continue
            path = raw_path.decode("utf-8", errors="replace")
            if not private_path(path) and not env_template(path):
                continue
            if staged:
                content = git("show", ":" + path).decode("utf-8", errors="replace")
            else:
                file = Path(path)
                if not file.is_file():
                    continue
                content = file.read_text(errors="replace")
            result.extend(findings(path, content))
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--history", action="store_true")
    modes.add_argument("--staged", action="store_true")
    args = parser.parse_args()
    results = scan(history=args.history, staged=args.staged)
    print(json.dumps({"findings": results, "count": len(results)}, sort_keys=True))
    raise SystemExit(bool(results))
