from collections.abc import AsyncIterator

from sqlalchemy import create_engine
from sqlalchemy.engine import Engine
from sqlalchemy.orm import Session, sessionmaker

from compass.config import get_settings


def create_database_engine(
    database_url: str | None = None, *, pool_size: int | None = None
) -> Engine:
    settings = get_settings()
    options = {}
    if settings.environment == "production":
        options = {"connect_args": {
            "connect_timeout": 5,
            "options": "-c statement_timeout=15000 -c lock_timeout=3000",
        }, "pool_size": pool_size or settings.database_pool_size or 8, "max_overflow": 0,
            "pool_timeout": settings.database_pool_timeout_seconds}
    return create_engine(database_url or settings.database_url, pool_pre_ping=True,
                         hide_parameters=True, **options)


engine = create_database_engine()
SessionLocal = sessionmaker(bind=engine, expire_on_commit=False)


async def get_session() -> AsyncIterator[Session]:
    with SessionLocal() as session:
        yield session
