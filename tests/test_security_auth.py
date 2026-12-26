"""OIDC security checks use generated RSA keys and fake JWKS, never live identity services."""

import asyncio
import json
import time

import httpx
import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import rsa
from pydantic import ValidationError
from starlette.requests import Request

from compass.api.auth import (
    ApiAuthenticationError,
    ApiAuthorizationError,
    AuthenticatedApiUser,
    authenticate_request,
    require_admin_user,
)
from compass.config import Settings
from compass.security.oidc import InvalidAccessToken, OidcUnavailableError, OidcVerifier


@pytest.fixture(scope="module")
def key():
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def settings(**changes):
    return Settings(
        _env_file=None,
        **{
            "auth_mode": "oidc",
            "api_auth_enabled": True,
            "oidc_issuer": "https://id.invalid/realms/compass",
            "oidc_jwks_url": "https://id.invalid/realms/compass/certs",
            **changes,
        },
    )


def claims(**changes):
    now = int(time.time())
    return {
        "iss": settings().oidc_issuer,
        "sub": "user-1",
        "aud": "compass-api",
        "azp": "compass-android",
        "typ": "Bearer",
        "iat": now,
        "exp": now + 300,
        "scope": "openid compass:access",
        "resource_access": {"compass-api": {"roles": ["compass-user"]}},
        **changes,
    }


def token(key, body=None, **headers):
    return jwt.encode(
        claims() if body is None else body,
        key,
        algorithm="RS256",
        headers={"kid": "key-1", "typ": "JWT", **headers},
    )


def verifier(key, *, status=200, document=None):
    jwk = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(key.public_key()))
    jwk.update(kid="key-1", use="sig", alg="RS256")
    calls = []

    def handle(request):
        calls.append(request)
        assert str(request.url) == settings().oidc_jwks_url
        return httpx.Response(status, json=document if document is not None else {"keys": [jwk]})

    return OidcVerifier(settings(), transport=httpx.MockTransport(handle)), calls


def request(authorization=None):
    headers = [] if authorization is None else [(b"authorization", authorization.encode())]
    return Request({"type": "http", "headers": headers})


def test_subject_is_stable_and_keys_cached(key):
    validator, calls = verifier(key)

    async def run():
        a = await validator.verify(token(key, claims(preferred_username="alice")))
        b = await validator.verify(token(key, claims(preferred_username="bob")))
        other = await validator.verify(token(key, claims(sub="user-2")))
        assert a.subject == b.subject != other.subject
        assert a.subject.startswith("oidc:")

    asyncio.run(run())
    assert len(calls) == 1


@pytest.mark.parametrize(
    "changes",
    [
        {"exp": int(time.time()) - 60},
        {"aud": "other"},
        {"iss": "https://attacker.invalid"},
        {"azp": "other"},
        {"nbf": int(time.time()) + 300},
        {"iat": int(time.time()) + 300},
        {"exp": int(time.time()) + 3600},
        {"typ": "ID"},
        {"sub": ""},
        {"iat": True},
        {"scope": []},
    ],
)
def test_bad_claims_rejected(key, changes):
    validator, _ = verifier(key)
    with pytest.raises(InvalidAccessToken):
        asyncio.run(validator.verify(token(key, claims(**changes))))


@pytest.mark.parametrize("missing", ["exp", "iat", "iss", "aud", "sub", "azp"])
def test_required_claims(key, missing):
    validator, _ = verifier(key)
    body = claims()
    del body[missing]
    with pytest.raises(InvalidAccessToken):
        asyncio.run(validator.verify(token(key, body)))


def test_bad_signature(key):
    validator, _ = verifier(key)
    other = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    with pytest.raises(InvalidAccessToken):
        asyncio.run(validator.verify(token(other)))


def test_alg_and_jku_rejected_before_fetch(key):
    validator, calls = verifier(key)
    for forged in (
        jwt.encode(claims(), "not-an-rsa-key", algorithm="HS256", headers={"kid": "key-1"}),
        token(key, jku="http://169.254.169.254/"),
    ):
        with pytest.raises(InvalidAccessToken):
            asyncio.run(validator.verify(forged))
    assert not calls


def test_unknown_kid_flood_and_expired_cache(key):
    validator, calls = verifier(key)

    async def run():
        await validator.verify(token(key))
        for n in range(20):
            with pytest.raises(InvalidAccessToken):
                await validator.verify(token(key, kid=f"unknown-{n}"))
        assert len(calls) == 1
        validator._expires = 0
        with pytest.raises(OidcUnavailableError):
            await validator.verify(token(key))
        validator._next_refresh = 0
        await validator.verify(token(key))

    asyncio.run(run())
    assert len(calls) == 2


@pytest.mark.parametrize(
    "status,document", [(503, {}), (302, {}), (200, {"keys": []}), (200, {"keys": [{}] * 33})]
)
def test_jwks_unavailable_fail_closed(key, status, document):
    validator, _ = verifier(key, status=status, document=document)
    with pytest.raises(OidcUnavailableError):
        asyncio.run(validator.verify(token(key)))


@pytest.mark.parametrize("header", [None, "Basic YTpi", "Bearer broken"])
def test_missing_token(header):
    with pytest.raises(ApiAuthenticationError):
        asyncio.run(authenticate_request(request(header), settings()))


@pytest.mark.parametrize(
    "changes",
    [
        {"scope": "openid"},
        {"resource_access": {}},
        {"resource_access": {"other-client": {"roles": ["compass-user", "compass-admin"]}}},
    ],
)
def test_authenticated_but_unauthorized_user(key, monkeypatch, changes):
    validator, _ = verifier(key)
    monkeypatch.setattr("compass.api.auth.get_oidc_verifier", lambda _: validator)
    with pytest.raises(ApiAuthorizationError):
        asyncio.run(
            authenticate_request(request("Bearer " + token(key, claims(**changes))), settings())
        )


def test_admin_role_required():
    user = AuthenticatedApiUser(auth_enabled=True, username="oidc:one", roles={"compass-user"})
    with pytest.raises(ApiAuthorizationError):
        asyncio.run(require_admin_user(user, settings()))
    admin = user.model_copy(update={"roles": frozenset({"compass-user", "compass-admin"})})
    assert asyncio.run(require_admin_user(admin, settings())) == admin


def production(**changes):
    return settings(
        **{
            "environment": "production",
            "security_limits_enabled": True,
            "security_identity_key": "test-hmac-material-not-for-deployment-12345",
            "database_url": "postgresql+psycopg://runtime:test-password-not-for-deployment-12345@db/compass",
            "security_allowed_hosts": "api.invalid",
            "shared_state_url": "valkey://:" + "x" * 32 + "@valkey:6379/0",
            **changes,
        }
    )


def test_valid_production():
    assert production().auth_mode == "oidc"


@pytest.mark.parametrize(
    "changes",
    [
        {"api_auth_enabled": False},
        {"auth_mode": "basic", "api_auth_username": "test", "api_auth_password": "test"},
        {"oidc_issuer": "http://id.invalid"},
        {"oidc_jwks_url": "https://attacker.invalid/certs"},
        {"oidc_jwks_url": "https://id.invalid/certs?secret=sensitive"},
        {"security_limits_enabled": False},
        {"oidc_admin_role": "compass-user"},
        {"security_identity_key": ""},
        {"shared_state_url": ""},
        {"shared_state_url": "valkey://valkey:6379/0"},
        {"shared_state_url": "http://:" + "x" * 32 + "@valkey:6379/0"},
        {"database_url": "postgresql+psycopg://compass:compass-local-only@db/compass"},
        {"security_allowed_hosts": "*"},
        {"security_cors_origins": "*"},
        {"security_trusted_proxies": "0.0.0.0/0"},
        {"security_trusted_proxies": "::/0"},
    ],
)
def test_insecure_production_rejected(changes):
    with pytest.raises(ValidationError):
        production(**changes)


def test_validation_does_not_echo_credentials():
    secret = "postgresql+psycopg://runtime:do-not-echo-password@db/compass"
    with pytest.raises(ValidationError) as caught:
        production(database_url=secret)
    assert "do-not-echo-password" not in str(caught.value)


def test_production_http_authorization_and_core_routes(key, monkeypatch):
    from functools import partial
    from unittest.mock import AsyncMock, patch
    from uuid import uuid4

    from compass.api.main import app
    from compass.config import get_api_settings, get_settings
    from compass.routing.dependencies import get_routing_provider
    from compass.routing.domain import BaseRoute
    from compass.search.dependencies import DestinationSearchRuntime, get_destination_search_service
    from compass.security.limits import SharedLimits
    from compass.shared_state import MemoryState

    policy = production(
        destination_search_providers="google_places_new",
        google_places_enabled=True,
        google_places_contract_regime="eea",
        geocoding_provider="none",
        google_places_api_key="fixture-provider-key",
    )
    for name in (
        "environment",
        "auth_mode",
        "api_auth_enabled",
        "oidc_issuer",
        "oidc_jwks_url",
        "security_limits_enabled",
        "database_url",
        "security_allowed_hosts",
    ):
        monkeypatch.setenv(name.upper(), str(getattr(policy, name)))
    monkeypatch.setenv("SECURITY_IDENTITY_KEY", policy.security_identity_key.get_secret_value())
    monkeypatch.setenv("SHARED_STATE_URL", policy.shared_state_url.get_secret_value())
    # Admission is replaced below and searches keep their sessions in this process.
    monkeypatch.setattr("compass.search.dependencies.get_shared_state", MemoryState)
    get_settings.cache_clear()
    validator, _ = verifier(key)
    monkeypatch.setattr("compass.api.auth.get_oidc_verifier", lambda _: validator)
    monkeypatch.setattr(SharedLimits, "acquire", AsyncMock(return_value=None))
    routing = AsyncMock()
    routing.route.return_value = BaseRoute(100, 12, "route-shape", (), "valhalla")
    outbound = []
    place = {
        "id": "p1",
        "formattedAddress": "Via Roma",
        "location": {"latitude": 45, "longitude": 9},
    }

    def google(request):
        assert request.url.host == "places.googleapis.com"
        assert request.headers["X-Goog-Api-Key"] == "fixture-provider-key"
        assert "Authorization" not in request.headers
        outbound.append(request.url.path)
        if request.url.path == "/v1/places:searchText":
            return httpx.Response(200, json={"places": [place]})
        assert request.url.path == "/v1/places/p1"
        return httpx.Response(200, json=place)

    with patch.object(
        httpx, "AsyncClient", partial(httpx.AsyncClient, transport=httpx.MockTransport(google))
    ):
        runtime = DestinationSearchRuntime(policy)
    monkeypatch.setitem(app.dependency_overrides, get_routing_provider, lambda: routing)
    monkeypatch.setitem(
        app.dependency_overrides, get_destination_search_service, lambda: runtime.service
    )
    monkeypatch.setitem(app.dependency_overrides, get_api_settings, lambda: policy)

    async def run():
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="https://api.invalid"
        ) as client:
            for path in ("/api/v1/destinations/suggest", "/api/v1/destinations/resolve"):
                assert (await client.post(path, json={})).status_code == 401
            response = await client.post("/api/v1/routes", content=b"{")
            assert response.status_code == 401
            assert response.headers["www-authenticate"] == "Bearer"
            client.headers["Authorization"] = "Bearer " + token(key, claims(scope="openid"))
            assert (await client.get("/api/v1/auth/check")).status_code == 403
            assert (await client.post("/api/v1/destinations/suggest", json={})).status_code == 403
            assert outbound == []
            client.headers["Authorization"] = "Bearer " + token(key)
            assert (await client.get("/health/ready")).status_code == 403
            assert (await client.get("/api/v1/destinations/metrics")).status_code == 403
            response = await client.post(
                "/api/v1/routes",
                json={
                    "origin": {"latitude": 45, "longitude": 9},
                    "destination": {"latitude": 45.01, "longitude": 9.02},
                },
            )
            assert response.status_code == 200 and response.json()["duration_seconds"] == 12
            response = await client.post(
                "/api/v1/destinations/suggest",
                json={
                    "query": "Piazza centrale",
                    "session_id": str(uuid4()),
                    "revision": 1,
                    "intent": "DESTINATION_SEARCH",
                    "operation": "text_search",
                },
            )
            assert response.status_code == 200
            suggested = response.json()
            selection = {
                "session_id": suggested["session_id"],
                "revision": suggested["revision"],
                "provider": "google_places_new",
                "provider_ref": suggested["results"][0]["provider_ref"],
            }
            client.headers["Authorization"] = "Bearer " + token(key, claims(sub="other"))
            assert (
                await client.post("/api/v1/destinations/resolve", json=selection)
            ).status_code == 409
            client.headers["Authorization"] = "Bearer " + token(key, claims(jti="renewed"))
            resolved = await client.post("/api/v1/destinations/resolve", json=selection)
            assert (
                resolved.status_code == 200 and resolved.json()["selection"]["provider_ref"] == "p1"
            )
            assert outbound == ["/v1/places:searchText", "/v1/places/p1"]
        await runtime.close()

    asyncio.run(run())
