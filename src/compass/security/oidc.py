"""Bounded asynchronous verification using only configured trusted JWKS."""

import asyncio
import hashlib
import json
import time
from dataclasses import dataclass, fields
from functools import lru_cache

import httpx
import jwt

from compass.config import Settings


class InvalidAccessToken(Exception):
    """No token/upstream payload is included in this exception."""


class OidcUnavailableError(Exception):
    """Trusted key service unavailable; expired cached keys are never used."""


@dataclass(frozen=True)
class OidcIdentity:
    subject: str
    roles: frozenset[str]
    scopes: frozenset[str]


@dataclass(frozen=True)
class OidcPolicy:
    oidc_issuer: str
    oidc_jwks_url: str
    oidc_audience: str
    oidc_client_id: str
    oidc_jwks_cache_seconds: int
    oidc_token_max_lifetime_seconds: int
    oidc_clock_skew_seconds: int


class OidcVerifier:
    def __init__(self, settings: Settings | OidcPolicy, *, transport=None):
        self.settings = settings
        self.transport = transport
        self._keys: dict[str, jwt.PyJWK] = {}
        self._expires = 0.0
        self._next_refresh = 0.0
        self._lock = asyncio.Lock()

    async def verify(self, token: str) -> OidcIdentity:
        if len(token) > 16384:
            raise InvalidAccessToken
        try:
            header = jwt.get_unverified_header(token)
            kid = header.get("kid")
            if (
                header.get("alg") != "RS256"
                or header.get("typ") not in ("JWT", "at+jwt")
                or not isinstance(kid, str)
                or not 1 <= len(kid) <= 128
                or any(name in header for name in ("jku", "x5u", "crit"))
            ):
                raise InvalidAccessToken
            key = await self._key(kid)
            claims = jwt.decode(
                token,
                key.key,
                algorithms=["RS256"],
                audience=self.settings.oidc_audience,
                issuer=self.settings.oidc_issuer,
                leeway=self.settings.oidc_clock_skew_seconds,
                options={"require": ["exp", "iat", "iss", "aud", "sub", "azp"]},
            )
            if header.get("typ") != "at+jwt" and claims.get("typ") != "Bearer":
                raise InvalidAccessToken
            if claims["azp"] != self.settings.oidc_client_id:
                raise InvalidAccessToken
            if (
                any(type(claims[name]) is not int for name in ("iat", "exp"))
                or claims["exp"] <= claims["iat"]
                or claims["exp"] - claims["iat"] > self.settings.oidc_token_max_lifetime_seconds
                or not isinstance(claims["sub"], str)
                or not 1 <= len(claims["sub"]) <= 255
            ):
                raise InvalidAccessToken
            scope, access = claims.get("scope", ""), claims.get("resource_access", {})
            if not isinstance(scope, str) or not isinstance(access, dict):
                raise InvalidAccessToken
            client_access = access.get(self.settings.oidc_audience, {})
            if not isinstance(client_access, dict):
                raise InvalidAccessToken
            roles = client_access.get("roles", [])
            if not isinstance(roles, list) or any(not isinstance(role, str) for role in roles):
                raise InvalidAccessToken
            subject = hashlib.sha256(
                (self.settings.oidc_issuer + "\0" + claims["sub"]).encode()
            ).hexdigest()
            return OidcIdentity("oidc:" + subject, frozenset(roles), frozenset(scope.split()))
        except (jwt.PyJWTError, ValueError, TypeError, KeyError):
            raise InvalidAccessToken from None

    async def _key(self, kid: str) -> jwt.PyJWK:
        now = time.monotonic()
        if now < self._expires and kid in self._keys:
            return self._keys[kid]
        async with self._lock:
            now = time.monotonic()
            if now < self._expires and kid in self._keys:
                return self._keys[kid]
            if now < self._next_refresh:
                if now >= self._expires:
                    raise OidcUnavailableError
                raise InvalidAccessToken
            # Unknown kids cannot force an outbound call per request.
            self._next_refresh = now + 30
            keys = await self._fetch_keys()
            self._keys = keys
            self._expires = time.monotonic() + self.settings.oidc_jwks_cache_seconds
            if kid not in keys:
                raise InvalidAccessToken
            return keys[kid]

    async def _fetch_keys(self) -> dict[str, jwt.PyJWK]:
        try:
            async with (
                httpx.AsyncClient(
                    timeout=5, follow_redirects=False, trust_env=False, transport=self.transport
                ) as client,
                client.stream("GET", self.settings.oidc_jwks_url) as response,
            ):
                if response.status_code != 200:
                    raise OidcUnavailableError
                data = bytearray()
                async for block in response.aiter_bytes():
                    data.extend(block)
                    if len(data) > 262144:
                        raise OidcUnavailableError
            document = json.loads(data)
            entries = document.get("keys")
            if not isinstance(entries, list) or not 1 <= len(entries) <= 32:
                raise OidcUnavailableError
            keys = {}
            for raw in entries:
                if not isinstance(raw, dict):
                    raise OidcUnavailableError
                if raw.get("kty") != "RSA" or raw.get("alg", "RS256") != "RS256":
                    continue
                if raw.get("use", "sig") != "sig" or raw.get("key_ops", ["verify"]) != ["verify"]:
                    continue
                kid = raw.get("kid")
                if not isinstance(kid, str) or not 1 <= len(kid) <= 128 or kid in keys:
                    raise OidcUnavailableError
                if any(private in raw for private in ("d", "p", "q")):
                    raise OidcUnavailableError
                key = jwt.PyJWK.from_dict(raw, algorithm="RS256")
                if not 2048 <= key.key.key_size <= 8192:
                    raise OidcUnavailableError
                keys[kid] = key
            if not keys:
                raise OidcUnavailableError
            return keys
        except (httpx.HTTPError, jwt.PyJWTError, ValueError, TypeError, AttributeError):
            raise OidcUnavailableError from None


@lru_cache(maxsize=8)
def _cached_verifier(policy: OidcPolicy) -> OidcVerifier:
    return OidcVerifier(policy)


def get_oidc_verifier(settings: Settings) -> OidcVerifier:
    return _cached_verifier(
        OidcPolicy(**{field.name: getattr(settings, field.name) for field in fields(OidcPolicy)})
    )
