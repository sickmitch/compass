from collections.abc import AsyncIterator

from sqlalchemy import create_engine
from sqlalchemy.engine import URL, Engine, make_url
from sqlalchemy.orm import Session, sessionmaker

from compass.config import get_settings


def pooled_url(database_url: str, pooler: str, *, read_only: bool) -> URL:
    """The same login through PgBouncer, which sends the "_read" database to replicas if any."""
    url = make_url(database_url)
    host, port = pooler.rsplit(":", 1)
    return URL.create(
        url.drivername, url.username, url.password, host, int(port),
        f"{url.database}_read" if read_only else url.database,
    )


def create_database_engine(
    database_url: str | None = None, *, pool_size: int | None = None, read_only: bool = False
) -> Engine:
    settings = get_settings()
    url = database_url or settings.database_url
    options = {}
    if settings.environment == "production":
        options = {"connect_args": {
            "connect_timeout": 5,
            "options": "-c statement_timeout=15000 -c lock_timeout=3000",
        }, "pool_size": pool_size or settings.database_pool_size or 8, "max_overflow": 0,
            "pool_timeout": settings.database_pool_timeout_seconds}
    if settings.database_pooler and database_url is None:
        url = pooled_url(url, settings.database_pooler, read_only=read_only)
        # PgBouncer sets the timeouts itself. Its server connections change at every
        # transaction, so statements prepared on one would be missing on the next.
        options["connect_args"] = {"connect_timeout": 5, "prepare_threshold": None}
    return create_engine(url, pool_pre_ping=True, hide_parameters=True, **options)


engine = create_database_engine(read_only=True)
SessionLocal = sessionmaker(bind=engine, expire_on_commit=False)


async def get_session() -> AsyncIterator[Session]:
    with SessionLocal() as session:
        yield session
