"""Request handlers hold a database connection only while a query runs."""

import asyncio
import threading

import pytest
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session
from sqlalchemy.pool import QueuePool

from compass.config import Settings
from compass.queries import run_query


@pytest.fixture
def engine():
    engine = create_engine("sqlite://", poolclass=QueuePool, pool_size=1, max_overflow=0,
                           pool_timeout=0.2, connect_args={"check_same_thread": False})
    yield engine
    engine.dispose()


def test_many_plans_share_one_connection_while_they_wait_for_routing(engine):
    plans, waiting = 20, 0

    async def plan(everyone_waits: asyncio.Event) -> int:
        nonlocal waiting
        with Session(engine) as session:
            first = await run_query(session, lambda active: active.scalar(text("SELECT 1")))
            waiting += 1
            if waiting == plans:
                everyone_waits.set()
            await everyone_waits.wait()  # Every plan is now inside its "routing call".
            second = await run_query(session, lambda active: active.scalar(text("SELECT 2")))
        return first + second

    async def run() -> list[int]:
        async with asyncio.timeout(10):
            event = asyncio.Event()
            # Start in turn: one connection serves one query at a time.
            tasks = []
            for index in range(plans):
                tasks.append(asyncio.create_task(plan(event)))
                while waiting <= index:
                    await asyncio.sleep(0.001)
                assert engine.pool.checkedout() == 0 or event.is_set()
            return await asyncio.gather(*tasks)

    # The second round queues on the single connection within the pool timeout.
    assert asyncio.run(run()) == [3] * plans


def test_connection_returns_after_a_failed_query_and_event_loop_stays_free(engine):
    threads = []

    def fail(session: Session) -> None:
        threads.append(threading.get_ident())
        session.execute(text("SELECT 1"))
        raise ValueError("synthetic")

    with Session(engine) as session:
        with pytest.raises(ValueError, match="synthetic"):
            asyncio.run(run_query(session, fail))
        assert engine.pool.checkedout() == 0
    assert threads != [threading.get_ident()]


def test_admission_does_not_share_the_pool_of_the_queries(monkeypatch):
    from compass import db
    from compass.security import limits

    settings = Settings(_env_file=None, security_database_pool_size=3)
    settings.environment = "production"
    monkeypatch.setattr(db, "get_settings", lambda: settings)
    monkeypatch.setattr("compass.config.get_settings", lambda: settings)
    limits.get_limits.cache_clear()
    try:
        admission = limits.get_limits().durable.engine
        assert admission is not db.engine
        assert admission.pool.size() == 3
        assert db.create_database_engine().pool.size() == 8
    finally:
        limits.get_limits.cache_clear()


def test_engines_go_through_the_pooler_only_when_it_is_configured(monkeypatch):
    from compass import db

    settings = Settings(_env_file=None, database_pooler="pgbouncer:6432",
                        database_url="postgresql+psycopg://runtime:p%40ss@db:5432/compass")
    settings.environment = "production"
    monkeypatch.setattr(db, "get_settings", lambda: settings)
    reads, writes = db.create_database_engine(read_only=True), db.create_database_engine()
    assert (reads.url.host, reads.url.port, reads.url.database) == (
        "pgbouncer", 6432, "compass_read")
    assert (writes.url.password, writes.url.database) == ("p@ss", "compass")
    assert db.create_database_engine("postgresql+psycopg://etl:x@db/compass").url.host == "db"
    settings.database_pooler = ""
    assert db.create_database_engine(read_only=True).url.database == "compass"
