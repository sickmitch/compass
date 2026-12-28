"""Ask the router for several answers at the same time."""

import asyncio
from collections.abc import Coroutine, Iterable
from typing import Any


async def together[Answer](calls: Iterable[Coroutine[Any, Any, Answer]]) -> list[Answer]:
    """Return the answers in the order of the calls.

    When a call fails, or the caller is cancelled, the others stop before the error goes on: the
    router must not keep working for a plan that nobody waits for.
    """
    tasks = [asyncio.ensure_future(call) for call in calls]
    try:
        return await asyncio.gather(*tasks)
    except BaseException:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        raise
