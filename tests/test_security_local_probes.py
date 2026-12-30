"""Loopback-only diagnostics must not relay credentials to another origin."""
import io
import runpy
from unittest.mock import MagicMock

import httpx
import pytest


@pytest.mark.parametrize("name", ["road-context", "approach", "associations"])
@pytest.mark.parametrize("mode", ["basic", "oidc"])
def test_enforcement_probe_refuses_redirect_and_ignores_proxy(name, mode, monkeypatch):
    monkeypatch.setenv("AUTH_MODE", mode)
    monkeypatch.setattr("sys.stdin", io.StringIO("fixture-access-token\n"))
    import compass.db

    monkeypatch.setenv("API_AUTH_ENABLED", "true")
    monkeypatch.setenv("API_AUTH_USERNAME", "fixture")
    monkeypatch.setenv("API_AUTH_PASSWORD", "fixture")
    session = MagicMock()
    session.execute.return_value.scalars.return_value.all.return_value = ["synthetic"]
    session.execute.return_value.mappings.return_value.one_or_none.return_value = {
        "latitude": 45, "longitude": 11,
    }
    context = MagicMock()
    context.__enter__.return_value = session
    monkeypatch.setattr(compass.db, "SessionLocal", lambda: context)

    requests = []

    def redirect(request):
        requests.append(request)
        return httpx.Response(307, headers={"Location": "https://unused.invalid/next"})

    def call(method, url, *, follow_redirects, trust_env, timeout, **kwargs):
        assert not trust_env
        with httpx.Client(
            transport=httpx.MockTransport(redirect),
            follow_redirects=follow_redirects,
            trust_env=trust_env,
        ) as client:
            return client.request(method, url, timeout=timeout, **kwargs)

    monkeypatch.setattr(httpx, "post", lambda url, **kw: call("POST", url, **kw))
    monkeypatch.setattr(httpx, "get", lambda url, **kw: call("GET", url, **kw))
    runpy.run_path(f"docker_host/scripts/check-enforcement-{name}.py")
    assert requests
    assert all(request.url.host == "127.0.0.1" and "authorization" in request.headers
               for request in requests)
    if mode == "oidc":
        assert all(r.headers["authorization"] == "Bearer fixture-access-token" for r in requests)
