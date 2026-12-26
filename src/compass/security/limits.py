"""PostgreSQL admission budgets, shared across workers/restarts. No location data."""

import asyncio
import hashlib
import hmac
import uuid
from contextvars import ContextVar
from dataclasses import dataclass
from functools import lru_cache

from sqlalchemy import text


class LimitExceeded(Exception):
    def __init__(self, retry_after=60):
        self.retry_after = max(1, retry_after)


class LimitsUnavailable(Exception):
    pass


@dataclass(frozen=True)
class Budget:
    key: str
    limit: int
    seconds: int = 60


@dataclass(frozen=True)
class Slot:
    key: str
    limit: int


class PostgresLimits:
    def __init__(self, engine):
        self.engine = engine

    async def acquire(self, budgets=(), slots=(), ttl=120):
        try:
            return await asyncio.to_thread(self._acquire, budgets, slots, ttl)
        except LimitExceeded:
            raise
        except Exception as error:
            raise LimitsUnavailable from error

    def _acquire(self, budgets, slots, ttl):
        token = str(uuid.uuid4())
        with self.engine.begin() as conn:
            conn.execute(text("SET LOCAL statement_timeout = '3000ms'"))
            conn.execute(text("SET LOCAL lock_timeout = '1000ms'"))
            conn.execute(text("SELECT pg_advisory_xact_lock(741192003)"))
            now = int(
                conn.execute(text("SELECT extract(epoch FROM clock_timestamp())")).scalar_one()
            )
            # Only ephemeral metadata from this subsystem; no business data retention changes.
            conn.execute(text("DELETE FROM security_leases WHERE expires_at <= :now"), {"now": now})
            conn.execute(
                text("DELETE FROM security_budgets WHERE expires_at <= :now"), {"now": now}
            )
            for budget in budgets:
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
                    raise LimitExceeded((bucket + 1) * budget.seconds - now)
            for slot in slots:
                used = conn.execute(
                    text("SELECT count(*) FROM security_leases WHERE key=:key"), {"key": slot.key}
                ).scalar_one()
                if used >= slot.limit:
                    raise LimitExceeded(5)
            for slot in slots:
                conn.execute(
                    text("""
                    INSERT INTO security_leases (key, token, expires_at)
                    VALUES (:key, :token, :expires)
                """),
                    {"key": slot.key, "token": token, "expires": now + ttl},
                )
        return token if slots else None

    async def release(self, token):
        try:
            await asyncio.to_thread(self._release, token)
        except Exception as error:
            raise LimitsUnavailable from error

    def _release(self, token):
        with self.engine.begin() as conn:
            conn.execute(text("SET LOCAL statement_timeout = '3000ms'"))
            conn.execute(text("DELETE FROM security_leases WHERE token=:token"), {"token": token})


@lru_cache
def get_limits():
    from compass.config import get_settings
    from compass.db import create_database_engine

    # Its own pool: queries that keep the main one busy must not turn into refused requests.
    return PostgresLimits(
        create_database_engine(pool_size=get_settings().security_database_pool_size)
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
            Budget("provider:global:minute", settings.security_global_per_minute),
            Budget("provider:user:" + owner, settings.security_search_per_minute),
        )
    )
