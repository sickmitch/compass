import asyncio

import pytest

from compass.routing.parallel import together


def test_answers_keep_the_order_of_the_calls():
    async def answer(value, delay):
        await asyncio.sleep(delay)
        return value

    async def run():
        assert await together([]) == []
        return await together([answer(1, 0.02), answer(2, 0)])

    assert asyncio.run(run()) == [1, 2]


@pytest.mark.parametrize("cancel", [False, True])
def test_other_calls_stop_after_an_error_or_a_cancellation(cancel):
    stopped = []

    async def slow():
        try:
            await asyncio.sleep(30)
        except asyncio.CancelledError:
            stopped.append(True)
            raise

    async def fail():
        await asyncio.sleep(0)
        raise ValueError("first error")

    async def run():
        calls = [slow(), slow()] if cancel else [slow(), slow(), fail()]
        task = asyncio.create_task(together(calls))
        await asyncio.sleep(0.01)
        if cancel:
            task.cancel()
        await task

    with pytest.raises(asyncio.CancelledError if cancel else ValueError):
        asyncio.run(run())
    assert stopped == [True, True]
