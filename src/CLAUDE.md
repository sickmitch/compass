# CLAUDE.md (backend: `src/`)

Backend-specific rules for Dromav. The root `CLAUDE.md` (scope, authorization, delivery lifecycle, repository hygiene, definition of done) still applies. Rules below load only when working under `src/`.

## Package map (`src/compass/`)

- `api/` FastAPI routers and schemas (`/api/v1`). `docs/openapi.json` is generated from it.
- `etl/`, `normalization/`, `reconciliation/` ingestion, normalization and deterministic source reconciliation (MIMIT authoritative, OSM complementary).
- `stations/`, `fuels.py`, `freshness/` station model, fuel/price representation, source freshness.
- `candidates/`, `detours/`, `ranking/`, `predictive/` corridor pruning, detour computation, deterministic ranking, reachable predictive stops.
- `routing/`, `navigation/` Valhalla adapter boundary and server-side navigation helpers.
- `search/` destination and along-route search behind provider adapters (`along_route.py` is large: read by line range).
- `enforcement/` enforcement inventory and association logic.
- `queries.py` runs a session's query without holding its connection; `shared_state.py` holds what API processes share (Valkey); `runtime.py` sizes and starts the API.
- `security/`, `config.py`, `db.py`, `models.py`, `logging.py` auth/validation, settings, persistence, structured logging.
- `backend-version.env` is the single backend SemVer source.

Verify a package's role in its source before relying on this map; update the map when packages change.

## Large files: read by range

`src/compass/search/along_route.py` and `src/compass/api/stations.py` are large. Locate symbols with `rg -n`, then read only the relevant line ranges. Do not read them whole.

## CNG data and routing invariants

- MIMIT is authoritative for official station identity, reported CNG availability and prices. OSM is complementary metadata and geography; do not silently overwrite authoritative data. Keep raw source evidence, source IDs, observation and ingestion timestamps, field provenance and auditable manual overrides.
- Reconciliation must be deterministic and versioned, with testable thresholds and explicit matched, ambiguous and unmatched results. ETL must be idempotent, restartable and observable; one source's failure must not erase another source's valid data.
- Spatially prune candidates with PostGIS indexes before costly routing. Default corridor radius is 20% of effective CNG range, subject to configurable bounds. Batch road-network costs and avoid routing against every station or issuing N+1 queries.
- Compute detour as candidate road travel time minus comparable base-route travel time, respecting remaining waypoints, routing options and the user's maximum detour. Keep extra distance, road distance to station and station/destination ETA explicit. Straight-line distance is a prefilter only.
- Predictive stops must be reachable within remaining fuel and reserve constraints; validate the entire stop chain. Keep refill assumptions, gasoline fallback and uncertainty explicit. Never recommend an unreachable stop under the modeled assumptions.
- Evaluate opening hours at predicted arrival in the appropriate timezone. Missing/unparseable hours are unknown, not open or closed. Ranking must be deterministic and explainable; expose relevant component values. Closed stations follow explicit exclusion/penalty policy; missing price alone must not invalidate a station.
- Represent fuel prices with currency, unit (normally EUR/kg for CNG), observation time, freshness, source and service mode where available. Never present stale data as live.

## API, search and persistence

- Preserve compatible `/api/v1` contracts, strict schemas, documented units, explicit unknown states and machine-readable errors. Never expose internal exceptions. Keep checked-in `docs/openapi.json` synchronized through `scripts/export-openapi.py`.
- Use Alembic for schema changes. Preserve historical migrations, spatial indexes, raw provenance and idempotent ingestion. Do not modify applied migrations or reset databases as a shortcut.
- Destination and along-route search use existing configured provider boundaries; Google Places (New) is the production destination provider. Keep optional supported adapters separate from retired configurations. Respect attribution, storage and licensing restrictions; never embed provider credentials in Android, except the restricted Places UI Kit key ([ADR 0047](../docs/adr/0047-places-ui-kit.md)).
- Use bounded outbound requests, timeouts, appropriate retry/backoff, freshness rules, structured logs and correlation IDs. Separate liveness, readiness and source freshness. Do not log secrets, tokens or unnecessary location/personal data.

## Backend versions and releases

- Use Conventional Commits for new changes. Scope backend commits when helpful and use a breaking marker only for an intentional compatibility break. Record user-visible backend changes under Unreleased in `CHANGELOG.backend.md`. Describe compatibility with distributed Android clients, the API contract, and current database revisions.
- Backend SemVer comes from `src/compass/backend-version.env` and is shared by API, ETL, migrations and scheduled-updates images. `docker_host/backend-version.env` is its copy for servers: only release preparation writes it. Keep Android versions, API contract versions, Alembic revisions and offline graph identifiers independent. Do not copy the backend version into build files or bump it during ordinary feature work.
- Releases use three-part versions. The four-part transition scheme ([ADR 0035](../docs/adr/0035-transition-release-index.md)) is retired. Its only release, `backend/v0.4.0.1`, stays valid, and the next backend increment drops the fourth index.
- For release-worthy backend changes, select the appropriate SemVer bump autonomously. Prepare the version with `backend-release.yml`, review the resulting PR (including the changelog and exported OpenAPI), then enable its auto-merge (see the root `CLAUDE.md`) so it merges after all required checks. Merging the prepared version publishes it from `main` once Security Gates pass and the protected `backend-release` environment allows it, so leave the version change out of a PR when the task asks to defer publication. Do not bypass an outstanding independent approval. Use annotated `backend/vX.Y.Z` tags and keep backend releases out of the Android Latest channel. Verify the published version, matching images and digests. Never move a published Git tag or overwrite a versioned image.
- Treat production deployment and database migrations as separate operator decisions. Preserve the matching API and scheduler image pair, previous release digests and rollback constraints. Follow [the backend release guide](../docs/backend-release.md).

## Backend validation

From the repository root:

```sh
python -m ruff check src tests scripts tools docker_host
python -m pytest -q -m 'not integration'
python scripts/export-openapi.py --check
docker compose --env-file docker_host/.env.example --profile routing config --quiet
```

Run the most targeted test first (`python -m pytest -q tests/<file>.py -k <name>`), then the broader suite before delivery. Run isolated PostGIS integration and migration/grants tests when the change touches persistence. External services must be mockable; routine unit tests must not require public network access.
