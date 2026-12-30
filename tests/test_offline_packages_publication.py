import base64
import hashlib
import importlib.util
import json
import urllib.parse

import pytest

spec = importlib.util.spec_from_file_location(
    "offline_packages", "docker_host/tools/publish-offline-packages.py"
)
publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publisher)

TOKEN = "fixture-token-value"
AREAS = ("nord-ovest", "nord-est", "centro", "sud-isole")


def publication(root, date, day):
    record = {"schema_version": 1, "graph_family": "a" * 64,
              "created_at": f"2026-12-{day:02d}T03:00:00+01:00", "files": {}}
    for area in AREAS:
        name = f"{area}_{date}.zip"
        body = b"PK\x03\x04" + name.encode()
        (root / name).write_bytes(body)
        record["files"][name] = {"bytes": len(body), "sha256": hashlib.sha256(body).hexdigest()}
    return record


def with_liquid_fuels(root, record):
    record["liquid_fuels"] = {}
    for zip_name in record["files"]:
        name = zip_name.replace(".zip", "_liquid-fuels.json.gz")
        body = b"\x1f\x8b\x08\x00" + name.encode()
        (root / name).write_bytes(body)
        record["liquid_fuels"][name] = {
            "bytes": len(body), "sha256": hashlib.sha256(body).hexdigest(),
        }
    return record


class FakeGitHub:
    """In-memory REST API, release download redirector and signed asset host."""

    def __init__(self, root, *, prerelease=True, immutable=False):
        self.root = root
        self.release = {"id": 7, "tag_name": "offline-packages", "draft": False,
                        "prerelease": prerelease, "immutable": immutable}
        self.assets, self.next_id = {}, 100
        self.catalog, self.catalog_sha = None, None
        self.log, self.fail = [], {}
        self.digest_override = {}

    def add_asset(self, name, body, state="uploaded"):
        self.next_id += 1
        self.assets[name] = {"id": self.next_id, "name": name, "size": len(body),
                             "state": state, "body": body,
                             "digest": f"sha256:{hashlib.sha256(body).hexdigest()}"}
        return self.assets[name]

    def public(self, asset):
        return {k: v for k, v in asset.items() if k != "body"}

    def reply(self, status, payload=None, headers=None):
        body = b"" if payload is None else json.dumps(payload).encode()
        return publisher.Response(status, headers or {}, body)

    def __call__(self, method, url, headers, body=None, *, limit=None):
        parts = urllib.parse.urlsplit(url)
        query = urllib.parse.parse_qs(parts.query)
        host, path = parts.hostname, parts.path
        authorized = headers.get("Authorization")
        self.log.append((method, host, path))
        # The token reaches only the GitHub API and upload hosts, never download hosts.
        assert TOKEN not in json.dumps(headers) or host in {"api.github.com",
                                                             "uploads.github.com"}
        if (method, path) in self.fail:
            return self.reply(self.fail[(method, path)], {"message": "injected"})
        if host == "github.com":
            assert authorized is None
            name = path.rsplit("/", 1)[1]
            if name not in self.assets:
                return self.reply(404)
            return self.reply(302, headers={
                "location": f"https://release-assets.example/{name}?sig=temporary"})
        if host == "release-assets.example":
            assert authorized is None and headers["Range"] == "bytes=0-3"
            body = self.assets[path[1:]]["body"]
            return publisher.Response(206, {"content-range": f"bytes 0-3/{len(body)}"}, body[:4])
        assert authorized == f"Bearer {TOKEN}"
        repo = "/repos/sickmitch/compass"
        if host == "uploads.github.com":
            assert method == "POST" and path == f"{repo}/releases/7/assets"
            name = query["name"][0]
            assert name not in self.assets, "GitHub rejects duplicate asset names"
            data = body.read()
            assert len(data) == int(headers["Content-Length"])
            asset = self.add_asset(name, data)
            if name in self.digest_override:
                asset["digest"] = self.digest_override[name]
            return self.reply(201, self.public(asset))
        if path == f"{repo}/releases/tags/offline-packages":
            return self.reply(200, self.release)
        if path == f"{repo}/releases/7/assets":
            return self.reply(200, [self.public(a) for a in self.assets.values()])
        if path.startswith(f"{repo}/releases/assets/"):
            asset_id = int(path.rsplit("/", 1)[1])
            match = [n for n, a in self.assets.items() if a["id"] == asset_id]
            if method == "DELETE":
                for n in match:
                    del self.assets[n]
                return self.reply(204)
            return self.reply(200, self.public(self.assets[match[0]]))
        if path == f"{repo}/contents/offline_packages/latest.json":
            if method == "GET":
                assert query["ref"] == ["offline-assets"]
                if self.catalog is None:
                    return self.reply(404, {"message": "Not Found"})
                return self.reply(200, {"sha": self.catalog_sha, "content": base64.b64encode(
                    json.dumps(self.catalog).encode()).decode()})
            payload = json.loads(body)
            assert payload["branch"] == "offline-assets"
            if payload.get("sha") != self.catalog_sha:
                return self.reply(409, {"message": "sha mismatch"})
            self.catalog = json.loads(base64.b64decode(payload["content"]))
            self.catalog_sha = hashlib.sha1(base64.b64decode(payload["content"])).hexdigest()
            return self.reply(200, {})
        raise AssertionError(f"Unexpected request {method} {url}")


def run(root, record, fake, messages=None):
    log = (lambda *a, **k: messages.append(a[0])) if messages is not None else (
        lambda *a, **k: None)
    github = publisher.GitHub(TOKEN, transport=fake, sleep=lambda s: None, log=log)
    publisher.publish(root, record, github, transport=fake, sleep=lambda s: None)


def steps(fake, method, host=None):
    return [i for i, entry in enumerate(fake.log)
            if entry[0] == method and (host is None or entry[1] == host)]


def test_publishes_assets_then_probes_then_catalog_then_cleanup(tmp_path):
    fake = FakeGitHub(tmp_path)
    for date in ("06122026", "13122026"):
        for area in AREAS:
            fake.add_asset(f"{area}_{date}.zip", b"PK\x03\x04old")
    fake.add_asset("notes.txt", b"not a package")
    fake.add_asset("compass-0.1.0.apk", b"apk")
    record = publication(tmp_path, "20122026", 20)
    messages = []
    run(tmp_path, record, fake, messages)

    assert fake.catalog == {
        "schema_version": 2, "created_at": record["created_at"],
        "graph_family": record["graph_family"],
        "base_url": "https://github.com/sickmitch/compass/releases/download/offline-packages/",
        "files": record["files"],
    }
    uploads, probes = steps(fake, "POST"), steps(fake, "GET", "release-assets.example")
    put, deletes = steps(fake, "PUT"), steps(fake, "DELETE")
    assert steps(fake, "GET")[0] < steps(fake, "GET")[1] < uploads[0]
    assert len(uploads) == 4 and len(probes) == 4
    assert max(uploads) < min(probes) < max(probes) < put[0] < min(deletes)
    # Only the published set survives, unrelated names are never touched.
    assert sorted(fake.assets) == sorted(
        ["notes.txt", "compass-0.1.0.apk",
         *(f"{a}_20122026.zip" for a in AREAS)])
    assert not any(TOKEN in message for message in messages)


def test_gasoline_and_diesel_files_use_their_own_catalog_key(tmp_path):
    fake = FakeGitHub(tmp_path)
    for day in (6, 13, 20):
        record = with_liquid_fuels(tmp_path, publication(tmp_path, f"{day:02d}122026", day))
        run(tmp_path, record, fake)
    # Installed clients require exactly four entries in `files` and ignore unknown keys.
    assert fake.catalog["files"] == record["files"] and len(record["files"]) == 4
    assert fake.catalog["liquid_fuels"] == record["liquid_fuels"]
    assert max(steps(fake, "GET", "release-assets.example")) < max(steps(fake, "PUT"))
    assert set(fake.assets) == set(record["files"]) | set(record["liquid_fuels"])


@pytest.mark.parametrize("change", ["missing", "wrong date", "tampered"])
def test_invalid_gasoline_and_diesel_files_stop_before_any_request(tmp_path, change):
    fake = FakeGitHub(tmp_path)
    record = with_liquid_fuels(tmp_path, publication(tmp_path, "20122026", 20))
    name = "centro_20122026_liquid-fuels.json.gz"
    if change == "tampered":
        (tmp_path / name).write_bytes(b"x" * record["liquid_fuels"][name]["bytes"])
    else:
        item = record["liquid_fuels"].pop(name)
        if change == "wrong date":
            record["liquid_fuels"][name.replace("20122026", "13122026")] = item
    with pytest.raises(ValueError):
        run(tmp_path, record, fake)
    assert fake.log == []


def test_rerun_is_idempotent_and_older_set_is_rejected(tmp_path):
    fake = FakeGitHub(tmp_path)
    older = publication(tmp_path, "13122026", 13)
    record = publication(tmp_path, "20122026", 20)
    run(tmp_path, record, fake)
    fake.log.clear()
    run(tmp_path, record, fake)
    assert not steps(fake, "POST") and not steps(fake, "PUT") and not steps(fake, "DELETE")
    fake.log.clear()
    with pytest.raises(publisher.PublicationError, match="newer publication"):
        run(tmp_path, older, fake)
    assert not steps(fake, "POST") and not steps(fake, "PUT")


def test_incomplete_uncited_asset_is_replaced(tmp_path):
    fake = FakeGitHub(tmp_path)
    record = publication(tmp_path, "20122026", 20)
    broken = fake.add_asset("centro_20122026.zip", b"PK\x03", state="starter")
    wrong = fake.add_asset("sud-isole_20122026.zip", b"PK\x03\x04other")
    run(tmp_path, record, fake)
    assert ("DELETE", "api.github.com",
            f"/repos/sickmitch/compass/releases/assets/{broken['id']}") in fake.log
    assert ("DELETE", "api.github.com",
            f"/repos/sickmitch/compass/releases/assets/{wrong['id']}") in fake.log
    for name, item in record["files"].items():
        assert fake.assets[name]["digest"] == f"sha256:{item['sha256']}"


def test_damaged_asset_cited_by_public_catalog_fails(tmp_path):
    fake = FakeGitHub(tmp_path)
    record = publication(tmp_path, "20122026", 20)
    run(tmp_path, record, fake)
    fake.assets["centro_20122026.zip"]["digest"] = "sha256:" + "0" * 64
    fake.log.clear()
    with pytest.raises(publisher.PublicationError, match="Cited release asset is damaged"):
        run(tmp_path, record, fake)
    assert not steps(fake, "DELETE") and not steps(fake, "PUT")


@pytest.mark.parametrize("flags", [{"prerelease": False}, {"immutable": True}])
def test_release_must_be_mutable_prerelease(tmp_path, flags):
    fake = FakeGitHub(tmp_path, **flags)
    with pytest.raises(publisher.PublicationError, match="prerelease|immutable"):
        run(tmp_path, publication(tmp_path, "20122026", 20), fake)
    assert not steps(fake, "POST") and fake.catalog is None


def test_wrong_reported_digest_fails_after_bounded_retries(tmp_path):
    fake = FakeGitHub(tmp_path)
    fake.digest_override["centro_20122026.zip"] = "sha256:" + "f" * 64
    with pytest.raises(publisher.PublicationError, match="Upload of centro"):
        run(tmp_path, publication(tmp_path, "20122026", 20), fake)
    # Two regions precede centro, which gets exactly three bounded attempts.
    assert len(steps(fake, "POST")) == 2 + 3
    assert len(steps(fake, "DELETE")) == 2
    assert fake.catalog is None


def test_catalog_is_not_written_when_anonymous_download_fails(tmp_path):
    fake = FakeGitHub(tmp_path)
    fake.fail[("GET", "/sickmitch/compass/releases/download/offline-packages/"
                      "centro_20122026.zip")] = 404
    with pytest.raises(publisher.PublicationError, match="Anonymous download check failed"):
        run(tmp_path, publication(tmp_path, "20122026", 20), fake)
    assert fake.catalog is None and not steps(fake, "DELETE")


def test_concurrent_catalog_write_is_rejected(tmp_path):
    fake = FakeGitHub(tmp_path)
    record = publication(tmp_path, "20122026", 20)
    original = fake.__call__

    def racing(method, url, headers, body=None, **kwargs):
        if method == "PUT":
            fake.catalog_sha = "concurrent-writer"
        return original(method, url, headers, body, **kwargs)

    with pytest.raises(publisher.PublicationError, match="HTTP 409"):
        run(tmp_path, record, racing)
    assert not steps(fake, "DELETE")


def test_cleanup_failure_is_only_a_warning(tmp_path):
    fake = FakeGitHub(tmp_path)
    for date in ("29112026", "06122026"):
        for area in AREAS:
            fake.add_asset(f"{area}_{date}.zip", b"PK\x03\x04old")
    stale = fake.assets["centro_29112026.zip"]["id"]
    fake.fail[("DELETE", f"/repos/sickmitch/compass/releases/assets/{stale}")] = 403
    messages = []
    run(tmp_path, publication(tmp_path, "20122026", 20), fake, messages)
    assert fake.catalog["created_at"].startswith("2026-12-20")
    assert any(m.startswith("WARNING: release asset cleanup failed") for m in messages)
    # One refused deletion does not keep the other obsolete files.
    assert set(fake.assets) == {"centro_29112026.zip", *(f"{a}_20122026.zip" for a in AREAS)}
    # Publishing the same set again finishes the cleanup.
    fake.fail.clear()
    run(tmp_path, publication(tmp_path, "20122026", 20), fake)
    assert set(fake.assets) == {f"{a}_20122026.zip" for a in AREAS}


def test_previous_set_outlives_the_cached_catalog(tmp_path):
    fake = FakeGitHub(tmp_path)
    waits = []

    def publish(day):
        github = publisher.GitHub(TOKEN, transport=fake, log=lambda *a, **k: None)
        publisher.publish(tmp_path, publication(tmp_path, f"{day}122026", day), github,
                          transport=fake, sleep=lambda s: waits.append((s, len(fake.assets))))

    publish(13)
    assert waits == []  # nothing to remove, nothing to wait for
    publish(20)
    assert waits == [(publisher.CATALOG_CACHE_SECONDS, 8)] and len(fake.assets) == 4
    assert publisher.CATALOG_CACHE_SECONDS > 300


def test_cleanup_stops_when_the_catalog_changed_meanwhile(tmp_path):
    fake = FakeGitHub(tmp_path)
    run(tmp_path, publication(tmp_path, "13122026", 13), fake)
    messages = []

    def replaced(seconds):
        fake.catalog = {**fake.catalog, "created_at": "2026-12-27T03:00:00+01:00"}

    github = publisher.GitHub(TOKEN, transport=fake, log=lambda *a, **k: messages.append(a[0]))
    publisher.publish(tmp_path, publication(tmp_path, "20122026", 20), github,
                      transport=fake, sleep=replaced)
    assert len(fake.assets) == 8 and not steps(fake, "DELETE")
    assert any("does not cite this set" in message for message in messages)


def test_local_set_is_verified_before_any_request(tmp_path):
    fake = FakeGitHub(tmp_path)
    record = publication(tmp_path, "20122026", 20)
    (tmp_path / "centro_20122026.zip").write_bytes(b"PK\x03\x04tampered")
    with pytest.raises(ValueError, match="changed|SHA-256"):
        run(tmp_path, record, fake)
    assert fake.log == []


def test_token_header_is_restricted_to_github_api_hosts():
    github = publisher.GitHub(TOKEN, transport=None)
    assert github._headers("https://api.github.com/x")["Authorization"] == f"Bearer {TOKEN}"
    assert github._headers("https://uploads.github.com/x")["Authorization"]
    for url in ("https://github.com/x", "http://api.github.com/x",
                "https://api.github.com.example/x", "https://api.github.com:8443/x",
                "https://release-assets.githubusercontent.com/x"):
        assert "Authorization" not in github._headers(url)


def test_probe_refuses_redirect_to_plain_http():
    def transport(method, url, headers, body=None, **kwargs):
        return publisher.Response(302, {"location": "http://insecure.example/zip"}, b"")

    with pytest.raises(publisher.PublicationError, match="leaves HTTPS"):
        publisher.probe("https://github.com/a.zip", 10, transport=transport,
                        sleep=lambda s: None, log=lambda *a, **k: None)


def test_lost_upload_response_keeps_the_completed_asset(tmp_path):
    fake = FakeGitHub(tmp_path)
    original = fake.__call__
    lost = []

    def flaky(method, url, headers, body=None, **kwargs):
        response = original(method, url, headers, body, **kwargs)
        if method == "POST" and "centro" in url and not lost:
            lost.append(url)
            raise TimeoutError("response lost")
        return response

    run(tmp_path, publication(tmp_path, "20122026", 20), flaky)
    assert lost and len(steps(fake, "POST")) == 4 and not steps(fake, "DELETE")
    assert fake.catalog is not None
