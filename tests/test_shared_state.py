"""Shared state of several API processes, on the in-memory version and on a real Valkey."""

import asyncio
import importlib.util
import os
import sys
from uuid import uuid4

import pytest

from compass.search.destination_domain import StaleDestinationSelectionError
from compass.search.destination_service import DestinationSearchService
from compass.security.limits import Budget, LimitExceeded, SharedLimits, Slot
from compass.shared_state import MemoryState, SharedStateUnavailable, ValkeyState


def valkey() -> ValkeyState:
    url = os.environ.get("TEST_VALKEY_URL")
    if not url:
        pytest.skip("TEST_VALKEY_URL is not configured")
    return ValkeyState(url)


def helpers(name):
    """Reuse the fakes of another test module, whatever the import mode."""
    if name not in sys.modules:
        spec = importlib.util.spec_from_file_location(name, f"tests/{name}.py")
        sys.modules[name] = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(sys.modules[name])
    return sys.modules[name]


@pytest.fixture(params=["memory", pytest.param("valkey", marks=pytest.mark.integration)])
def processes(request):
    """Two views of one state, as two API processes have."""
    if request.param == "memory":
        state = MemoryState()
        return state, state
    return valkey(), valkey()


def run(test, *states):
    async def body():
        try:
            async with asyncio.timeout(20):
                await test()
        finally:
            for state in states:
                if isinstance(state, ValkeyState):
                    await state.close()

    asyncio.run(body())


def test_records_are_exclusive_and_expire(processes):
    first, second = processes
    key = uuid4().hex

    async def test():
        async def increment(state):
            async with state.exclusive(key, 30) as record:
                value = int(record.value or 0)
                await asyncio.sleep(0.001)
                record.value = str(value + 1).encode()

        await asyncio.gather(*(increment(state) for state in (first, second) for _ in range(20)))
        with pytest.raises(RuntimeError):
            async with first.exclusive(key, 1) as record:
                record.value = b"lost"
                raise RuntimeError
        async with second.exclusive(key, 1) as record:
            assert record.value == b"40"
        await asyncio.sleep(1.1)
        async with first.exclusive(key, 1) as record:
            assert record.value is None

    run(test, *processes)


def test_rates_backoff_and_counters_are_shared(processes):
    first, second = processes
    key = uuid4().hex

    async def test():
        answers = await asyncio.gather(
            *(state.allow(key + "rate", 3, 60) for state in (first, second) for _ in range(4))
        )
        assert sum(answers) == 3
        assert await second.blocked_seconds(key + "block") == 0
        await first.block(key + "block", 30)
        await first.block(key + "block", 1)  # A shorter pause never shortens a longer one.
        assert 28 < await second.blocked_seconds(key + "block") <= 30
        await first.add_counters(key + "metrics", {"calls": 2})
        await second.add_counters(key + "metrics", {"calls": 3, "errors": 1})
        assert await first.counters(key + "metrics") == {"calls": 5, "errors": 1}

    run(test, *processes)


def test_search_continues_on_another_process(processes):
    destination = helpers("test_destination_search")

    async def test():
        provider = destination._Provider()
        services = [DestinationSearchService(providers=(provider,), shared=state)
                    for state in processes]
        session = str(uuid4())
        await services[0].suggest("driver", destination._request(session=session, revision=1))
        await services[1].suggest(
            "driver", destination._request(session=session, revision=2, query="altra ricerca")
        )
        selection = {"owner": "driver", "session_id": session,
                     "provider": "google_places_new", "provider_ref": "id"}
        with pytest.raises(StaleDestinationSelectionError):
            await services[0].resolve(**selection, revision=1)
        found = await services[0].resolve(**selection, revision=2)
        assert await services[1].resolve(**selection, revision=2) == found
        # One Google session token, and the details were paid for once.
        assert len({token for _, token in provider.suggest_calls + provider.resolve_calls}) == 1
        assert len(provider.resolve_calls) == 1
        with pytest.raises(StaleDestinationSelectionError, match="concluded"):
            await services[1].suggest(
                "driver", destination._request(session=session, revision=3)
            )

    run(test, *processes)


def test_failed_search_can_be_repeated_with_the_same_revision():
    destination = helpers("test_destination_search")

    class Flaky(destination._Provider):
        async def suggest(self, request, provider_session_token):
            if not self.suggest_calls:
                self.suggest_calls.append((request, provider_session_token))
                raise RuntimeError("synthetic")
            return await super().suggest(request, provider_session_token)

    async def test():
        service = DestinationSearchService(providers=(Flaky(),))
        request = destination._request()
        with pytest.raises(RuntimeError):
            await service.suggest("driver", request)
        assert await service.suggest("driver", request)
        assert (await service.published_metrics.snapshot())["provider_errors"] == 1

    run(test)


@pytest.mark.integration
def test_budgets_and_slots_are_atomic_across_processes():
    states = valkey(), valkey()
    limits = [SharedLimits(state, None) for state in states]
    name = uuid4().hex

    async def test():
        slot = Slot(name + "work", 3)
        results = await asyncio.gather(
            *(limit.acquire(slots=[slot]) for limit in limits for _ in range(10)),
            return_exceptions=True,
        )
        leases = [result for result in results if not isinstance(result, Exception)]
        assert len(leases) == 3
        assert sum(isinstance(result, LimitExceeded) for result in results) == 17
        await limits[1].release(leases[0])
        assert await limits[0].acquire(slots=[slot])

        # A refused request leaves the other budgets as they were.
        total = Budget(name + "total", 2)
        await limits[0].acquire(budgets=[total, Budget(name + "a", 1)])
        with pytest.raises(LimitExceeded) as refused:
            await limits[1].acquire(budgets=[total, Budget(name + "a", 1)])
        assert 1 <= refused.value.retry_after <= 60
        await limits[1].acquire(budgets=[total, Budget(name + "b", 1)])
        with pytest.raises(LimitExceeded):
            await limits[0].acquire(budgets=[total, Budget(name + "c", 1)])

        # A lost process frees its slots when the lease expires.
        short = Slot(name + "short", 1)
        await limits[0].acquire(slots=[short], ttl=1)
        with pytest.raises(LimitExceeded):
            await limits[1].acquire(slots=[short], ttl=1)
        await asyncio.sleep(1.1)
        assert await limits[1].acquire(slots=[short], ttl=1)

    run(test, *states)


@pytest.mark.integration
def test_capacity_follows_live_processes():
    state = valkey()
    limits = SharedLimits(state, None)

    async def taken() -> int:
        slot, count = Slot(uuid4().hex, 0, per_process=2), 0
        while count < 100:
            try:
                await limits.acquire(slots=[slot], ttl=5)
            except LimitExceeded:
                break
            count += 1
        return count

    async def test():
        before = await taken()
        names = [uuid4().hex for _ in range(3)]
        for name in names:
            await state.heartbeat(name, 5)
        others = before // 2 if before > 2 else 0
        assert await taken() == 2 * (3 + others)
        await state.leave(names[0])
        assert await taken() == 2 * (2 + others)
        for name in names[1:]:
            await state.leave(name)

    run(test, state)


@pytest.mark.integration
def test_lock_lost_to_expiry_never_overwrites_newer_data(monkeypatch):
    monkeypatch.setattr("compass.shared_state.LOCK_SECONDS", 1)
    first, second = valkey(), valkey()
    key = uuid4().hex

    async def test():
        with pytest.raises(SharedStateUnavailable):
            async with first.exclusive(key, 30) as record:
                record.value = b"late"
                await asyncio.sleep(1.2)
                async with second.exclusive(key, 30) as other:
                    other.value = b"newer"
        async with second.exclusive(key, 30) as record:
            assert record.value == b"newer"

    run(test, first, second)
