# Compass backend changelog

All notable changes to the Compass backend are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the backend uses
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). Release 0.4.0.1 used a retired
fourth transition index ([ADR 0035](docs/adr/0035-transition-release-index.md)).

## [Unreleased]

## [0.18.0] - 2027-01-01

### Added

- `POST /api/v1/destinations/locate` returns the current coordinates of a known Place ID, without name or
  address. The app needs it to renew favorites whose coordinates passed Google's 30-day limit.
- The two search endpoints accept `place_names: false`: the server then asks Google only for Place IDs and
  coordinates, and the app shows the names with Places UI Kit
  ([ADR 0047](docs/adr/0047-places-ui-kit.md)). **Update the server before installing an app built with a
  Places UI Kit key**: older servers reject the field.

### Changed

- The license is now AGPL-3.0-only instead of GPL-3.0-only. Anyone who lets people use a modified backend
  over a network must offer them its source. Versions up to 0.17.0 keep GPL-3.0-only.

## [0.17.0] - 2026-12-30

### Changed

- Servers need only the new `docker_host` folder: Compose files, configuration, jobs and scripts moved there.
  The first host and a router host use it with different `.env` files. **Follow the
  [move procedure](docker_host/README.md#move-an-existing-first-host)**: `.env` and `offline_assets` change
  place and the containers restart once. Database, maps, container names and API do not change
  ([ADR 0046](docs/adr/0046-host-folder.md)).
- Compose uses the published API and scheduler images by default. The repository root still builds them.

## [0.16.0] - 2026-12-29

### Added

- Car routes can minimize time, distance or estimated consumption with the optional `optimize_for` field
  ([ADR 0045](docs/adr/0045-route-objectives.md)). Station detours and refuelling plans use the same choice.
  The default, `time`, does not change any route, and requests without the field work as before. No
  migration or map rebuild is needed.
- The API logs why a request ended with `502 routing_provider_error` or `503 routing_unavailable`.

### Fixed

- Plans from places reached only by destination-only roads, such as some city centres, no longer fail with
  `502 routing_provider_error`. Matrices now retry through these roads, as routes already did. Recreate
  `valhalla` on every host.

## [0.15.0] - 2026-12-28

### Added

- A second computer can add only its processors to Valhalla. `VALHALLA_WORKERS` lists such routers, each
  with its own number of simultaneous calls. The balancer uses one only while its map is the confirmed one
  ([guide](docs/scaling.md#add-only-a-router), [ADR 0044](docs/adr/0044-routing-workers.md)).

### Fixed

- With more than one router, the balancer sometimes kept a call waiting although a router was free. With a
  limit of calls the routers now take turns.
- A graph copied to another host keeps its file time. Compass identifies graphs by that time, so the copy
  looked like a different map and speed-camera road matches were discarded there. Copies made earlier are
  corrected by the next map update.

## [0.14.2] - 2026-12-28

### Added

- One log line for each CNG, LPG or mixed plan with the time and the number of matrices of each phase,
  without positions. `scripts/bench-routing.py` measures the router alone
  ([load testing](docs/load-testing.md#find-where-the-time-goes)).

### Changed

- Valhalla no longer rebuilds the path of every matrix cell, whose details the API ignored. The costs are
  the same.
- Plans are computed faster: the API requests independent route costs together and skips those that a plan
  does not need. On a test computer one plan went from 11 to 5 seconds
  ([ADR 0043](docs/adr/0043-parallel-route-costs.md)).
- Valhalla's balancer sends each router only as many calls as it has workers. Short calls, such as a new
  route while driving, pass before the matrices of plans, and the oldest plan goes first. Recreate
  `valhalla-balancer` with the matching Compose files.
- Valhalla workers return the memory of finished matrices. `scripts/resource-profile.py` gives more memory
  to routing and suggests only as many workers as fit.
- New defaults: `VALHALLA_MATRIX_BATCH_SIZE` 20 (was 40), `LIQUID_ITINERARY_MATRIX_CALL_LIMIT` 160 (was 40),
  `MIXED_ITINERARY_MATRIX_CALL_LIMIT` 240 (was 60) and `VALHALLA_READ_TIMEOUT_SECONDS` 90 (was 60).
  Remove older values of these from the private `.env`.

The API contract and the database schema are unchanged. The matrix counters in the answers are higher.

## [0.14.1] - 2026-12-27

### Fixed

- The balancers no longer take out a node that is only busy. Since 0.12.0 a few long plans at the same
  time delayed the check of Valhalla beyond 3 seconds, and every other plan then failed with
  `503 routing_unavailable`.

## [0.14.0] - 2026-12-27

### Added

- The scheduler builds the `offline-assets` image when it is missing, for example after
  `docker image prune -a`, instead of failing every weekly attempt
  ([details](docs/scheduled-updates.md#enable-and-validate-on-the-server)). Deploy the matching Compose
  files with the scheduler image: they mount `deploy/valhalla` read-only.

## [0.13.0] - 2026-12-26

### Changed

- After a successful weekly publication only the last set of offline packages is kept, on the GitHub
  release (previously two sets) and in `./offline_assets`
  ([retention](docs/scheduled-updates.md#offline-package-retention)).

### Fixed

- The local cleanup also removes offline files left without a valid manifest.

The API contract and the database schema are unchanged.

## [0.12.0] - 2026-12-26

### Added

- `compass-balancer` distributes requests over the API containers and keeps the address
  `compass-api:8000` for the ingress. `compass-valhalla-balancer` does the same for the routers
  ([scaling](docs/scaling.md), [ADR 0042](docs/adr/0042-replicas-and-load-distribution.md)).
- The `replicas` profile starts `compass-api-2` and `compass-valhalla-2`. Map updates then recreate one
  router at a time.
- `compass-pgbouncer` shares PostgreSQL connections among all API processes. `DATABASE_READ_HOSTS`
  sends queries to read replicas.
- More hosts can share the load through `compass-gateway`, on a private encrypted link. `map-sync`
  copies the confirmed graph to them and verifies it.

### Changed

- The API no longer publishes port 8000 and leaves the `proxy` network: the balancer takes both. **Build
  `pgbouncer` and `balancer` before deploying** ([release procedure](docs/backend-release.md#deploy-an-approved-release)).
- The requests allowed per minute on the whole server, and the simultaneous offline downloads, grow
  with the live API processes. `SECURITY_GLOBAL_PER_MINUTE` and `SECURITY_DOWNLOAD_CONCURRENCY` fix them.
- The watchdog also monitors the balancers and PgBouncer.

### Fixed

- An API that stops no longer drops the requests that arrive meanwhile. It leaves the balancer first,
  then finishes its running work.
- A wrong setting stops the API container with one clear error, instead of restarting its processes
  forever.

The API contract and the database schema are unchanged.

## [0.11.0] - 2026-12-26

### Added

- The API runs one process per CPU of its container
  ([capacity](docs/deployment.md#capacity-of-the-api-processes),
  [ADR 0041](docs/adr/0041-scalable-api-and-shared-state.md)). `API_WORKERS` forces a number.
- A new `valkey` service (`compass-valkey`) holds search sessions, per-minute budgets and concurrency
  slots, shared by every process. **Set `VALKEY_PASSWORD` in the private `.env` before
  deploying** ([shared state](docs/deployment.md#shared-state)).
- A busy server lets requests wait up to 5 seconds (`SECURITY_QUEUE_SECONDS`) before a 429.
- `scripts/resource-profile.py` prints container limits that use the whole host.

### Changed

- The number of simultaneous requests follows the live API processes, 8 each. A
  `SECURITY_CONCURRENCY` already set in `.env` still fixes the total.
- Valhalla threads follow its CPU quota unless `VALHALLA_RUNTIME_THREADS` is set.
- `DATABASE_POOL_SIZE` is computed from `DATABASE_CONNECTIONS` (40 per container) unless set.
- The watchdog container is named `compass-watchdog`, and the watchdog monitors `valkey`.
- Search metrics count all processes. `sessions_abandoned` is always 0, because expired sessions are
  no longer collected by the API.

### Fixed

- Repeating a failed destination search with the same revision asks the provider again instead of
  returning older suggestions.

The API contract and the database schema are unchanged. The `security_leases` table is no longer
used and stays in place, so a rollback to 0.10.1 needs no migration.

## [0.10.1] - 2026-12-26

### Added

- `DATABASE_POOL_SIZE`, `DATABASE_POOL_TIMEOUT_SECONDS`, `SECURITY_DATABASE_POOL_SIZE`,
  `VALHALLA_MAX_CONNECTIONS` and `API_LIMIT_CONCURRENCY` set the
  [capacity of the API process](docs/deployment.md#capacity-of-the-api-processes). The defaults keep
  the previous values. `SECURITY_CONCURRENCY` and `SECURITY_USER_CONCURRENCY` accept higher values.
- `scripts/stress-plans.py` measures simultaneous CNG and LPG plans
  ([load testing](docs/load-testing.md)).

### Fixed

- A plan no longer keeps a database connection while it waits for Valhalla. A few simultaneous plans
  could use every connection and refuse unrelated requests with 503.
- Admission has its own database connections (4 by default, in addition to the existing 8).
- Readiness, data freshness and enforcement association queries no longer block other requests.

The API contract and the database schema are unchanged.

## [0.10.0] - 2026-12-26

### Added

- The offline publication includes a gasoline and diesel file for each area, listed in the new
  optional `liquid_fuels` field of the public catalog
  ([ADR 0040](docs/adr/0040-gasoline-and-diesel.md#offline-data)). The ZIPs and `files` keep their
  format, so existing Android clients are unaffected. Android 0.42.0 and newer use the new files.
  They appear with the first set generated after a `cng` refresh of this version. No database
  migration is required.

## [0.9.0] - 2026-12-26

### Added

- Predictive plans for CNG and LPG accept `mixed_fuel`, the gasoline or diesel tank of the vehicle.
  When gas alone cannot complete the trip, the response can propose a plan that uses gas first and
  then the reserve fuel, with stops for it only if they are necessary
  ([ADR 0040](docs/adr/0040-gasoline-and-diesel.md#mixed-plan)). Requests without the field keep
  their response unchanged, so existing Android clients are unaffected. New setting:
  `MIXED_ITINERARY_MATRIX_CALL_LIMIT`. No database migration is required.

## [0.8.0] - 2026-12-26

### Added

- The ETL imports ordinary gasoline and diesel from MIMIT, with OSM hours and contacts where
  available ([ADR 0040](docs/adr/0040-gasoline-and-diesel.md)). The offline packages keep serving
  CNG and LPG, and existing Android clients are unaffected.
  Requires database migration `0008`, applied before the new ETL image runs. Each new daily data
  set adds about 50 MB of raw evidence.

- Station search, selected stops, ranked candidates and predictive plans accept `gasoline` and
  `diesel` as `fuel_type`. Their candidates are spread along the route, and a plan that hits a
  search limit returns the new state `search_incomplete`. CNG and LPG behaviour is unchanged. New
  settings: `LIQUID_CORRIDOR_MAXIMUM_RADIUS_KM`, `ITINERARY_SEARCH_LABEL_LIMIT` and
  `LIQUID_ITINERARY_MATRIX_CALL_LIMIT`.

### Changed

- An OSM fuel station without a known fuel tag is no longer assumed to sell CNG.

### Fixed

- Predictive plans with several CNG or LPG stops no longer run without limits, which could block the
  API on long trips. The plan choice is unchanged, except on some trips where opening hours refuse
  a station. A search that reaches `ITINERARY_SEARCH_LABEL_LIMIT` returns `no_complete_itinerary`.
- The CNG and LPG corridor query no longer slows down after repeated use of a database connection.

## [0.7.1] - 2026-12-24

### Fixed

- Offline street index: same-name pieces of one comune within 250 m are merged, removing
  the near-duplicate rows (about 20% of the first national index, for example a square
  listed three times). The Italian name (`name:it`) is displayed when present and the local
  or bilingual name stays searchable. Takes effect with the next offline package build; no
  format, API or database change.

## [0.7.0] - 2026-12-23

### Changed

- Weekly offline packages are published as assets of the fixed `offline-packages` GitHub
  prerelease instead of Git LFS objects
  ([ADR 0038](docs/adr/0038-offline-packages-release-assets.md)). The new public catalog
  `offline_packages/latest.json` on the `offline-assets` branch has `schema_version: 2` and
  a `base_url`. The frozen `offline_assets/` catalog keeps serving Android 0.37.0 and older.
  The publisher uses only the GitHub REST API; git, git-lfs and the LFS budget
  (`COMPASS_OFFLINE_LFS_BUDGET_BYTES`) are removed from the offline image. Set
  `COMPASS_OFFLINE_PUBLISH_TOKEN_FILE`; `COMPASS_OFFLINE_LFS_TOKEN_FILE` remains a fallback
  and the existing token scope (Contents: read and write) is sufficient. The scheduler
  marker becomes `offline-packages.last-success`, so the first run after deployment
  republishes the current local set without rebuilding it. Rebuild the `offline-assets`
  and `valhalla` images. No API contract or database change.

## [0.6.0] - 2026-12-23

### Added

- Offline street and locality index for Android packages
  ([ADR 0037](docs/adr/0037-offline-street-search.md)). The new `etl offline-streets`
  command derives named streets, localities, comuni and province codes from the cached
  Geofabrik snapshot; the weekly offline job runs it before the build and adds a regional
  `streets.tsv` with a `streetIndex` manifest entry to each ZIP. Android clients before
  0.37.0 reject packages with the index, so release Android 0.37.0 before deploying this
  backend. No API contract or database change.

## [0.5.1] - 2026-12-20

### Fixed

- Raise Valhalla's auto matrix limit (`service_limits.auto.max_matrix_distance`) from
  the 400 km default to 2,000 km. Detour matrices always cost origin to destination, so
  CNG and LPG plans for longer trips (for example Milano to Roma) failed with
  `502 routing_provider_error`. The Valhalla service applies the limit at start-up,
  including to graph generations prepared earlier, which stay unchanged on disk; a
  higher operator-set limit is kept. No API contract or database change; distributed
  Android clients are unaffected.
- Raise the default ETL memory cap (`ETL_MEMORY`) from 1.5 GiB to 4 GiB. Extracting
  the Geofabrik Italy snapshot exceeded the old cap and the job was OOM-killed, so OSM
  enrichment and the enforcement inventory stopped refreshing. An explicit
  `ETL_MEMORY` in `.env` still takes precedence.

## [0.5.0] - 2026-12-19

### Added

- `GET /api/v1/fuel/stations/nearest` returns up to 10 nearest active stations for a
  fuel, ordered by driving distance, with nominal driving time and the current price.
  PostGIS prunes a bounded candidate pool and one batched Valhalla matrix costs it.
  When routing fails, `road_costs` is `unavailable`, costs are null and prices remain.
  `/api/v1/fuel/stations` is unchanged for distributed Android clients. No migration;
  database revision `0007` is unaffected.

## [0.4.0.1] - 2026-12-19

### Fixed

- Run synchronous PostGIS queries for station lookup, corridor pruning and
  candidate enrichment in the worker thread pool. A slow database query no longer
  blocks health checks and concurrent requests on the single API worker.
- Log API failures that occur after a response has started.

### Changed

- Share route request mapping and routing/database error responses across API v1
  endpoints. Status codes, error codes, messages and the OpenAPI contract are
  unchanged; existing Android clients and database revision `0007` are unaffected.

## [0.4.0] - 2026-12-18

### Added

- Ingest and reconcile MIMIT LPG and Geofabrik OSM fuel metadata in the same
  refresh as CNG. One physical station keeps its MIMIT ID and independent
  product prices, service modes and units.
- Select LPG in API v1 station queries, detour ranking and trip planning. Calls
  from existing Android clients keep the CNG default. Migration `0007` is additive.
- Publish a verified CNG/LPG inventory inside each regional offline package.
  Updated Android clients can find fuel stations and route through a manual stop
  without a connection.

### Changed

- Reuse the last committed reconciliation when source inputs and policy are
  identical. Bound price-history materialization during changed imports.

## [0.3.0] - 2026-12-16

### Added

- Watch the full Compose routing stack and coordinate one bounded recovery per
  incident. Persist the incident lock and maintenance state, and optionally deliver
  failed-recovery alerts through Telegram. The watchdog shares the scheduler image.
  Android clients, API contract v1 and Alembic revision `0006` remain compatible.

### Changed

- Verify that PostgreSQL accepts an authenticated TCP query and that the scheduler
  has a recent loop heartbeat and a responsive Docker daemon.

### Fixed

- Fetch Ubuntu packages and security updates for API, scheduler, PostGIS and
  Valhalla builds through the official HTTPS archive. Bootstrap the API build with
  a checksum-pinned pip wheel outside the runtime virtual environment.
- Update the Docker CLI and rebuild Docker Compose and Git LFS with the Go
  security fixes for GO-2026-7051 and related advisories.

## [0.2.2] - 2026-12-14

### Changed

- Tune the Compose resource profile for a dedicated 30 GB host. Separate
  Valhalla serving and build concurrency, serialize heavy builds across
  containers, reuse the Geofabrik snapshot without staging another PBF copy,
  and compress the four regional ZIPs concurrently. API and database contracts
  are unchanged. Existing Android clients and database revisions remain compatible.
- Move public Compose defaults and startup checks into per-service configuration
  files. Keep the existing deployment overrides, service identities and volumes.
  Synchronize Compose, configuration and the scheduler image when deploying.

### Fixed

- Stop the scheduler on SIGTERM or SIGINT within the Docker grace period.
  Cancel queued work, stop the scheduler's active job containers, and preserve
  the last successful update state for backup and restart. API, Android, and
  database contracts are unchanged.

## [0.2.1] - 2026-12-13

### Fixed

- Acquire OSM CNG enrichment and enforcement data from a validated Geofabrik
  Italy PBF shared with the default Valhalla builds. Preserve the last valid
  dataset if acquisition or import fails.

## [0.2.0] - 2026-12-13

### Added

- CNG station and price ingestion from MIMIT, OSM enrichment with provenance and
  reconciliation, and routing with manual and predictive refuelling.
- Google Places destination search, vehicle and pedestrian costing, and versioned
  enforcement inventory and road association.
- Scheduled graph, CNG and enforcement refreshes, validated Valhalla graph activation
  and rollback, and weekly distribution of four compatible regional graphs via Git LFS.
- Backend version reporting, an independent SemVer release line, and versioned API
  and scheduler container images.

### Changed

- Keycloak authentication, API admission limits, separated database roles and
  hardened single-Compose deployment with PostgreSQL 16 and PostGIS 3.7.

### Removed

- The retired TomTom and Valhalla dynamic traffic overlay.
