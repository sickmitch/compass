"""Admission checks use synthetic clients; the optional database must be disposable."""

import asyncio
import os
from pathlib import Path
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest
from alembic.migration import MigrationContext
from alembic.operations import Operations
from alembic.util import load_python_file
from sqlalchemy import create_engine
from sqlalchemy.engine import make_url
from starlette.responses import PlainTextResponse

from compass.config import Settings
from compass.security.limits import (
    Budget,
    LimitExceeded,
    PostgresLimits,
    Slot,
    account_provider_request,
    provider_context,
)
from compass.security.middleware import AdmissionMiddleware, client_ip


def config(**overrides):
    return Settings(
        _env_file=None,
        security_limits_enabled=True,
        security_identity_key="a" * 32,
        **overrides,
    )


def test_body_limit_is_applied_before_endpoint_even_for_chunked_input():
    settings = config(security_max_body_bytes=1024)
    limits = AsyncMock()
    app = AsyncMock()
    middleware = AdmissionMiddleware(app, lambda: settings, lambda: limits)

    async def chunks():
        yield b"a" * 800
        yield b"a" * 225

    async def run():
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=middleware), base_url="https://api.invalid"
        ) as client:
            for payload in (b"x" * 1025, chunks()):
                result = await client.post("/api/v1/routes", content=payload)
                assert result.status_code == 413
                assert result.json()["code"] == "payload_too_large"

    asyncio.run(run())
    app.assert_not_awaited()
    assert limits.release.await_count == 2


def test_forwarding_chain_trust_boundary():
    def ip(peer, *values):
        return client_ip(
            {"client": (peer, 123), "headers": [(b"x-forwarded-for", v) for v in values]},
            "192.0.2.1/32",
        )

    assert ip("203.0.113.2", b"198.51.100.2") == "203.0.113.2"
    assert ip("192.0.2.1", b"198.51.100.2, 203.0.113.2, 192.0.2.1") == "203.0.113.2"
    assert ip("192.0.2.1", b"203.0.113.2", b"198.51.100.2") == "192.0.2.1"


def test_throttling_retry_after_and_rotation_of_untrusted_header():
    settings = config()
    calls = []
    limits = AsyncMock()

    async def acquire(budgets, **kwargs):
        if budgets[0].key.startswith("ingress:"):
            calls.append(budgets)
            if len(calls) >= 2:
                raise LimitExceeded(17)

    limits.acquire.side_effect = acquire
    middleware = AdmissionMiddleware(PlainTextResponse("ok"), lambda: settings, lambda: limits)

    async def run():
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=middleware, client=("203.0.113.1", 1000)),
            base_url="https://api.invalid",
        ) as client:
            for n, expected in enumerate((200, 429)):
                response = await client.get(
                    "/health/live", headers={"X-Forwarded-For": f"192.0.2.{n}"}
                )
                assert response.status_code == expected
            assert response.headers["retry-after"] == "17"

    asyncio.run(run())
    assert calls[0] == calls[1]


def test_provider_budget_only_charged_for_google_requests():
    limits = AsyncMock()

    async def run():
        context = provider_context.set((limits, config(), "owner"))
        try:
            for headers in ({}, {"X-Goog-Api-Key": "synthetic"}):
                await account_provider_request(
                    httpx.Request("GET", "https://example.invalid", headers=headers)
                )
        finally:
            provider_context.reset(context)

    asyncio.run(run())
    limits.acquire.assert_awaited_once()
    budgets = limits.acquire.await_args.kwargs["budgets"]
    assert any(item.key == "provider:global:day" and item.seconds == 86400 for item in budgets)


@pytest.mark.integration
def test_replicas_share_atomic_quotas_and_concurrency():
    dsn = os.environ.get("TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("TEST_DATABASE_URL is not configured")
    assert (make_url(dsn).database or "").endswith("_test")
    # Build only the admission tables in an isolated schema on this test database.
    schema = "admission_" + uuid4().hex
    owner = create_engine(dsn)
    with owner.begin() as conn:
        conn.exec_driver_sql(f"CREATE SCHEMA {schema}")
    workers = [
        create_engine(dsn, connect_args={"options": f"-c search_path={schema}"}) for _ in range(2)
    ]
    try:
        with workers[0].begin() as conn, Operations.context(MigrationContext.configure(conn)):
            versions = Path(__file__).resolve().parents[1] / "migrations" / "versions"
            load_python_file(versions, "0006_security_admission.py").upgrade()
        first, second = map(PostgresLimits, workers)

        async def run():
            # Concurrent acquisitions by independent connection pools.
            results = await asyncio.gather(
                *(worker.acquire(slots=[Slot("work", 1)]) for worker in (first, second)),
                return_exceptions=True,
            )
            assert sum(isinstance(value, LimitExceeded) for value in results) == 1
            lease = next(value for value in results if isinstance(value, str))
            await second.release(lease)
            assert await first.acquire(slots=[Slot("work", 1)])

            global_limit = Budget("global", 2, 86400)
            await first.acquire(budgets=[global_limit, Budget("a", 1, 86400)])
            with pytest.raises(LimitExceeded):
                await second.acquire(budgets=[global_limit, Budget("a", 1, 86400)])
            # The rejected account did not deplete the other account's global allowance.
            await second.acquire(budgets=[global_limit, Budget("b", 1, 86400)])
            with pytest.raises(LimitExceeded):
                await first.acquire(budgets=[global_limit, Budget("c", 1, 86400)])

        asyncio.run(run())
    finally:
        for engine in workers:
            engine.dispose()
        with owner.begin() as conn:
            conn.exec_driver_sql(f"DROP SCHEMA {schema} CASCADE")
        owner.dispose()
