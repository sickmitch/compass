"""Admission budgets and concurrency, shared by every API process. No location data.

Budgets of a minute and concurrency slots change several times for each request and live in the
shared state. The daily Google budget limits spending, so it stays in PostgreSQL and survives a
restart of the shared state.
"""

import asyncio
import hashlib
import hmac
import random
import time
from contextvars import ContextVar
from dataclasses import dataclass
from functools import lru_cache

from sqlalchemy import text

from compass.shared_state import SharedStateUnavailable, ValkeyState

DURABLE_SECONDS = 86400
GLOBAL_PER_MINUTE = 3000
DOWNLOADS_PER_PROCESS = 4


class LimitExceeded(Exception):
    def __init__(self, retry_after=60):
        self.retry_after = max(1, retry_after)


class LimitsUnavailable(Exception):
    pass


@dataclass(frozen=True)
class Budget:
    """A number of requests. With ``per_process`` it grows with the live API processes."""

    key: str
    limit: int
    seconds: int = 60
    per_process: bool = False


@dataclass(frozen=True)
class Slot:
    """A concurrency limit. If 0, ``per_process`` slots for each live API process."""

    key: str
    limit: int
    per_process: int = 0
    # Wait briefly for a free slot instead of refusing at once.
    waits: bool = False


@dataclass(frozen=True)
class Lease:
    token: str
    slots: tuple[str, ...]


class PostgresBudgets:
    """Budgets that must survive a restart."""

    def __init__(self, engine):
        self.engine = engine

    def acquire(self, budgets):
        with self.engine.begin() as conn:
            conn.execute(text("SET LOCAL statement_timeout = '3000ms'"))
            conn.execute(text("SET LOCAL lock_timeout = '1000ms'"))
            now = int(
                conn.execute(text("SELECT extract(epoch FROM clock_timestamp())")).scalar_one()
            )
            # Always in the same order, so that two requests cannot block each other.
            for budget in sorted(budgets, key=lambda item: item.key):
                bucket = now // budget.seconds
                used = conn.execute(
                    text("""
                    INSERT INTO security_budgets (key, bucket, used, expires_at)
                    VALUES (:key, :bucket, 1, :expires)
                    ON CONFLICT (key, bucket) DO UPDATE
                    SET used = LEAST(security_budgets.used + 1, :maximum)
                    RETURNING used
                """),
                    {
                        "key": budget.key,
                        "bucket": bucket,
                        "expires": (bucket + 1) * budget.seconds,
                        "maximum": budget.limit + 1,
                    },
                ).scalar_one()
                if used > budget.limit:
                    # Leaving the transaction with an error returns what it already counted.
                    raise LimitExceeded((bucket + 1) * budget.seconds - now)
                if used == 1:
                    conn.execute(
                        text("DELETE FROM security_budgets WHERE expires_at <= :now"), {"now": now}
                    )


class SharedLimits:
    def __init__(self, state: ValkeyState, durable: PostgresBudgets, *, queue_seconds: float = 0,
                 queue_length: int = 0):
        self.state = state
        self.durable = durable
        self.queue_seconds = queue_seconds
        self.queue_length = queue_length
        self._waiting = 0

    async def acquire(self, budgets=(), slots=(), ttl=120) -> Lease | None:
        """Take every budget and slot, or raise and leave them unchanged."""
        lasting = [budget for budget in budgets if budget.seconds >= DURABLE_SECONDS]
        brief = [(b.key, b.limit * (self.state.processes if b.per_process else 1), b.seconds)
                 for b in budgets if b.seconds < DURABLE_SECONDS]
        taken = [(s.key, s.limit, 0 if s.limit else s.per_process) for s in slots]
        try:
            lease = await self._acquire(brief, taken, slots, ttl) if brief or taken else None
            if lasting:
                try:
                    await asyncio.to_thread(self.durable.acquire, lasting)
                except Exception:
                    if lease is not None and slots:
                        await self.release(lease)
                    raise
        except LimitExceeded:
            raise
        except Exception as error:
            raise LimitsUnavailable from error
        return lease if slots else None

    async def _acquire(self, budgets, taken, slots, ttl) -> Lease:
        deadline = time.monotonic() + self.queue_seconds
        queued = False
        try:
            while True:
                result, detail, token = await self.state.acquire(budgets, taken, ttl)
                if result == "ok":
                    return Lease(token, tuple(slot.key for slot in slots))
                if result == "budget":
                    raise LimitExceeded(detail)
                if not slots[detail - 1].waits or time.monotonic() >= deadline:
                    raise LimitExceeded(5)
                if not queued:
                    if self._waiting >= self.queue_length:
                        raise LimitExceeded(5)
                    self._waiting += 1
                    queued = True
                await asyncio.sleep(random.uniform(0.05, 0.2))  # noqa: S311 - spreads retries
        finally:
            if queued:
                self._waiting -= 1

    async def release(self, lease: Lease) -> None:
        try:
            await self.state.release(lease.token, lease.slots)
        except SharedStateUnavailable as error:
            raise LimitsUnavailable from error


@lru_cache
def get_limits():
    from compass.config import get_settings
    from compass.db import create_database_engine
    from compass.shared_state import get_shared_state

    settings = get_settings()
    # Its own pool: queries that keep the main one busy must not turn into refused requests.
    return SharedLimits(
        get_shared_state(),
        PostgresBudgets(create_database_engine(pool_size=settings.security_database_pool_size)),
        queue_seconds=settings.security_queue_seconds,
        queue_length=settings.security_queue_length,
    )


def identity_key(settings, value):
    return hmac.new(
        settings.security_identity_key.get_secret_value().encode(), value.encode(), hashlib.sha256
    ).hexdigest()


provider_context: ContextVar[tuple | None] = ContextVar("provider_budget", default=None)


async def account_provider_request(request):
    context = provider_context.get()
    if context is None or "X-Goog-Api-Key" not in request.headers:
        return
    limits, settings, owner = context
    await limits.acquire(
        budgets=(
            Budget("provider:global:day", settings.security_google_daily_budget, 86400),
            Budget("provider:global:minute",
                   settings.security_global_per_minute or GLOBAL_PER_MINUTE),
            Budget("provider:user:" + owner, settings.security_search_per_minute),
        )
    )
