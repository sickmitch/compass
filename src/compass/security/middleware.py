"""Production authentication/admission runs before JSON parsing and endpoint dependencies."""

import asyncio
import ipaddress
import logging
import math
import time
from urllib.parse import urlsplit

from starlette.requests import Request
from starlette.responses import JSONResponse, Response

from compass.config import get_settings
from compass.security.limits import (
    DOWNLOADS_PER_PROCESS,
    GLOBAL_PER_MINUTE,
    Budget,
    LimitExceeded,
    LimitsUnavailable,
    Slot,
    get_limits,
    identity_key,
    provider_context,
)

logger = logging.getLogger("compass.security")


class Balancer:
    """Addresses of the balancer in front of the API, trusted by its container name."""

    def __init__(self, resolve=None):
        self._resolve = resolve or self._lookup
        self._host = None
        self._addresses = frozenset()
        self._checked = -math.inf

    @staticmethod
    async def _lookup(host):
        found = await asyncio.get_running_loop().getaddrinfo(host, None)
        return frozenset(entry[4][0] for entry in found)

    async def addresses(self, host, peer):
        if not host:
            return frozenset()
        age = time.monotonic() - self._checked
        # Look again at once when a recreated balancer shows up with a new address.
        if host != self._host or age > 30 or (peer not in self._addresses and age > 1):
            self._host, self._checked = host, time.monotonic()
            try:
                self._addresses = await self._resolve(host)
            except OSError:
                self._addresses = frozenset()
        return self._addresses


def client_ip(scope, trusted_proxies, balancer=frozenset()):
    peer = (scope.get("client") or ("unknown", 0))[0]
    try:
        peer_address = ipaddress.ip_address(peer)
    except ValueError:
        return "unknown"
    trusted = [
        ipaddress.ip_network(v.strip(), strict=False)
        for v in trusted_proxies.split(",")
        if v.strip()
    ]

    def is_trusted(address):
        return str(address) in balancer or any(address in network for network in trusted)

    if not is_trusted(peer_address):
        return str(peer_address)
    values = [v.decode("latin1") for k, v in scope["headers"] if k.lower() == b"x-forwarded-for"]
    if len(values) != 1:
        return str(peer_address)
    try:
        addresses = [ipaddress.ip_address(v.strip()) for v in values[0].split(",")]
    except ValueError:
        return str(peer_address)
    for address in reversed(addresses):
        if not is_trusted(address):
            return str(address)
    return str(peer_address)


class AdmissionMiddleware:
    def __init__(self, app, settings_factory=get_settings, limits_factory=get_limits):
        self.app = app
        self.settings_factory = settings_factory
        self.limits_factory = limits_factory
        self.balancer = Balancer()

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            if scope["type"] == "websocket":
                await send({"type": "websocket.close", "code": 1008})
            else:
                await self.app(scope, receive, send)
            return
        settings = self.settings_factory()
        production = settings.environment == "production"
        if not production and not settings.security_limits_enabled:
            await self.app(scope, receive, send)
            return
        started = completed = False
        lease = context_token = None
        limits = self.limits_factory()
        headers = Request(scope).headers
        origin = headers.get("origin")
        origins = {v.strip() for v in settings.security_cors_origins.split(",") if v.strip()}

        async def secure_send(message):
            nonlocal started
            if message["type"] == "http.response.start":
                started = True
                output = [
                    (k, v)
                    for k, v in message.get("headers", [])
                    if k.lower() not in {b"cache-control", b"server"}
                ]
                output += [
                    (b"x-content-type-options", b"nosniff"),
                    (b"x-frame-options", b"DENY"),
                    (b"referrer-policy", b"no-referrer"),
                    (b"cache-control", b"no-store"),
                ]
                if production:
                    output.append((b"strict-transport-security", b"max-age=31536000"))
                if origin in origins:
                    output += [
                        (b"access-control-allow-origin", origin.encode()),
                        (b"vary", b"Origin"),
                    ]
                message = {**message, "headers": output}
            await send(message)

        async def fail(status, code, message, extra=None):
            await JSONResponse(
                {"code": code, "message": message}, status_code=status, headers=extra
            )(scope, receive, secure_send)

        try:
            if (
                sum(len(k) + len(v) for k, v in scope["headers"]) > 16384
                or len(scope.get("query_string", b"")) > 4096
            ):
                await fail(431, "headers_too_large", "Request headers are too large.")
                return
            path = scope["path"]
            download = path.startswith("/api/v1/offline-routing/packages/")
            if production:
                hosts = [v for k, v in scope["headers"] if k.lower() == b"host"]
                authority = headers.get("host", "")
                try:
                    parsed = urlsplit("//" + authority)
                    host = parsed.hostname
                    # Force validation of a supplied port.
                    _ = parsed.port
                    if parsed.username is not None or any(c in authority for c in "/?#@"):
                        host = None
                except ValueError:
                    host = None
                if len(hosts) != 1 or host not in {
                    v.strip().lower() for v in settings.security_allowed_hosts.split(",")
                }:
                    await fail(400, "invalid_host", "Invalid host.")
                    return
            public = path == "/health/live" and scope["method"] in {"GET", "HEAD"}
            local_probe = public and (scope.get("client") or (None,))[0] in {"127.0.0.1", "::1"}
            if not local_probe:
                balancer = await self.balancer.addresses(
                    settings.security_balancer_host, (scope.get("client") or ("",))[0]
                )
                ip = identity_key(
                    settings, client_ip(scope, settings.security_trusted_proxies, balancer)
                )
                await limits.acquire(
                    budgets=(
                        Budget("ingress:global",
                               settings.security_global_per_minute or GLOBAL_PER_MINUTE,
                               per_process=not settings.security_global_per_minute),
                        Budget("ingress:ip:" + ip, settings.security_ip_per_minute),
                    )
                )
            if production and path in {"/docs", "/redoc", "/openapi.json", "/docs/oauth2-redirect"}:
                await fail(404, "not_found", "Not found.")
                return
            if origin is not None and origin not in origins:
                await fail(403, "origin_not_allowed", "Origin is not allowed.")
                return
            if scope["method"] == "OPTIONS" and origin in origins:
                await Response(
                    status_code=204,
                    headers={
                        "Access-Control-Allow-Methods": "GET, POST, HEAD, OPTIONS",
                        "Access-Control-Allow-Headers": (
                            "Authorization, Content-Type, Range, If-Range"
                        ),
                        "Access-Control-Max-Age": "600",
                    },
                )(scope, receive, secure_send)
                return
            timeout = 5
            if not public:
                from compass.api.auth import authenticate_request

                user = await authenticate_request(Request(scope), settings)
                scope.setdefault("state", {})["authenticated_user"] = user
                if (
                    production
                    and (path == "/health/ready" or path.endswith("/metrics"))
                    and settings.oidc_admin_role not in user.roles
                ):
                    await fail(403, "forbidden", "Administrative privilege required.")
                    return
                owner = identity_key(settings, user.username or "anonymous")
                timeout = (
                    settings.security_download_timeout_seconds
                    if download
                    else settings.security_request_timeout_seconds
                )
                budgets = [Budget("user:" + owner, settings.security_rate_per_minute)]
                if scope["method"] == "POST":
                    search = "/destinations/" in path or "/places/" in path
                    budgets.append(
                        Budget(
                            ("search:" if search else "routing:") + owner,
                            settings.security_search_per_minute
                            if search
                            else settings.security_routing_per_minute,
                        )
                    )
                lease = await limits.acquire(
                    budgets=budgets,
                    slots=(
                        Slot(
                            "download" if download else "work",
                            settings.security_download_concurrency
                            if download
                            else settings.security_concurrency,
                            per_process=DOWNLOADS_PER_PROCESS
                            if download
                            else settings.security_concurrency_per_process,
                            waits=not download,
                        ),
                        Slot("user-work:" + owner, settings.security_user_concurrency),
                    ),
                    ttl=math.ceil(timeout) + 60,
                )
                context_token = provider_context.set((limits, settings, owner))
            lengths = [v for k, v in scope["headers"] if k.lower() == b"content-length"]
            if len(lengths) > 1 or (lengths and not lengths[0].isdigit()):
                await fail(400, "invalid_request", "Invalid content length.")
                completed = True
                return
            if lengths and (
                len(lengths[0]) > 16 or int(lengths[0]) > settings.security_max_body_bytes
            ):
                await fail(413, "payload_too_large", "Request body is too large.")
                completed = True
                return
            if headers.get("content-encoding", "identity") != "identity":
                await fail(
                    415, "unsupported_encoding", "Compressed request bodies are not supported."
                )
                completed = True
                return
            if download and "," in headers.get("range", ""):
                await fail(416, "invalid_range", "Only a single byte range is supported.")
                completed = True
                return
            body = bytearray()
            async with asyncio.timeout(min(timeout, 15)):
                while True:
                    message = await receive()
                    if message["type"] == "http.disconnect":
                        return
                    chunk = message.get("body", b"")
                    if len(chunk) > settings.security_max_body_bytes - len(body):
                        await fail(413, "payload_too_large", "Request body is too large.")
                        completed = True
                        return
                    body.extend(chunk)
                    if not message.get("more_body", False):
                        break
            delivered = False

            async def bounded_receive():
                nonlocal delivered
                if not delivered:
                    delivered = True
                    return {"type": "http.request", "body": bytes(body), "more_body": False}
                return await receive()

            async with asyncio.timeout(timeout):
                await self.app(scope, bounded_receive, secure_send)
            completed = True
        except LimitExceeded as error:
            if not started:
                await fail(
                    429,
                    "rate_limited",
                    "Request budget exhausted.",
                    {"Retry-After": str(error.retry_after)},
                )
            completed = True
        except LimitsUnavailable:
            if not started:
                await fail(503, "admission_unavailable", "Request admission is unavailable.")
        except TimeoutError:
            if not started:
                await fail(504, "request_timeout", "Request timed out.")
        except Exception as error:
            from compass.api.auth import ApiAuthenticationError, ApiAuthorizationError

            if not started:
                if isinstance(error, ApiAuthenticationError):
                    await fail(
                        401,
                        "invalid_credentials",
                        "Valid credentials required.",
                        {"WWW-Authenticate": "Bearer"},
                    )
                elif isinstance(error, ApiAuthorizationError):
                    await fail(403, "forbidden", "Insufficient privileges.")
                else:
                    logger.error("request failed error_type=%s", type(error).__name__)
                    await fail(503, "service_unavailable", "Service is unavailable.")
            else:
                # The response has started, so only the log can record the failure.
                logger.error(
                    "response failed after start error_type=%s", type(error).__name__
                )
        finally:
            if context_token is not None:
                provider_context.reset(context_token)
            # On timeout/cancellation shielded provider tasks may still run. Keep admission
            # leases until expiry rather than allowing disconnects to bypass concurrency.
            if lease and completed:
                try:
                    await limits.release(lease)
                except LimitsUnavailable:
                    logger.warning("admission lease release failed; expiry will reclaim it")
