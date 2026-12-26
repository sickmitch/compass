"""Short-lived state shared by every API process: search sessions, budgets and leases.

Valkey holds it in production. The in-memory version serves development and tests, where one
process answers every request. Nothing here outlives its expiry and nothing is written to disk.
"""

import asyncio
import logging
import time
import uuid
from collections import defaultdict, deque
from collections.abc import AsyncIterator, Mapping, Sequence
from contextlib import asynccontextmanager
from functools import lru_cache
from typing import Protocol

from valkey.asyncio import BlockingConnectionPool, Valkey
from valkey.exceptions import ValkeyError

LOGGER = logging.getLogger("compass.shared_state")
PREFIX = "compass:"
HEARTBEAT_SECONDS = 10
LOCK_SECONDS = 10
LOCK_WAIT_SECONDS = 5
LOCK_POLL_SECONDS = 0.01


class SharedStateUnavailable(Exception):
    """The shared state cannot be read or written; callers must refuse the request."""


class Record:
    """One stored value, held exclusively. Assign ``value`` to replace it, None to delete it."""

    def __init__(self, value: bytes | None) -> None:
        self.value = value


class SharedState(Protocol):
    def exclusive(self, key: str, ttl_seconds: int) -> "asynccontextmanager[Record]": ...

    async def allow(self, key: str, limit: int, seconds: int) -> bool: ...

    async def block(self, key: str, seconds: float) -> None: ...

    async def blocked_seconds(self, key: str) -> float: ...

    async def add_counters(self, key: str, values: Mapping[str, int]) -> None: ...

    async def counters(self, key: str) -> dict[str, int]: ...


class MemoryState:
    def __init__(self) -> None:
        self._values: dict[str, tuple[bytes, float]] = {}
        self._locks: defaultdict[str, asyncio.Lock] = defaultdict(asyncio.Lock)
        self._requests: defaultdict[str, deque[float]] = defaultdict(deque)
        self._blocked: dict[str, float] = {}
        self._counters: defaultdict[str, defaultdict[str, int]] = defaultdict(
            lambda: defaultdict(int)
        )

    @asynccontextmanager
    async def exclusive(self, key: str, ttl_seconds: int) -> AsyncIterator[Record]:
        async with self._locks[key]:
            now = time.monotonic()
            for expired in [name for name, (_, end) in self._values.items() if end <= now]:
                del self._values[expired]
                if expired != key and not self._locks[expired].locked():
                    del self._locks[expired]
            stored = self._values.get(key)
            record = Record(stored[0] if stored else None)
            yield record
            if record.value is None:
                self._values.pop(key, None)
            else:
                self._values[key] = (record.value, time.monotonic() + ttl_seconds)

    async def allow(self, key: str, limit: int, seconds: int) -> bool:
        now = time.monotonic()
        requests = self._requests[key]
        while requests and now - requests[0] >= seconds:
            requests.popleft()
        if len(requests) >= limit:
            return False
        requests.append(now)
        return True

    async def block(self, key: str, seconds: float) -> None:
        self._blocked[key] = max(self._blocked.get(key, 0), time.monotonic() + seconds)

    async def blocked_seconds(self, key: str) -> float:
        return max(0.0, self._blocked.get(key, 0) - time.monotonic())

    async def add_counters(self, key: str, values: Mapping[str, int]) -> None:
        for name, value in values.items():
            self._counters[key][name] += value

    async def counters(self, key: str) -> dict[str, int]:
        return dict(self._counters[key])


# Every script reads the server clock, so hosts with different clocks agree.
_NOW = "local t = server.call('TIME'); local now = t[1] * 1000 + math.floor(t[2] / 1000);"

_ALLOW = _NOW + """
server.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - ARGV[2])
if server.call('ZCARD', KEYS[1]) >= tonumber(ARGV[1]) then return 0 end
server.call('ZADD', KEYS[1], now, ARGV[3])
server.call('PEXPIRE', KEYS[1], ARGV[2])
return 1
"""

_BLOCK = """
if server.call('PTTL', KEYS[1]) < tonumber(ARGV[1]) then
  server.call('SET', KEYS[1], '1', 'PX', ARGV[1])
end
"""

# Write the record and free the lock only while this request still owns it.
_FINISH = """
if server.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
if ARGV[2] == 'set' then server.call('SET', KEYS[1], ARGV[3], 'EX', ARGV[4])
elseif ARGV[2] == 'delete' then server.call('DEL', KEYS[1]) end
server.call('DEL', KEYS[2])
return 1
"""

# Refuse before counting: a refused request leaves every budget and slot as it was.
# KEYS: budgets, slots, processes. ARGV: token, lease ms, budget count,
# then limit and seconds per budget, then limit and capacity per process for each slot.
_ACQUIRE = _NOW + """
local token, lease, budgets = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3])
local slots = #KEYS - budgets - 1
local seconds = math.floor(now / 1000)
local names = {}
for i = 1, budgets do
  local limit, window = tonumber(ARGV[2 + 2 * i]), tonumber(ARGV[3 + 2 * i])
  names[i] = KEYS[i] .. ':' .. math.floor(seconds / window)
  if tonumber(server.call('GET', names[i]) or '0') >= limit then
    return {'budget', window - seconds % window}
  end
end
for i = 1, slots do
  local key = KEYS[budgets + i]
  local limit = tonumber(ARGV[2 + 2 * (budgets + i)])
  local each = tonumber(ARGV[3 + 2 * (budgets + i)])
  if each > 0 then
    server.call('ZREMRANGEBYSCORE', KEYS[#KEYS], '-inf', now)
    limit = each * math.max(1, server.call('ZCARD', KEYS[#KEYS]))
  end
  server.call('ZREMRANGEBYSCORE', key, '-inf', now)
  if server.call('ZCARD', key) >= limit then return {'slot', i} end
end
for i = 1, budgets do
  local window = tonumber(ARGV[3 + 2 * i])
  server.call('INCR', names[i])
  server.call('EXPIRE', names[i], window)
end
for i = 1, slots do
  local key = KEYS[budgets + i]
  server.call('ZADD', key, now + lease, token)
  -- Leases of a slot may differ in length, so keep the longest expiry.
  if server.call('PTTL', key) < lease then server.call('PEXPIRE', key, lease) end
end
return {'ok', 0}
"""

_HEARTBEAT = _NOW + """
server.call('ZADD', KEYS[1], now + ARGV[2], ARGV[1])
server.call('PEXPIRE', KEYS[1], ARGV[2])
server.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
return server.call('ZCARD', KEYS[1])
"""


class ValkeyState:
    def __init__(self, url: str, *, connections: int = 64, timeout_seconds: float = 3) -> None:
        self.processes = 1  # Live API processes, as of the last heartbeat.
        self._client = Valkey.from_pool(BlockingConnectionPool.from_url(
            url, max_connections=connections, timeout=timeout_seconds,
            socket_timeout=timeout_seconds, socket_connect_timeout=timeout_seconds,
        ))
        self._scripts = {
            source: self._client.register_script(source)
            for source in (_ALLOW, _BLOCK, _FINISH, _ACQUIRE, _HEARTBEAT)
        }

    async def close(self) -> None:
        await self._client.aclose()

    async def run(self, source: str, keys: Sequence[str], args: Sequence) -> object:
        with _unavailable():
            return await self._scripts[source](keys=[PREFIX + key for key in keys], args=args)

    @asynccontextmanager
    async def exclusive(self, key: str, ttl_seconds: int) -> AsyncIterator[Record]:
        name, lock, token = PREFIX + key, PREFIX + "lock:" + key, uuid.uuid4().hex
        deadline = time.monotonic() + LOCK_WAIT_SECONDS
        with _unavailable():
            while not await self._client.set(lock, token, nx=True, ex=LOCK_SECONDS):
                if time.monotonic() > deadline:
                    raise SharedStateUnavailable
                await asyncio.sleep(LOCK_POLL_SECONDS)
        action, value = "keep", b""
        try:
            with _unavailable():
                before = await self._client.get(name)
            record = Record(before)
            yield record
            if record.value is None:
                action = "delete"
            else:
                action, value = "set", record.value
        finally:
            kept = await self.run(
                _FINISH, [key, "lock:" + key], [token, action, value, ttl_seconds]
            )
        if not kept:
            raise SharedStateUnavailable

    async def allow(self, key: str, limit: int, seconds: int) -> bool:
        return bool(await self.run(_ALLOW, [key], [limit, seconds * 1000, uuid.uuid4().hex]))

    async def block(self, key: str, seconds: float) -> None:
        await self.run(_BLOCK, [key], [max(1, round(seconds * 1000))])

    async def blocked_seconds(self, key: str) -> float:
        with _unavailable():
            return max(0, await self._client.pttl(PREFIX + key)) / 1000

    async def add_counters(self, key: str, values: Mapping[str, int]) -> None:
        with _unavailable():
            async with self._client.pipeline(transaction=False) as pipeline:
                for name, value in values.items():
                    pipeline.hincrby(PREFIX + key, name, value)
                await pipeline.execute()

    async def counters(self, key: str) -> dict[str, int]:
        with _unavailable():
            stored = await self._client.hgetall(PREFIX + key)
        return {name.decode(): int(value) for name, value in stored.items()}

    async def acquire(
        self,
        budgets: Sequence[tuple[str, int, int]],
        slots: Sequence[tuple[str, int, int]],
        lease_seconds: int,
    ) -> tuple[str, int, str]:
        """Take every budget and slot, or none. Return the refusal, if any, and the lease."""
        token = uuid.uuid4().hex
        result, detail = await self.run(
            _ACQUIRE,
            [*(f"budget:{key}" for key, _, _ in budgets), *(f"slot:{key}" for key, _, _ in slots),
             "processes"],
            [token, lease_seconds * 1000, len(budgets),
             *(value for _, limit, seconds in budgets for value in (limit, seconds)),
             *(value for _, limit, each in slots for value in (limit, each))],
        )
        return result.decode(), int(detail), token

    async def release(self, token: str, slots: Sequence[str]) -> None:
        with _unavailable():
            async with self._client.pipeline(transaction=False) as pipeline:
                for slot in slots:
                    pipeline.zrem(PREFIX + "slot:" + slot, token)
                await pipeline.execute()

    async def heartbeat(self, process: str, seconds: int) -> None:
        self.processes = int(await self.run(_HEARTBEAT, ["processes"], [process, seconds * 1000]))

    async def leave(self, process: str) -> None:
        with _unavailable():
            await self._client.zrem(PREFIX + "processes", process)


class _unavailable:  # noqa: N801 - reads as a guard around each command
    def __enter__(self) -> None:
        return None

    def __exit__(self, _kind, error, _traceback) -> None:
        if isinstance(error, ValkeyError | OSError | TimeoutError):
            raise SharedStateUnavailable from error


@lru_cache
def get_shared_state() -> SharedState:
    from compass.config import get_settings

    settings = get_settings()
    url = settings.shared_state_url.get_secret_value()
    if not url:
        return MemoryState()
    return ValkeyState(url, connections=settings.shared_state_connections)


@asynccontextmanager
async def shared_state_lifetime() -> AsyncIterator[None]:
    """Announce this process while it serves requests, so that capacity follows the processes."""
    state = get_shared_state()
    if not isinstance(state, ValkeyState):
        yield
        return
    process = uuid.uuid4().hex

    async def announce() -> None:
        while True:
            try:
                await state.heartbeat(process, 3 * HEARTBEAT_SECONDS)
            except SharedStateUnavailable:
                LOGGER.warning("shared state unavailable; requests are refused until it returns")
            await asyncio.sleep(HEARTBEAT_SECONDS)

    task = asyncio.create_task(announce())
    try:
        yield
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        try:
            await state.leave(process)
        except SharedStateUnavailable:
            LOGGER.warning("this process stays counted until its announcement expires")
        await state.close()
