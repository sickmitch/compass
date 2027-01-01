import asyncio
import logging
import time
from collections.abc import Coroutine
from dataclasses import dataclass, field, fields
from math import ceil
from uuid import UUID, uuid4

from pydantic import TypeAdapter

from compass.search.destination_domain import (
    DestinationRateLimitedError,
    DestinationSearchOperation,
    DestinationSearchProvider,
    DestinationSearchUnavailableError,
    DestinationSuggestion,
    DestinationSuggestRequest,
    NavigationTarget,
    NormalizedAddress,
    ResolvedDestinationSelection,
    StaleDestinationSelectionError,
)
from compass.shared_state import MemoryState, SharedState, SharedStateUnavailable

LOGGER = logging.getLogger("compass.search")


@dataclass(slots=True)
class _SearchSession:
    """What every API process must know about one search. It is stored as JSON until it expires."""

    provider_token: str
    language: str
    revision: int = -1
    query: str | None = None
    operation: DestinationSearchOperation = "autocomplete"
    suggestions: tuple[DestinationSuggestion, ...] | None = None
    concluded: bool = False
    place_names: bool = True
    selections: dict[str, ResolvedDestinationSelection] = field(default_factory=dict)


_SESSION = TypeAdapter(_SearchSession)


@dataclass(slots=True)
class DestinationSearchMetrics:
    sessions_started: int = 0
    sessions_concluded: int = 0
    # Always 0: sessions now expire in the shared state, which does not report it.
    sessions_abandoned: int = 0
    suggest_requests: int = 0
    resolve_requests: int = 0
    suggest_latency_ms_total: int = 0
    resolve_latency_ms_total: int = 0
    resolutions_succeeded: int = 0
    provider_errors: int = 0
    rate_limited: int = 0
    tomtom_destination_calls: int = 0



class PublishedMetrics:
    """Add this process's counters to the totals of all processes."""

    def __init__(self, shared: SharedState, key: str, metrics) -> None:
        self._shared, self._key, self._metrics = shared, "metrics:" + key, metrics
        self._sent = {item.name: 0 for item in fields(metrics)}

    async def publish(self) -> None:
        current = {name: int(getattr(self._metrics, name)) for name in self._sent}
        changed = {name: value - self._sent[name] for name, value in current.items()
                   if value != self._sent[name]}
        if not changed:
            return
        self._sent = current
        try:
            await self._shared.add_counters(self._key, changed)
        except SharedStateUnavailable:
            LOGGER.warning("search metrics were not published")

    async def snapshot(self) -> dict[str, int]:
        await self.publish()
        totals = await self._shared.counters(self._key)
        return {name: totals.get(name, 0) for name in self._sent}


class DestinationSearchService:
    def __init__(
        self,
        *,
        providers: tuple[DestinationSearchProvider, ...],
        session_ttl_seconds: int = 900,
        max_concurrency: int = 8,
        requests_per_user_minute: int = 60,
        minimum_query_characters: int = 3,
        shared: SharedState | None = None,
    ) -> None:
        if len(providers) != 1 or providers[0].provider_name != "google_places_new":
            raise ValueError("testing registry must contain only google_places_new")
        self._providers = {provider.provider_name: provider for provider in providers}
        self._session_ttl_seconds = session_ttl_seconds
        self._shared = shared or MemoryState()
        self._provider_slots = asyncio.Semaphore(max_concurrency)
        self._requests_per_minute = requests_per_user_minute
        self._minimum_query_characters = minimum_query_characters
        # Provider calls of this process, joined by identical requests while they run.
        self._suggesting: dict[tuple[str, int], asyncio.Task] = {}
        self._resolving: dict[tuple[str, str], asyncio.Task] = {}
        self.metrics = DestinationSearchMetrics()
        self.published_metrics = PublishedMetrics(self._shared, "destination", self.metrics)

    async def suggest(
        self,
        owner: str,
        request: DestinationSuggestRequest,
    ) -> tuple[DestinationSuggestion, ...]:
        try:
            return await self._suggest(owner, request)
        finally:
            await self.published_metrics.publish()

    async def _suggest(
        self,
        owner: str,
        request: DestinationSuggestRequest,
    ) -> tuple[DestinationSuggestion, ...]:
        _require_uuid4(request.session_id)
        if len("".join(request.query.split())) < self._minimum_query_characters:
            raise ValueError("destination query is shorter than configured minimum")
        await self._admit(owner)
        key = _session_key(owner, request.session_id)
        flight = (key, request.revision)
        query = request.query.strip()
        async with self._shared.exclusive(key, self._session_ttl_seconds) as record:
            if record.value is None:
                session = _SearchSession(provider_token=str(uuid4()), language=request.language)
                self.metrics.sessions_started += 1
            else:
                session = _SESSION.validate_json(record.value)
            if session.concluded:
                raise StaleDestinationSelectionError("search session is already concluded")
            if request.revision < session.revision:
                raise StaleDestinationSelectionError("search revision is stale")
            if request.revision == session.revision:
                if (query, request.operation, request.place_names) != (
                    session.query, session.operation, session.place_names
                ):
                    raise StaleDestinationSelectionError("revision was reused for another query")
                if session.suggestions is not None:
                    return session.suggestions
            task = self._suggesting.get(flight)
            if task is None:
                session.revision = request.revision
                session.query = query
                session.operation = request.operation
                session.place_names = request.place_names
                session.language = request.language
                session.suggestions = None
                record.value = _SESSION.dump_json(session)
                task = self._start(
                    self._suggesting, flight,
                    self._suggest_provider(
                        self._providers["google_places_new"],
                        request,
                        session.provider_token if request.operation == "autocomplete" else None,
                    ),
                )
                self.metrics.suggest_requests += 1
        suggestions = await self._await_provider(owner, task)
        async with self._shared.exclusive(key, self._session_ttl_seconds) as record:
            current = _SESSION.validate_json(record.value) if record.value else None
            if (
                current is None
                or current.provider_token != session.provider_token
                or current.revision != request.revision
            ):
                raise StaleDestinationSelectionError("suggestion response is stale")
            current.suggestions = suggestions
            record.value = _SESSION.dump_json(current)
        return suggestions

    async def _admit(self, owner: str) -> None:
        remaining = await self._shared.blocked_seconds("search-backoff:" + owner)
        if remaining > 0:
            self.metrics.rate_limited += 1
            raise DestinationRateLimitedError(max(1, ceil(remaining)))
        if not await self._shared.allow("search-rate:" + owner, self._requests_per_minute, 60):
            self.metrics.rate_limited += 1
            raise DestinationRateLimitedError(60)

    @staticmethod
    def _start(running: dict, key: tuple, call: Coroutine) -> asyncio.Task:
        task = running[key] = asyncio.create_task(call)
        task.add_done_callback(lambda _done: running.pop(key, None))
        return task

    async def _await_provider(self, owner: str, task: asyncio.Task):
        """Wait for a call that other requests may share, and record its failure once."""
        try:
            return await asyncio.shield(task)
        except DestinationRateLimitedError as error:
            if not getattr(error, "recorded", False):
                error.recorded = True
                self.metrics.rate_limited += 1
                await self._shared.block(
                    "search-backoff:" + owner, error.retry_after_seconds or 60
                )
            raise
        except Exception as error:
            if not getattr(error, "recorded", False):
                error.recorded = True
                self.metrics.provider_errors += 1
            raise

    async def _suggest_provider(
        self,
        provider: DestinationSearchProvider,
        request: DestinationSuggestRequest,
        provider_token: str | None,
    ) -> tuple[DestinationSuggestion, ...]:
        started = time.monotonic()
        try:
            async with self._provider_slots:
                suggestions = await provider.suggest(request, provider_token)
                if request.context.location is None:
                    return suggestions
                # Google distanceMeters is a geodesic distance from `origin`, not
                # driving time. It is useful for local origin/destination discovery
                # and remains distinct from the along-route time evaluation.
                return tuple(
                    sorted(
                        suggestions,
                        key=lambda item: (
                            item.distance_meters is None,
                            item.distance_meters if item.distance_meters is not None else 0,
                            item.provider_rank,
                        ),
                    )
                )
        finally:
            self.metrics.suggest_latency_ms_total += round((time.monotonic() - started) * 1_000)

    async def resolve(
        self,
        *,
        owner: str,
        session_id: str,
        revision: int,
        provider: str,
        provider_ref: str,
    ) -> tuple[ResolvedDestinationSelection, NavigationTarget]:
        try:
            return await self._resolve(owner, session_id, revision, provider, provider_ref)
        finally:
            await self.published_metrics.publish()

    async def _resolve(
        self, owner: str, session_id: str, revision: int, provider: str, provider_ref: str,
    ) -> tuple[ResolvedDestinationSelection, NavigationTarget]:
        _require_uuid4(session_id)
        await self._admit(owner)
        key = _session_key(owner, session_id)
        async with self._shared.exclusive(key, self._session_ttl_seconds) as record:
            session = _SESSION.validate_json(record.value) if record.value else None
            if session is None or revision != session.revision:
                raise StaleDestinationSelectionError("selection does not belong to this revision")
            if provider != "google_places_new" or provider not in self._providers:
                raise StaleDestinationSelectionError("selection provider is not active")
            if provider_ref not in {item.provider_ref for item in session.suggestions or ()}:
                raise StaleDestinationSelectionError("selection was not suggested in this session")
            selection = session.selections.get(provider_ref)
            task = self._resolving.get((key, provider_ref))
            if selection is None and task is None:
                task = self._start(
                    self._resolving, (key, provider_ref),
                    self._resolve_provider(
                        self._providers[provider],
                        provider_ref,
                        session.language,
                        session.provider_token if session.operation == "autocomplete" else None,
                    )
                    if session.place_names
                    else self._resolve_location(provider, provider_ref),
                )
                self.metrics.resolve_requests += 1
        if selection is None:
            # A failed Details request is not retained. A deliberate user retry may
            # issue another provider call; exactly-once billing cannot be promised.
            selection = await self._await_provider(owner, task)
        async with self._shared.exclusive(key, self._session_ttl_seconds) as record:
            current = _SESSION.validate_json(record.value) if record.value else None
            if (
                current is None
                or current.provider_token != session.provider_token
                or current.revision != revision
            ):
                raise StaleDestinationSelectionError("resolved selection is stale")
            current.selections[provider_ref] = selection
            if not current.concluded:
                current.concluded = True
                self.metrics.sessions_concluded += 1
                self.metrics.resolutions_succeeded += 1
            record.value = _SESSION.dump_json(current)
        return selection, NavigationTarget(
            coordinate=selection.coordinate,
            provider_ref=selection.provider_ref,
        )

    async def locate(
        self, *, owner: str, provider: str, provider_ref: str
    ) -> NavigationTarget:
        """Read the current coordinate of a Place ID that a client stored, outside any session."""
        try:
            await self._admit(owner)
            if provider not in self._providers:
                raise DestinationSearchUnavailableError("destination provider is not active")
            self.metrics.resolve_requests += 1
            return await self._await_provider(
                owner, asyncio.create_task(self._locate_provider(provider, provider_ref))
            )
        finally:
            await self.published_metrics.publish()

    async def _locate_provider(self, provider: str, provider_ref: str) -> NavigationTarget:
        started = time.monotonic()
        try:
            async with self._provider_slots:
                return await self._providers[provider].locate(provider_ref)
        finally:
            self.metrics.resolve_latency_ms_total += round((time.monotonic() - started) * 1_000)

    async def _resolve_location(
        self, provider: str, provider_ref: str
    ) -> ResolvedDestinationSelection:
        """Resolve without reading names or addresses, for clients that show Places UI Kit."""
        target = await self._locate_provider(provider, provider_ref)
        return ResolvedDestinationSelection(
            provider=provider,
            provider_ref=target.provider_ref or provider_ref,
            formatted_address=None,
            address_components=(),
            normalized_address=NormalizedAddress(),
            coordinate=target.coordinate,
            kind="unknown",
            attribution=("Google Maps",),
            field_sources=(("location", provider),),
        )

    async def _resolve_provider(
        self,
        provider: DestinationSearchProvider,
        provider_ref: str,
        language: str,
        provider_token: str | None,
    ) -> ResolvedDestinationSelection:
        started = time.monotonic()
        try:
            async with self._provider_slots:
                return await provider.resolve(
                    provider_ref,
                    language=language,
                    provider_session_token=provider_token,
                )
        finally:
            self.metrics.resolve_latency_ms_total += round((time.monotonic() - started) * 1_000)


def _session_key(owner: str, session_id: str) -> str:
    return f"destination:{owner}:{session_id}"


def _require_uuid4(value: str) -> None:
    try:
        parsed = UUID(value)
    except ValueError as error:
        raise ValueError("destination session id must be UUID v4") from error
    if parsed.version != 4 or str(parsed) != value.lower():
        raise ValueError("destination session id must be canonical UUID v4")
