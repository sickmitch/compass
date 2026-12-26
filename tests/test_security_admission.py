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
    PostgresBudgets,
    SharedLimits,
    Slot,
    account_provider_request,
    provider_context,
)
from compass.security.middleware import AdmissionMiddleware, client_ip
from compass.shared_state import ValkeyState


def config(**overrides):
    return Settings(
        _env_file=None,
        security_limits_enabled=True,
        security_identity_key="a" * 32,
        shared_state_url="valkey://shared-state.invalid",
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


def test_admission_slot_follows_processes_unless_a_total_is_configured():
    async def slot(settings, path):
        limits = AsyncMock()
        middleware = AdmissionMiddleware(
            PlainTextResponse("ok"), lambda: settings, lambda: limits
        )
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=middleware), base_url="https://api.invalid"
        ) as client:
            assert (await client.get(path)).status_code == 200
        return limits.acquire.await_args.kwargs["slots"][0]

    work = asyncio.run(slot(config(), "/api/v1/auth/check"))
    assert work == Slot("work", 0, per_process=8, waits=True)
    fixed = asyncio.run(slot(config(security_concurrency=20), "/api/v1/auth/check"))
    assert fixed == Slot("work", 20, waits=True)
    download = asyncio.run(slot(config(), "/api/v1/offline-routing/packages/a.zip"))
    assert download == Slot("download", 4)


class FakeState:
    """Answer a scripted sequence of acquisitions."""

    def __init__(self, *results):
        self.results = list(results)
        self.released = []

    async def acquire(self, budgets, slots, lease_seconds):
        result = self.results.pop(0) if len(self.results) > 1 else self.results[0]
        return (*result, "token")

    async def release(self, token, slots):
        self.released.append((token, slots))


def test_busy_server_queues_briefly_and_never_queues_a_spent_budget():
    work, mine = Slot("work", 1, waits=True), Slot("user-work:a", 1)

    async def run():
        waited = SharedLimits(FakeState(("slot", 1), ("ok", 0)), None,
                              queue_seconds=5, queue_length=1)
        lease = await waited.acquire(slots=[work, mine])
        await waited.release(lease)
        assert waited.state.released == [("token", ("work", "user-work:a"))]
        for limits, retry in (
            (SharedLimits(FakeState(("slot", 1)), None, queue_seconds=0.1, queue_length=1), 5),
            (SharedLimits(FakeState(("slot", 1)), None, queue_seconds=60, queue_length=0), 5),
            (SharedLimits(FakeState(("slot", 2)), None, queue_seconds=60, queue_length=9), 5),
            (SharedLimits(FakeState(("budget", 17)), None, queue_seconds=60, queue_length=9), 17),
        ):
            with pytest.raises(LimitExceeded) as refused:
                await asyncio.wait_for(limits.acquire(slots=[work, mine]), 2)
            assert refused.value.retry_after == retry
            assert limits._waiting == 0

    asyncio.run(run())


def test_unreachable_shared_state_refuses_requests():
    state = ValkeyState("valkey://127.0.0.1:1", timeout_seconds=0.2)
    middleware = AdmissionMiddleware(
        PlainTextResponse("must not run"), config, lambda: SharedLimits(state, None)
    )

    async def run():
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=middleware), base_url="https://api.invalid"
        ) as client:
            return await client.get("/api/v1/auth/check")

    response = asyncio.run(run())
    assert (response.status_code, response.json()["code"]) == (503, "admission_unavailable")


@pytest.mark.integration
def test_daily_budget_is_atomic_across_connection_pools():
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
        first, second = map(PostgresBudgets, workers)

        async def run():
            results = await asyncio.gather(
                *(asyncio.to_thread(worker.acquire, [Budget("day", 5, 86400)])
                  for worker in (first, second) for _ in range(5)),
                return_exceptions=True,
            )
            assert sum(result is None for result in results) == 5
            assert sum(isinstance(result, LimitExceeded) for result in results) == 5

        asyncio.run(run())
        total = Budget("global", 2, 86400)
        first.acquire([total, Budget("a", 1, 86400)])
        with pytest.raises(LimitExceeded):
            second.acquire([total, Budget("a", 1, 86400)])
        # The rejected account did not deplete the other account's global allowance.
        second.acquire([total, Budget("b", 1, 86400)])
        with pytest.raises(LimitExceeded):
            first.acquire([total, Budget("c", 1, 86400)])
    finally:
        for engine in workers:
            engine.dispose()
        with owner.begin() as conn:
            conn.exec_driver_sql(f"DROP SCHEMA {schema} CASCADE")
        owner.dispose()
