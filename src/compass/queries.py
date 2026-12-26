"""Run the synchronous database queries of asynchronous request handlers."""

from collections.abc import Callable
from typing import Concatenate, ParamSpec, TypeVar

from sqlalchemy.orm import Session
from starlette.concurrency import run_in_threadpool

Parameters = ParamSpec("Parameters")
Result = TypeVar("Result")


async def run_query(
    session: Session,
    query: Callable[Concatenate[Session, Parameters], Result],
    *args: Parameters.args,
    **kwargs: Parameters.kwargs,
) -> Result:
    """Run ``query(session, ...)`` in a worker thread and return its connection to the pool.

    A session keeps its connection until its transaction ends. A plan then waits for many routing
    calls, so without this a few plans would hold every connection. The session stays usable: its
    next query takes a connection again. ``query`` must return loaded data, not a live result.
    """

    def run() -> Result:
        try:
            return query(session, *args, **kwargs)
        finally:
            session.close()

    return await run_in_threadpool(run)
