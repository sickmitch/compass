#!/usr/bin/env python3
"""Publish a verified offline set as GitHub release assets and a public JSON catalog.

Standard library only. The token is sent exclusively to api.github.com and
uploads.github.com; anonymous download probes never carry credentials.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import re
import time
import urllib.parse
from datetime import datetime
from pathlib import Path

REPOSITORY = "sickmitch/compass"
TAG = "offline-packages"
CATALOG_BRANCH = "offline-assets"
CATALOG_PATH = "offline_packages/latest.json"
BASE_URL = f"https://github.com/{REPOSITORY}/releases/download/{TAG}/"
API = "https://api.github.com"
UPLOADS = "https://uploads.github.com"
TOKEN_HOSTS = frozenset({"api.github.com", "uploads.github.com"})
TOKEN_FILE = Path("/run/secrets/compass_offline_publish_token")
AREAS = ("nord-ovest", "nord-est", "centro", "sud-isole")
ZIP = re.compile(r"(nord-ovest|nord-est|centro|sud-isole)_([0-9]{8})\.zip")
LIQUID = re.compile(r"(nord-ovest|nord-est|centro|sud-isole)_([0-9]{8})_liquid-fuels\.json\.gz")
# GitHub release assets are limited to 2 GiB each.
MAX_BYTES = 2_000_000_000
MAX_LIQUID_BYTES = 32 * 1024 * 1024
ZIP_HEADER = b"PK\x03\x04"
GZIP_HEADER = b"\x1f\x8b\x08\x00"
# raw.githubusercontent.com serves the catalog with max-age=300. Previous assets stay available
# until no client can still read the catalog that cites them.
CATALOG_CACHE_SECONDS = 360
ATTEMPTS = 3
TIMEOUT = 300
MAX_RESPONSE = 16 * 1024 * 1024
USER_AGENT = "compass-offline-publisher"


class PublicationError(RuntimeError):
    pass


class Response:
    def __init__(self, status: int, headers: dict[str, str], body: bytes):
        self.status, self.headers, self.body = status, headers, body

    def json(self):
        return json.loads(self.body) if self.body else None


def send(method: str, url: str, headers: dict[str, str], body=None, *,
         timeout: float = TIMEOUT, limit: int = MAX_RESPONSE) -> Response:
    """One HTTPS exchange. Never follows redirects, so headers never leave the given host."""
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "https" or not parts.hostname:
        raise PublicationError("Only HTTPS URLs are allowed")
    connection = http.client.HTTPSConnection(
        parts.hostname, parts.port or 443, timeout=timeout, blocksize=1024 * 1024
    )
    try:
        target = parts.path + (f"?{parts.query}" if parts.query else "")
        connection.request(method, target or "/", body=body, headers=headers)
        response = connection.getresponse()
        data = response.read(limit + 1)
        if len(data) > limit:
            raise PublicationError("Unexpectedly large HTTP response")
        return Response(response.status, {k.lower(): v for k, v in response.getheaders()}, data)
    finally:
        connection.close()


def file_sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def set_files(record: dict) -> dict:
    """The ZIPs and, in sets that have them, the gasoline and diesel files."""
    return {**record["files"], **record.get("liquid_fuels", {})}


def owned(name: str) -> re.Match | None:
    return ZIP.fullmatch(name) or LIQUID.fullmatch(name)


def validate(root: Path, record: dict) -> str:
    """Check the local set exactly as the former publisher did; return its DDMMYYYY date."""
    files = record["files"]
    if len(files) != len(AREAS) or {name.split("_")[0] for name in files} != set(AREAS):
        raise ValueError("Expected a complete four-region publication")
    dates = {name.rpartition("_")[2] for name in files}
    if len(dates) != 1:
        raise ValueError("Regional ZIPs do not share the same date")
    date = dates.pop().removesuffix(".zip")
    liquid = record.get("liquid_fuels", {})
    if liquid and set(liquid) != {f"{area}_{date}_liquid-fuels.json.gz" for area in AREAS}:
        raise ValueError("Expected gasoline and diesel files for all four regions")
    for name, metadata in set_files(record).items():
        limit = MAX_LIQUID_BYTES if name in liquid else MAX_BYTES
        if not owned(name) or not 0 < metadata["bytes"] <= limit:
            raise ValueError(f"Invalid offline ZIP or release asset size: {name}")
        path = root / name
        if path.is_symlink() or path.stat().st_size != metadata["bytes"]:
            raise ValueError(f"Offline file changed: {name}")
        if file_sha256(path) != metadata["sha256"]:
            raise ValueError(f"Offline file SHA-256 mismatch: {name}")
    datetime.strptime(date, "%d%m%Y")
    return date


def catalog_for(record: dict, base_url: str = BASE_URL) -> dict:
    catalog = {
        "schema_version": 2,
        "created_at": record["created_at"],
        "graph_family": record["graph_family"],
        "base_url": base_url,
        "files": {
            name: {"bytes": item["bytes"], "sha256": item["sha256"]}
            for name, item in record["files"].items()
        },
    }
    if liquid := record.get("liquid_fuels"):
        # A separate key: installed clients ignore it, but reject a fifth entry in `files`.
        catalog["liquid_fuels"] = {
            name: {"bytes": item["bytes"], "sha256": item["sha256"]}
            for name, item in liquid.items()
        }
    return catalog


class GitHub:
    def __init__(self, token: str, *, repository: str = REPOSITORY, transport=send,
                 sleep=time.sleep, log=print):
        if not token or any(c.isspace() for c in token):
            raise PublicationError("Invalid publication token file")
        self._token = token
        self.repository = repository
        self.transport = transport
        self.sleep = sleep
        self.log = log

    def _headers(self, url: str, extra: dict[str, str] | None = None) -> dict[str, str]:
        headers = {"User-Agent": USER_AGENT, "Accept": "application/vnd.github+json",
                   "X-GitHub-Api-Version": "2022-11-28", **(extra or {})}
        parts = urllib.parse.urlsplit(url)
        if parts.scheme == "https" and parts.hostname in TOKEN_HOSTS and parts.port in {None, 443}:
            headers["Authorization"] = f"Bearer {self._token}"
        return headers

    def call(self, method: str, url: str, *, payload=None, expect=(200,),
             idempotent: bool = True) -> Response:
        body = None if payload is None else json.dumps(payload).encode()
        extra = {} if body is None else {"Content-Type": "application/json"}
        for attempt in range(ATTEMPTS):
            try:
                response = self.transport(method, url, self._headers(url, extra), body)
            except (OSError, http.client.HTTPException) as error:
                if not idempotent or attempt + 1 == ATTEMPTS:
                    raise PublicationError(f"{method} {redact(url)} failed: "
                                           f"{type(error).__name__}") from error
            else:
                if response.status in expect:
                    return response
                if not (idempotent and (response.status >= 500 or response.status == 429)) \
                        or attempt + 1 == ATTEMPTS:
                    raise PublicationError(
                        f"{method} {redact(url)} returned HTTP {response.status}: "
                        f"{api_message(response)}")
            self.log(f"Retrying {method} {redact(url)} ({attempt + 1}/{ATTEMPTS - 1})", flush=True)
            self.sleep(2 ** attempt)
        raise AssertionError("unreachable")

    def repo(self, path: str) -> str:
        return f"{API}/repos/{self.repository}{path}"

    def release(self, tag: str = TAG) -> dict:
        release = self.call("GET", self.repo(f"/releases/tags/{tag}")).json()
        if release.get("draft") or not release.get("prerelease"):
            raise PublicationError(f"Release {tag} must be a published prerelease")
        if release.get("immutable"):
            raise PublicationError(f"Release {tag} is immutable; assets cannot be replaced")
        return release

    def assets(self, release_id: int) -> list[dict]:
        found, page = [], 1
        while True:
            batch = self.call("GET", self.repo(
                f"/releases/{release_id}/assets?per_page=100&page={page}")).json()
            found.extend(batch)
            if len(batch) < 100:
                return found
            page += 1

    def asset(self, asset_id: int) -> dict:
        return self.call("GET", self.repo(f"/releases/assets/{asset_id}")).json()

    def delete_asset(self, asset_id: int) -> None:
        self.call("DELETE", self.repo(f"/releases/assets/{asset_id}"), expect=(204, 404))

    def upload(self, release_id: int, path: Path, size: int) -> dict:
        query = urllib.parse.urlencode({"name": path.name})
        url = f"{UPLOADS}/repos/{self.repository}/releases/{release_id}/assets?{query}"
        kind = "application/zip" if path.suffix == ".zip" else "application/gzip"
        headers = self._headers(url, {"Content-Type": kind,
                                      "Content-Length": str(size)})
        with path.open("rb") as stream:
            response = self.transport("POST", url, headers, stream)
        if response.status != 201:
            raise PublicationError(f"Upload of {path.name} returned HTTP {response.status}: "
                                   f"{api_message(response)}")
        return response.json()

    def catalog(self, branch: str = CATALOG_BRANCH, path: str = CATALOG_PATH):
        query = urllib.parse.urlencode({"ref": branch})
        response = self.call("GET", self.repo(f"/contents/{path}?{query}"), expect=(200, 404))
        if response.status == 404:
            return None, None
        item = response.json()
        return json.loads(base64.b64decode(item["content"])), item["sha"]

    def write_catalog(self, catalog: dict, sha: str | None, message: str,
                      branch: str = CATALOG_BRANCH, path: str = CATALOG_PATH) -> None:
        payload = {
            "message": message, "branch": branch,
            "content": base64.b64encode((json.dumps(catalog, indent=2) + "\n").encode()).decode(),
            "committer": {"name": "Compass Offline Assets",
                          "email": "compass-offline-assets@users.noreply.github.com"},
        }
        if sha is not None:
            payload["sha"] = sha
        # Not retried: a lost response followed by a retry would fail the sha check anyway.
        self.call("PUT", self.repo(f"/contents/{path}"), payload=payload, expect=(200, 201),
                  idempotent=False)


def redact(url: str) -> str:
    parts = urllib.parse.urlsplit(url)
    return f"{parts.scheme}://{parts.hostname}{parts.path}"


def api_message(response: Response) -> str:
    try:
        return str(response.json().get("message", ""))[:200]
    except (ValueError, AttributeError):
        return ""


def asset_ok(asset: dict, metadata: dict) -> bool:
    return (asset.get("state") == "uploaded" and asset.get("size") == metadata["bytes"]
            and asset.get("digest") == f"sha256:{metadata['sha256']}")


def probe(url: str, size: int, *, header: bytes = ZIP_HEADER, transport=send,
          sleep=time.sleep, log=print) -> None:
    """Anonymous 4-byte Range request, following HTTPS redirects without credentials."""
    for attempt in range(ATTEMPTS):
        current, problem = url, None
        try:
            for _ in range(6):
                response = transport("GET", current, {
                    "User-Agent": USER_AGENT, "Range": "bytes=0-3",
                    "Accept-Encoding": "identity",
                }, None, limit=1024)
                if response.status in {301, 302, 303, 307, 308}:
                    current = urllib.parse.urljoin(current, response.headers.get("location", ""))
                    if urllib.parse.urlsplit(current).scheme != "https":
                        raise PublicationError("Download redirect leaves HTTPS")
                    continue
                if response.status != 206:
                    problem = f"HTTP {response.status}"
                elif response.headers.get("content-range") != f"bytes 0-3/{size}":
                    problem = "unexpected Content-Range"
                elif response.body != header:
                    problem = "response is not the published file"
                else:
                    return
                break
            else:
                problem = "too many redirects"
        except (OSError, http.client.HTTPException) as error:
            problem = type(error).__name__
        if attempt + 1 == ATTEMPTS:
            raise PublicationError(f"Anonymous download check failed for {redact(url)}: {problem}")
        log(f"Download check retry for {redact(url)}: {problem}", flush=True)
        sleep(5 * 2 ** attempt)


def prune(github: GitHub, release_id: int, catalog: dict) -> None:
    """Keep only the set cited by the public catalog; delete only files of regional sets."""
    current, _ = github.catalog()
    if current != catalog:
        raise PublicationError("The public catalog does not cite this set; keeping previous assets")
    failed = []
    for item in github.assets(release_id):
        if not owned(item["name"]) or item["name"] in set_files(catalog):
            continue
        try:
            github.delete_asset(item["id"])
        except PublicationError as error:
            failed.append(f"{item['name']} ({error})")
        else:
            github.log(f"Removed obsolete release asset: {item['name']}", flush=True)
    if failed:
        raise PublicationError(f"not removed: {', '.join(failed)}")


def publish(root: Path, record: dict, github: GitHub, *, transport=send,
            sleep=time.sleep) -> None:
    validate(root, record)
    catalog = catalog_for(record)
    remote, sha = github.catalog()
    if remote is not None and datetime.fromisoformat(remote["created_at"]) > datetime.fromisoformat(
        record["created_at"]
    ):
        raise PublicationError("The public catalog already contains a newer publication")
    cited = set(set_files(remote)) if remote is not None else set()
    files = set_files(record)

    # a. The fixed prerelease must exist and accept asset replacement.
    release = github.release()
    existing = {asset["name"]: asset for asset in github.assets(release["id"])}

    # b, c. Upload missing or damaged assets and verify what the API reports.
    for name, metadata in files.items():
        asset = existing.get(name)
        if asset is not None and asset_ok(asset, metadata):
            github.log(f"Release asset already verified: {name}", flush=True)
            continue
        for attempt in range(ATTEMPTS):
            if asset is not None:
                if name in cited:
                    raise PublicationError(f"Cited release asset is damaged: {name}")
                github.log(f"Replacing incomplete or mismatched asset: {name}", flush=True)
                github.delete_asset(asset["id"])
            try:
                asset = github.upload(release["id"], root / name, metadata["bytes"])
                if asset.get("digest") is None:
                    asset = github.asset(asset["id"])
                if asset_ok(asset, metadata):
                    github.log(f"Uploaded release asset: {name}", flush=True)
                    break
                problem = "state, size or digest mismatch"
            except (OSError, http.client.HTTPException, PublicationError) as error:
                problem = type(error).__name__
                # The upload may have completed although its response was lost.
                asset = {a["name"]: a for a in github.assets(release["id"])}.get(name)
                if asset is not None and asset_ok(asset, metadata):
                    github.log(f"Uploaded release asset: {name}", flush=True)
                    break
            if attempt + 1 == ATTEMPTS:
                raise PublicationError(f"Upload of {name} failed: {problem}")
            github.log(f"Upload retry for {name}: {problem}", flush=True)
            sleep(2 ** attempt)

    # d. Every asset must be anonymously downloadable before the catalog references it.
    for name, metadata in files.items():
        probe(catalog["base_url"] + name, metadata["bytes"],
              header=ZIP_HEADER if ZIP.fullmatch(name) else GZIP_HEADER,
              transport=transport, sleep=sleep, log=github.log)

    # e. Optimistic concurrency through the blob sha of the catalog we read.
    if remote == catalog:
        github.log("Public catalog already current", flush=True)
    else:
        github.write_catalog(catalog, sha, f"Publish regional packages {record['created_at'][:10]}")
        github.log(f"Public catalog updated: {CATALOG_BRANCH}:{CATALOG_PATH}", flush=True)
        if any(owned(name) and name not in files for name in existing):
            github.log(f"Removing previous sets in {CATALOG_CACHE_SECONDS} seconds", flush=True)
            sleep(CATALOG_CACHE_SECONDS)

    # f. Cleanup never fails a completed publication. A rerun of the same set repeats it.
    try:
        prune(github, release["id"], catalog)
    except (OSError, http.client.HTTPException, PublicationError, KeyError, ValueError) as error:
        github.log(f"WARNING: release asset cleanup failed: {type(error).__name__}: {error}",
                   flush=True)


def read_token(path: Path) -> str:
    if not path.is_file() or not path.stat().st_size:
        raise PublicationError("Provision the offline publication token before publication")
    return path.read_text().strip()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("marker", type=Path)
    args = parser.parse_args()
    publish(args.marker.parent, json.loads(args.marker.read_text()),
            GitHub(read_token(TOKEN_FILE)))
