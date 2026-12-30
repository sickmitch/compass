# Docker deployment and operations

Run deployment commands only on the operator's server, from the [host folder](../docker_host/README.md),
which is the only part of the repository that a server needs. Paths in these commands start from there.
Local fixture tests do not establish live provider or device acceptance.

## Container names

Every service has the fixed name `compass-<service>`, for example `compass-api` and
`compass-valhalla-balancer`. On the `proxy` network, `compass-api` is the balancer, so the ingress keeps
its address. Replicas are services too, such as `compass-api-2` ([scaling](scaling.md)).
The scheduler discovers containers by service ID, without relying on the old generated names.

One-shot `docker compose run --rm` jobs still use temporary generated names, unless `--name`
is supplied ([Compose implementation](https://github.com/docker/compose/blob/v2.32.4/pkg/compose/run.go#L109)).
This allows concurrent CNG/enforcement jobs; the candidate map container already uses its own
explicit temporary name. `container_name` applies to containers created with `compose up`.

## Backend releases

Use the [backend release procedure](backend-release.md#deploy-an-approved-release)
to deploy the matching API and scheduler images and verify the database revision.
Servers download both images. Only the repository root can build them, for development and CI.

## Watchdog

The `routing` profile starts the [stack watchdog](watchdog.md) alongside the
scheduler. It shares the scheduler image and has its own persistent incident state.
Use its [maintenance procedure](watchdog.md#maintenance-and-shutdown) before
intentional stops, deployments or backup workflows that stop services.

## Configuration and cutover

Use the single Compose deployment and private `.env` in the host folder. Follow the [OIDC cutover and database instructions](../SECURITY_DEPLOYMENT.md) before starting the services. The API also publishes TCP 8000 on the Docker host. It binds to 127.0.0.1 by default. Set API_BIND_ADDRESS in .env to the host’s private address for a connector reaching it over the LAN. Only the ingress publishes HTTPS.

### Layout and local overrides

Compose describes service topology, health timings and resource limits.
[Public runtime defaults](../docker_host/config/env/) are loaded per service through `env_file`.
The API and ETL share the Valhalla endpoint default. The two graph builders share
their upstream build flags and keep separate thread settings. The files accept
the existing deployment overrides from the private `.env`. Keep credentials,
custom endpoints, host paths and deployment-specific tuning there. Each service
receives only its own database role or credentials. Start from
[.env.example](../docker_host/.env.example) for a new deployment.

[PostgreSQL](../docker_host/config/postgres/postgresql.conf) reads the cluster's existing
configuration and applies the Compass profile. Explicit `POSTGRES_*` tuning
from older `.env` files still takes priority. PostgreSQL also reads its native
`postgresql.auto.conf`. If a value differs from the profile, check `sourcefile`
in `pg_settings` before adjusting it. The startup script delegates to the
image's existing cluster validation and initialization.

The scheduler mounts the public `config/env/` directory read-only to load Compose
environment files in its own filesystem. Sibling container bind sources are still
resolved relative to the host folder on the Docker host. Keep
`compose.yaml`, `compose.services.yaml`, `config/`, `tools/` and the scheduler image
from the same revision. Host-only Compose overrides are outside the scheduler's
explicit file list. Use `.env` for overrides that must apply to scheduler jobs.

## Automatic updates

Weekly offline Android packages are generated on Sunday at 01:00 in the host folder's
`./offline_assets` directory and published as assets of the `offline-packages` GitHub prerelease, with the public catalog on
the `offline-assets` branch.
See [token provisioning and verification](scheduled-updates.md#enable-and-validate-on-the-server).

The [container scheduler](scheduled-updates.md) runs map rebuilds at 03:00, followed by autovelox/Tutor
import and road association, and CNG imports every hour from 07:00 through 20:00, Europe/Rome. Pull `scheduled-updates`
and start the `routing` profile with Compose; no host timers are needed.

## Database and source data

For an existing PostGIS 3.5 installation, use the [logical restore and cutover procedure](../SECURITY_DEPLOYMENT.md#postgis-rehearsal-and-cutover) before recreating the database. The commands below initialize a fresh deployment.

```bash
docker compose config --quiet
docker compose build db pgbouncer balancer
docker compose pull api valkey
docker compose up -d db
docker compose --profile jobs run --rm migrate
# Apply the documented role grants before starting a fresh API.
docker compose up -d balancer
docker compose logs --no-color migrate
docker compose --profile jobs run --rm --no-deps -T migrate alembic current
docker compose --profile jobs run --rm etl mimit
docker compose --profile jobs run --rm etl osm
docker compose --profile jobs run --rm etl normalize
```

Migrations must reach the repository head. Imports retain source and ingestion timestamps;
repeating an unchanged source payload reuses the ingestion rather than duplicating it.
Normalization is separate from acquisition. A failed OSM fetch must not erase valid
MIMIT data. Inspect job output and database logs if counts or idempotency differ.
Source policies and reconciliation are described in [data sources](data-sources.md).

## Updating an existing deployment

Preserve database and graph volumes, switch the host folder to the new release, review `.env.example` changes,
pull the images and run migrations before recreating services:

```bash
docker compose --profile routing pull --policy always api scheduled-updates valkey
docker compose --profile routing build valhalla pgbouncer balancer
docker compose run --rm migrate
docker compose --profile routing up -d --no-build
docker compose --profile routing ps -a
```

Before restarting an older router, verify the stable store migration below.
Run `docker compose --profile routing run --rm --no-deps valhalla-config` on the
prepared store. Check that the generated configuration omits `mjolnir.traffic_extract`.
Leave legacy archives untouched. Retire obsolete workers separately after confirming
their identity. Verify healthy routing with nominal graph costs and run the
[device checks](android.md#routing-and-recovery). Publish Android updates using
[the distribution workflow](client-updates.md). Do not delete volumes during upgrades.

## Resource profile for the Xeon E5-2680 v4

Compose defaults assume 28 logical CPUs and about 30 GB available to Compass.
Set overrides in the existing private `.env` only when the default profile differs
from the host's needs. Docker CPU quotas are shared capacity on logical CPUs; they do not
pin cores.

| Service | CPU quota | RAM cap | PID cap | Process parallelism |
| --- | ---: | ---: | ---: | --- |
| PostgreSQL/PostGIS (`POSTGRES_*`) | 3 | 4 GiB | 256 | 2 parallel workers total, 1 per query gather, 2 per maintenance command |
| API (`API_*`) | 3 | 1.5 GiB | 512 | One Uvicorn worker per CPU, if 384 MiB each fit |
| Shared state (`VALKEY_*`) | 1 | 256 MiB | 64 | Valkey, in memory only |
| Each balancer (`BALANCER_*`) | 2 | 256 MiB | 64 | One HAProxy thread per CPU |
| Connection pooler (`PGBOUNCER_*`) | 1 | 128 MiB | 32 | One PgBouncer process |
| Routing (`VALHALLA_RUNTIME_*`) | 6 | 4 GiB | 128 | One worker per CPU for each Valhalla pipeline stage |
| Graph build (`VALHALLA_BUILD_*`) | 12 | 14 GiB | 256 | 12 native build threads |
| Android offline (`COMPASS_OFFLINE_*`) | 12 | 14 GiB | 256 | 12 native build threads, up to 4 independent regional ZIP writers |
| ETL (`ETL_*`) | 2 | 4 GiB | 128 | 2 libosmium pool threads, plus the reader and application |
| Scheduler (`SCHEDULER_*`) | 0.5 | 256 MiB | 64 | Existing scheduler workers and schedules |

PostgreSQL starts with `shared_buffers=1GB`, `effective_cache_size=3GB`,
`work_mem=4MB`, `maintenance_work_mem=256MB`, `autovacuum_work_mem=64MB`,
`max_worker_processes=8` and 256 MiB of `/dev/shm`. The cache size estimate
guides the planner. PostgreSQL can allocate work memory per operation and worker,
so increase it only against measured query concurrency and temp-file usage.
The API and Valhalla read their own CPU quota at startup, so raising `API_CPUS` or
`VALHALLA_RUNTIME_CPUS` is enough to add processes or threads. `API_WORKERS` and
`VALHALLA_RUNTIME_THREADS` force a number instead.

A routing worker keeps up to about 300 MB, and all of them share the pages of the map. Raise
`VALHALLA_RUNTIME_MEMORY` together with `VALHALLA_RUNTIME_CPUS`, and recreate `valhalla-balancer` with
`valhalla`, because it sends each router as many calls as it has workers
([ADR 0043](adr/0043-parallel-route-costs.md)).

On a larger host, let the interactive services use all of it. This prints limits for the private
`.env`, after setting aside the memory of one nightly build:

```bash
python3 scripts/resource-profile.py
```

Set `VALHALLA_RUNTIME_THREADS`, `VALHALLA_BUILD_THREADS` and `COMPASS_OFFLINE_THREADS`
independently. `VALHALLA_THREADS` is a compatibility fallback for runtime only.
Remove an old runtime thread value from `.env` to follow the CPU quota.
The runtime defaults to a 64 MiB tile-cache target **per reader**, with a 16 MiB minimum,
and keeps each graph
generation immutable. That target excludes other allocations, mapped tiles and filesystem
cache. Keep `COMPASS_OFFLINE_ZIP_WORKERS` at 4 on fast storage. On a shared disk, test
2 or 1 against route latency while compressing. The archive is indexed and hashed once
before the workers read their tiles, so a larger worker count cannot exceed the number of
regions. The upstream graph builder also has serial phases and may use fewer threads
when there are fewer tiles.

One heavy job plus DB, API, routing, one ETL and the scheduler sums to 27.75 GiB
and 26.5 logical CPUs at the configured ceilings. Builds use lower CPU shares under
contention (`VALHALLA_BUILD_CPU_SHARES` for both jobs) and have a swap limit equal to their RAM cap. Account separately for overlaps
such as a routing candidate or another ETL container. On a smaller host reduce build
threads, quotas and ZIP concurrency together and validate memory before increasing
load. Keep disk space for the staged PBF, retained cache versions, graph tiles, tar,
probes and ZIP staging. Keep filesystem cache enabled and prefer SSD storage for the
Docker data root and offline output. Inspect `io.stat`, `io.pressure` and device
latency before increasing compression concurrency. CPU and memory figures above are
ceilings, not reservations.

### Applying and observing the profile

Use the existing Compose project and volumes. Wait for any old map, offline and ETL
containers to finish before upgrading the scheduler and its job definitions. Review
`docker ps` and scheduler logs for running work. A builder started with an older
Compose file cannot participate in the new shared lock. Apply the profile in a
maintenance window because Compose may recreate PostgreSQL, the API and Valhalla
when their parameters change. Follow the [scheduler deployment](scheduled-updates.md#deploy--operator-only)
and existing [backend release procedure](backend-release.md) for registry-based deployments.

From the host folder after applying the profile:

```bash
docker compose --profile routing config --quiet
docker compose exec -T db sh -ec 'exec psql -X -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
SELECT name, setting, unit, source FROM pg_settings
WHERE name IN ('shared_buffers', 'effective_cache_size', 'work_mem',
  'maintenance_work_mem', 'autovacuum_work_mem', 'max_worker_processes',
  'max_parallel_workers', 'max_parallel_workers_per_gather',
  'max_parallel_maintenance_workers') ORDER BY name;
SQL
docker compose exec -T api sh -c 'tr "\000" " " </proc/1/cmdline; echo'
docker compose exec -T valhalla sh -c 'grep ^Threads /proc/1/status'
docker compose logs --tail 25 valhalla
docker stats --no-stream
```

On cgroup v2, inspect each active container with `docker exec CONTAINER cat
/sys/fs/cgroup/cpu.max /sys/fs/cgroup/cpu.stat /sys/fs/cgroup/memory.peak
/sys/fs/cgroup/memory.events /sys/fs/cgroup/pids.peak /sys/fs/cgroup/io.stat`.
If the kernel lacks peak counters, sample `memory.current` and `pids.current`.
High `nr_throttled` or growing I/O pressure alongside rising route latency identifies
contention. Check `oom_kill` and the gap between PID peak and cap. Compare API and
route latency during an ordinary build and keep an eye on host `MemAvailable`,
swap-in and swap-out. On rootless Docker, verify the CPU, memory and PID controllers
are delegated and effective. Valhalla logs the configured worker count; PID counts
include pipeline stages and native support threads.

### Capacity of the API processes

A request holds a database connection only while a query runs, not while it waits for Valhalla.
Budgets, concurrency slots and search sessions live in Valkey, so any process can answer any
request ([ADR 0041](adr/0041-scalable-api-and-shared-state.md)). Set these in the private `.env` and
recreate the API:

| Variable | Default | Bounds |
| --- | ---: | --- |
| `API_WORKERS` | 0 | Processes; 0 follows the CPU and memory limits of the container |
| `DATABASE_CONNECTIONS` | 40 | Query connections shared by the processes of the container |
| `DATABASE_POOL_SIZE` | 0 | Query connections of each process; 0 divides `DATABASE_CONNECTIONS` |
| `DATABASE_POOL_TIMEOUT_SECONDS` | 3 | Wait for a free connection before a 503 |
| `DATABASE_POOLER_CONNECTIONS` | 60 | PostgreSQL connections that all API processes share |
| `SECURITY_DATABASE_POOL_SIZE` | 2 | Connections of each process for the daily Google budget |
| `VALHALLA_MAX_CONNECTIONS` | 100 | Simultaneous routing calls of each process; more wait |
| `VALHALLA_MATRIX_CONCURRENCY` | 24 | Matrices that one plan asks for at once; 1 asks for them in turn |
| `VALHALLA_NODE_CALLS` | routing CPUs | Calls that each router runs at once; more wait in the balancer, short ones first |
| `VALHALLA_WORKERS` | none | Routers of other hosts, as `host:port*calls` ([add a router](scaling.md#add-only-a-router)) |
| `API_LIMIT_CONCURRENCY` | 1000 | Open client connections of each process, idle ones included, before a 503 |
| `SECURITY_CONCURRENCY` | 0 | Requests running at once on the whole server; 0 follows the live processes |
| `SECURITY_CONCURRENCY_PER_PROCESS` | 8 | Requests that each live process adds |
| `SECURITY_DOWNLOAD_CONCURRENCY` | 0 | Offline downloads at once; 0 allows 4 for each live process |
| `SECURITY_GLOBAL_PER_MINUTE` | 0 | Requests per minute on the whole server; 0 allows 3000 for each live process |
| `SECURITY_QUEUE_SECONDS` | 5 | Wait for a free place before a 429; 0 refuses at once |
| `SECURITY_QUEUE_LENGTH` | 64 | Requests that each process keeps waiting |

Keep `DATABASE_POOLER_CONNECTIONS` below PostgreSQL's `max_connections` (100 by default), with room for the ETL and maintenance.
Measure changes with the [load test](load-testing.md).

### Shared state

`compass-valkey` holds only values that expire within minutes. A restart ends the current searches and
clears the per-minute budgets; the daily Google budget stays in PostgreSQL. While Valkey is
unreachable the API refuses requests with 503 `admission_unavailable` and recovers by itself.

Set `VALKEY_PASSWORD` in the private `.env` before the first deployment of 0.11.0, with letters and
digits only, because it becomes part of a URL:

```bash
printf 'VALKEY_PASSWORD=%s\n' "$(openssl rand -hex 32)" >> .env
docker compose --profile routing pull valkey
```

Check it after the deployment. Expect `healthy`, then one `Starting ... API processes` line:

```bash
docker inspect --format '{{.State.Health.Status}}' compass-valkey
docker compose logs api | grep 'API processes'
```

## Valhalla graph bootstrap and recovery

Valhalla always uses the named persistent volume **`compass_valhalla_datasets`**.
Dataset generations and active/previous selections live inside it. `VALHALLA_VOLUME_NAME`
is obsolete and ignored; no volume selection belongs in `.env` anymore.
Before recreating an existing installation, follow the
[one-time stable-store migration](scheduled-updates.md#upgrade-an-existing-graph-to-the-stable-store):
`map-import` copies and probes the old graph, preserving its source volume as a backup.
It does not download or rebuild the map and leaves the existing router running until redeploy.

For a first installation only, from the host folder with `.env` configured and the
pinned Valhalla image available:

```bash
docker compose --profile routing pull api scheduled-updates valkey
docker compose --profile routing build db pgbouncer balancer valhalla
docker compose up -d db migrate
docker compose --profile routing run --rm --no-deps scheduled-updates map
docker compose --profile routing up -d
```

The explicit map job builds an isolated generation, probes a candidate, selects the graph,
and verifies the live router. It then imports/associates enforcement. If that last import
fails, the map can already be active: inspect `map-status` and logs before requesting another
lengthy build. Initial Italy downloads/builds may take substantial time and disk space.
For a regional graph, set `VALHALLA_TILE_URLS` and a matching `COMPASS_MAP_PROBE_LOCATIONS`
before bootstrap. See the [resource profile](#resource-profile-for-the-xeon-e5-2680-v4) for serving and build concurrency.

### Refresh and rollback

The container scheduler starts the map cycle at 03:00 Europe/Rome. To explicitly refresh,
inspect the selection, or restore the previous graph:

```bash
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-status
# Downloads/builds a new generation, then refreshes enforcement:
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map
# Only when intentionally rolling back; validates and switches the previous generation:
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-rollback
```

Serving mounts data read-only and never builds or downloads. An empty or invalid store
fails explicitly. The old `VALHALLA_FORCE_REBUILD` override is obsolete: every explicit map
job starts in a fresh generation, and a builder without `--generation` refuses to start.
Do not run all profiles with `up` or delete volumes to repair a graph. Pruning retains
active/previous/in-use generations and does not remove adopted root files or old Docker volumes.

After activation, expect healthy Valhalla and a successful route. From the host folder:

```bash
docker compose --profile routing ps -a
docker compose exec -T valhalla curl --fail --silent --show-error http://127.0.0.1:8002/status
docker compose exec -T valhalla curl --fail --silent --show-error \
  -H 'Content-Type: application/json' http://127.0.0.1:8002/route \
  --data '{"locations":[{"lat":45.4642,"lon":9.1900},{"lat":45.4857,"lon":9.2045}],"costing":"auto"}' \
| jq '{status:.trip.status,distance:.trip.summary.length,seconds:.trip.summary.time}'
```

The example route is inside Milan; use the configured regional probe if Milan is outside
coverage. Expect `status: 0` and positive distance/time. A healthcheck alone does not certify
the route. Follow the [upgrade checks](scheduled-updates.md#upgrade-an-existing-graph-to-the-stable-store)
for native build/activation/recreation and rollback acceptance.

### Routing diagnostics

If tile construction or startup fails, return:

```bash
docker compose --profile routing --profile routing-build ps -a
docker compose --profile routing logs --no-color --tail=300 valhalla api db migrate
docker compose --profile routing run --rm --no-deps valhalla-config status
docker compose --profile routing exec -T valhalla sh -c \
  'find /custom_files -maxdepth 3 -type f -printf "%p %s bytes\n" | sort | head -100'
```

If Valhalla is healthy but the API is not ready or routing fails, also return:

```bash
docker compose --profile routing exec -T api python -c \
  "import urllib.request; print(urllib.request.urlopen('http://valhalla:8002/status', timeout=5).read().decode())"
docker compose --profile routing exec -T api python -c \
  "import json,urllib.request; data=json.dumps({'locations':[{'lat':45.4642,'lon':9.1900},{'lat':45.4857,'lon':9.2045}],'costing':'auto','shape_format':'polyline6'}).encode(); request=urllib.request.Request('http://valhalla:8002/route',data=data,headers={'Content-Type':'application/json'}); print(urllib.request.urlopen(request,timeout=60).read().decode())"
docker compose --profile routing logs --no-color --tail=300 api valhalla
```

Return the tile job's final output, `ps -a`, PBF identity line, both status/health bodies and the
complete Compass route response. If an invariant fails, include the matching diagnostics. Do not
return `.env`, credentials or the full PBF. A deployment that fails these invariants must be fixed
before proceeding into functionality that depends on routing.

## Destination search configuration

### Google Places (New) destination selector

First verify the country associated with the Google Cloud billing account. For the currently
implemented EEA/MapLibre separation configure:

```dotenv
DESTINATION_SEARCH_PROVIDERS=google_places_new
GOOGLE_PLACES_ENABLED=true
GOOGLE_PLACES_API_KEY=replace-with-a-server-restricted-key
GOOGLE_PLACES_CONTRACT_REGIME=eea
TOMTOM_SEARCH_ENABLED=false
DESTINATION_SEARCH_FALLBACK_ENABLED=false
GOOGLE_PLACES_TEXT_SEARCH_ENABLED=false
GEOCODING_PROVIDER=none
```

For ordinary-place discovery along an already calculated route, enable the dedicated Text Search
operation as well:

```dotenv
GOOGLE_PLACES_TEXT_SEARCH_ENABLED=true
DESTINATION_ALONG_ROUTE_ENABLED=true
DESTINATION_ALONG_ROUTE_PAGE_SIZE=10
DESTINATION_ALONG_ROUTE_MAX_GEOMETRY_POINTS=50000
DESTINATION_ALONG_ROUTE_MAX_ENCODED_CHARS=100000
```

This does not enable the legacy `/places/search` adapter: `GEOCODING_PROVIDER=none` keeps that path
disabled.

`GOOGLE_PLACES_CONTRACT_REGIME=unverified` is the safe default and prevents API startup when Google
destination search is enabled. A verified `non_eea` value is also blocked pending a separate terms
review; do not infer the regime from device position. Enable Places API (New), billing, quota and
server-compatible key restrictions, then recreate only the API.

Autocomplete and Details share an ephemeral session token. The service rate limit, provider
concurrency, timeout, query threshold and bias are controlled by the documented
`DESTINATION_SEARCH_*` defaults in [the API configuration](../docker_host/config/env/api.env). Android debounce is configured only at build time with Gradle property
`DESTINATION_SEARCH_DEBOUNCE_MS` (default 800). Keep `DESTINATION_SEARCH_MIN_CHARS`
consistent in Gradle and the server environment. Request language comes from the client.

Test suggest and resolve with one account on the same worker. Confirm attribution,
debounce, cancellation and no stale results. Check admin metrics and quota when the
provider returns errors. Report only status, latency and correlation ID.

Do not restore the obsolete `GEOCODING_PROVIDER=nominatim_google` corroboration configuration from
legacy deployments. It is deliberately incompatible with the active Google-only registry and
causes startup validation to fail. Keep the key only in the server `.env`; it is never an Android
build setting. Recreate the API after changing the configuration:

```bash
cd ~/docker/compass-host/docker_host
docker compose up -d --force-recreate api
```

## Acceptance and diagnostic output

Validate liveness, readiness and an authenticated route before device testing. Use the OIDC curl configuration described in the public deployment guide. The API image need not contain curl: use Python urllib for internal
connectivity inspection as shown above. Do not send credentials in returned artifacts.

If an invariant fails, return the failing request/response with secrets removed, job
exit status, `docker compose --profile routing ps -a` and bounded API/Valhalla/database
logs. For CNG scenarios check station counts, maximum detour, reserve reachability and
opening state at arrival, not just HTTP success. [API documentation](api.md) specifies
current contracts.
