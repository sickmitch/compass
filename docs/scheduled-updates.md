# Container-managed scheduled updates

`scheduled-updates` is a persistent Compose service in the `routing` profile. Its image
contains Python, timezone data and the Docker/Compose CLI. It starts with the deployment;
no cron, systemd units or host Python installation are required.

| Job | Europe/Rome schedule | Work |
| --- | --- | --- |
| Map | Daily at 03:00 | Fresh PBF and isolated graph generation in the stable volume, health/routing probes, activation |
| Velox/Tutor | Daily, after the 03:00 map job finishes (including failure) | OSM inventory import and all pending Valhalla associations, in batches of 500 |
| CNG | Hourly, 07:00 through 20:00 inclusive | One `etl cng` container: MIMIT station/prices, OSM enrichment, normalization |
| Offline Android ZIPs | Sunday at 01:00 | Four compatible regional ZIPs in `./offline_assets`, published as GitHub release assets |

The scheduler polls every 15 seconds and follows Italian daylight saving time.
Map and CNG jobs start in their scheduled minute. Enforcement follows the map job.
The weekly offline job catches up the most recent unfinished slot.
Attempt slots and last-success timestamps persist in `scheduled_update_state`, preventing
a restart within the same minute from launching the same slot again. CNG runs independently.
Map and offline builds share a blocking build lock: if the weekly export is still running at
03:00, the map job waits and then continues with enforcement. Three scheduler workers keep
CNG available while a build is active and another is waiting. Both builder services also
hold an exclusive lock in the same `compass_valhalla_build_lock` Docker volume. This covers manual
Compose runs and releases automatically when the container exits. Keep both services in the
same deployment project and use the scheduler commands for probing and activation. The
active graph continues serving during build and validation; switching graphs still uses the
existing checked router recreation.
Map and enforcement share a maintenance lock: a manual scheduler
invocation cannot race a graph replacement or another enforcement refresh. The nightly map
job always attempts enforcement afterwards, even if the map build/activation fails. The
previous graph is used when rollback succeeds. Direct ETL commands bypass this scheduler
lock and must not be run concurrently with maintenance.
A failed job is logged and the next scheduled slot retries. Health checks verify the
scheduler loop heartbeat and Docker connectivity. Last-success timestamps and logs
report job outcomes separately.

MIMIT may publish only daily: hourly imports reuse unchanged snapshots and do not invent
new price observations. A failed MIMIT import stops the job. A failed OSM enrichment is
logged but normalization still uses the retained OSM snapshot.

The three CNG stages run sequentially inside **one temporary container per hourly cycle**,
using `compass-etl cng` for both CNG and LPG. After reconciliation, ETL atomically exports the
public station inventory to the shared cache for the regional ZIP builder. Each importer retains its own DB session and transaction
boundary. The final JSON contains stage results and `osm_refresh_failed`; MIMIT or
normalization failure makes the job fail, while OSM failure is logged and normalization
still runs. Standalone `mimit`, `osm` and `normalize` commands remain available.
## Shutdown for backups

Put the [watchdog in maintenance](watchdog.md#maintenance-and-shutdown) before
intentionally stopping the scheduler or database for backup.

On SIGTERM or SIGINT, the scheduler stops dispatching work, cancels jobs waiting
for the build lock, and sends SIGTERM to its active one-shot containers. Compose
runs an init process in those containers to forward the signal. Shutdown cleanup
has a shared 25-second budget inside the 30-second Compose grace period. The
scheduler targets its own container names and logs when it cannot verify that one
has stopped. An interrupted update leaves the last-success marker intact. Attempt
slots keep their normal retry policy. If graph activation was interrupted, the
scheduler tries to restore the previous confirmed graph before exiting. The
dataset store retains its existing recovery record if rollback cannot complete.

After deploying the matching scheduler image and Compose configuration, validate
the stop and restart in a maintenance window:

```bash
cd ~/docker/compass-host/docker_host
time docker compose --profile routing stop scheduled-updates
docker inspect --format '{{.State.ExitCode}}' compass-scheduled-updates
docker ps --filter 'name=compass-scheduled-job-' --filter 'name=compass-map-check-'
docker compose --profile routing start scheduled-updates
```

Expect exit code `0` within 30 seconds and no scheduler-created job or probe
containers still running. Check the scheduler logs before running the backup if a
container's stop could not be verified.

## Shared Geofabrik extract

`etl osm-cache` streams the national PBF to a candidate file, checks the byte
count and extracts both inventory sets before atomically switching the cache.
The builder mounts the cache read-only and uses its verified file for the default
daily map and weekly offline jobs. The upstream builder reads a pinned file descriptor to
the selected PBF, so a later cache refresh can proceed without changing the ongoing build's
input. No second PBF is staged in the graph volume. A file lock serializes refreshes. The cache
rechecks after 45 minutes with conditional HTTP and retains the prior snapshot.
Failed refreshes wait at least ten minutes before a new acquisition attempt.
The CNG, map and enforcement schedules keep their existing times.

Keep `OSM_PBF_MAX_DOWNLOAD_BYTES` above the expected extract size, with a default
of 5 GiB. Allow disk space for three copies of the compressed PBF during refresh.
The 0.2.1 deploy creates the cache volume automatically. Clear previous OSM
acquisition overrides from the private configuration and clear a redundant
national `VALHALLA_TILE_URLS` override to share the default cached file.

To prime the cache in the deployment directory after loading the new API image:

```bash
docker compose --profile jobs run --rm --no-deps etl osm-cache
```

Expect a Geofabrik replication date and nonzero CNG and enforcement counts in
the logs. Import failure leaves the previous database snapshots available.
Manual nightly and offline jobs should run through the scheduler CLI.

## Weekly offline packages

The `offline-assets` one-shot service builds one Valhalla 3.9.0 graph from the Italy PBF
in the dedicated `offline_build_data` volume. It exports only Nord-Ovest, Nord-Est, Centro,
and Sud e Isole, using the overlapping bounds in `tools/offline-regions.json`. All four ZIPs
share one graph family. The builder checks tile hashes, matching overlapping tiles, and
native routes inside each region and across neighboring regions. It rejects ZIPs larger
than 2,000,000,000 bytes. Graphs for the serving Valhalla instance remain separate.

Before the build, the scheduler runs `etl offline-streets`, which writes the street and
locality index (`streets.tsv`, [ADR 0037](adr/0037-offline-street-search.md)) into the active
OSM snapshot once per PBF and holds the snapshot lock while it runs (hourly CNG jobs wait).
It is expected to peak near 3 GiB, within the 4 GiB `ETL_MEMORY` default. The builder refuses
an index for a different PBF and adds the regional subset to each ZIP. To run it manually:

```bash
docker compose --profile jobs run --rm --no-deps etl offline-streets
```

Every Sunday at 01:00 Europe/Rome opens a new build slot. After restarting, the scheduler
runs the most recent unfinished slot. Failures are retried with at least 30 minutes between
attempt starts. A slot completes after successful publication. An already prepared set
can be republished without rebuilding, and a lock serializes generation and publication.

The server writes dated archives and a complete-set manifest to `./offline_assets`.
`tools/publish-offline-packages.py` publishes the set with the GitHub REST API only
([ADR 0038](adr/0038-offline-packages-release-assets.md)). It requires the fixed prerelease
`offline-packages` (never Latest, never immutable), streams the four ZIPs to it as assets,
checks the `state`, `size` and `digest` reported by GitHub and fetches the first bytes of
every ZIP anonymously. Only then does it write `offline_packages/latest.json` (schema 2,
with `base_url`) on the `offline-assets` branch through the Contents API, using the blob
`sha` against concurrent writers. Finally it deletes every other regional set
([retention](#offline-package-retention)).
Verified assets are skipped on retry; incomplete or mismatched uncited ones are replaced.
Each set also includes one small gasoline and diesel file per area, if the hourly refresh has
produced their inventory.
The previous local set remains available until the remote catalog is updated and the local
catalog is switched. The same lock covers local cleanup. Allow space for the full input
graph, extracted regional tiles, new ZIPs and the previous local set.

`offline_assets/` on the `offline-assets` branch is frozen: Android 0.37.0 and older read
its `latest.json` and LFS objects. The publisher never modifies it.

### Enable and validate on the server

From the [host folder](../docker_host/README.md), switch to the release. Provision a fine-grained GitHub
token scoped to `sickmitch/compass` with repository **Contents: Read and write** (this covers
release assets and the catalog file). The account must be allowed to push to `offline-assets`.
Store the token in a file outside the host folder with mode `0600` and set
`COMPASS_OFFLINE_PUBLISH_TOKEN_FILE` in the existing `.env` to its absolute path; the former
`COMPASS_OFFLINE_LFS_TOKEN_FILE` name is still honored. Compose mounts the file read-only.
The publisher sends it only to `api.github.com` and `uploads.github.com`. Keep the GitHub
repository public so Android can fetch the catalog and assets anonymously.

```bash
docker compose --profile offline-build build offline-assets
docker compose --profile routing pull scheduled-updates
docker compose --profile routing up -d --no-deps --force-recreate --wait scheduled-updates
docker compose logs -f scheduled-updates
```

No permanent container uses the `offline-assets` image, so `docker image prune -a` deletes it. When it
is missing, the scheduler builds it from `deploy/valhalla`, mounted read-only, with the image name and
pinned base of the Compose file, and logs `Image … is missing: building it`. This needs access to the
registry and the Ubuntu archive. An existing image is never rebuilt: after a change of its Dockerfile,
run the build command above.

The scheduler catches up automatically. For a manual execution if no job is running:

```bash
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py offline-assets
docker compose exec -T scheduled-updates cat /state/offline-packages.last-success
```

Verify the [public catalog and ZIP bytes](offline-routing.md#catalog-and-device-acceptance)
before releasing an Android build that uses this channel. For failures, inspect the scheduler
logs and available space with `df -h ./offline_assets`. The completion marker identifies the
Rome scheduling slot in UTC. It was renamed from `offline-lfs.last-success` without a
fallback, so after upgrading the scheduler republishes the current slot's existing local
set once, without rebuilding it. No database migration or production graph activation is needed.

### Release asset storage and rotation

Release assets are stored without the Git LFS storage and bandwidth quotas. The 2 GiB per-asset limit of GitHub releases is enforced
before publication. The frozen LFS objects of `offline_assets/` keep their existing storage.

### Offline package retention

After each successful publication only the last set remains, on GitHub and on the server:

- **GitHub release.** Once the new catalog is public, the publisher waits six minutes, because
  GitHub can serve the previous catalog from its cache for five. It then reads the catalog again
  and deletes all regional files that the catalog does not cite. If the catalog has changed,
  nothing is deleted. A failed deletion is logged as a warning and retried at the next publication.
- **`./offline_assets`.** After `latest.json` is switched and all its files are verified, the
  builder deletes the dated ZIPs, gasoline and diesel files and manifests of any other set,
  including files left without a manifest.

A failed build, upload or check deletes no published set. Files with other names are never
deleted. There is no previous set to return to: to replace a bad set, publish a new one. A phone
whose download is cut off by the change reads the new catalog on its next attempt; its installed
areas stay usable until the new ones are verified.

## Nightly autovelox and Tutor

The 03:00 cycle runs the map job first, then `etl enforcement`, then
`etl enforcement-associate --all --limit 500`. The start of the camera refresh depends on
map-build duration; it is not a second fixed-time job that could run against the old graph.
Manual scheduler `map` runs also perform this follow-up. `enforcement` can be invoked
separately without rebuilding the map.

The existing OSM importer preserves the prior inventory on download/parse failure. Even
when the import command fails, association is attempted on that retained inventory so a
newly activated graph does not unnecessarily leave all existing controls stale. Such a run
still reports failure and does **not** advance `enforcement.last-success`. Association
failure also leaves this timestamp untouched; a successful map timestamp remains independent.

`--all` processes missing/source-stale/graph-stale records until an empty batch, including
nodes with unknown direction. Ambiguous/unmatched results are retained as explicit states;
completion does not mean every camera becomes alert-eligible. Geometry omissions, graph
changes, source changes during a batch and routing/DB errors stop the job with a failure.
Committed batches survive and the next run can resume pending work. No road/direction
eligibility rules, Android code, DB schema or external commercial service is changed.

## Map storage, activation and retention

The physical volume is always **`compass_valhalla_datasets`**, explicitly named in Compose.
`VALHALLA_VOLUME_NAME` is no longer read; an old value in `.env` has no effect and can be
removed. No job rewrites `.env` or creates a new Docker volume for each update.
Existing installations must run the one-time `map-import` procedure below before recreating
Valhalla. It copies and probes the current graph without downloading or rebuilding it.
The old volume is retained as a backup, not used as permanent storage.

Inside this volume, `datasets/map-<UTC>-<random>/` contains isolated graph generations.
`compass-datasets.json` holds the active/previous selection and any unconfirmed activation.
Each generation includes config, tiles, supporting files and a preparation marker. The
serving container resolves one concrete generation at startup and mounts the data read-only.
It directly starts Valhalla: missing data produce an error, never an implicit graph build.

The old graph serves while a fresh generation is built. A candidate must pass health and
an actual route probe before the manifest is changed. Valhalla is then recreated and checked
again. Failure restores the previous selection and router. An interrupted activation is
reverted by the next normal `valhalla-config` preparation or managed map operation. A plain
restart of only Valhalla reads the current manifest; use normal Compose deployment/recovery
for transaction recovery. Initial bootstrap failure leaves no active graph.

After confirmation and candidate shutdown, older prepared managed generations are pruned.
Active and previous generations, plus files still leased by a running router, are retained.
Adopted root files, historical Docker volumes, and incomplete generations left by an abrupt
process/container kill are never deleted automatically. Ordinary failed builds are discarded
when possible. Disk must accommodate these retained data plus the next build; a successful
update is not a guarantee that every historical backup has been removed.

03:00 is the cycle start, not a guaranteed completion time. The route probe defaults to Milan;
for a regional extract excluding Milan configure `COMPASS_MAP_PROBE_LOCATIONS` in `.env` and
recreate the scheduler. No backend-controlled schedule applies to the remote OpenFreeMap
visual basemap. See [ADR 0024](adr/0024-stable-routing-dataset-store.md).

Inspect active/previous selections or request a validated rollback without editing `.env`:

```bash
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-status
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-rollback
```

The rollback command changes the active map and recomputes enforcement associations, so use
it only when rollback is intended. It fails clearly when no previous generation is available.

On a host with `GRAPH_SOURCE_URL`, the scheduler builds nothing. Its only job is `map-sync`, every hour:
it copies the graph confirmed on the first host, verifies it and activates it like a new build
([add a host](scaling.md#add-a-host)). The copy keeps
the time of the original file, by which Compass recognizes a graph. With replicas, every activation recreates one router at a time.

## Compose integration and privileges

The scheduler mounts the Compose file, private .env, two Valhalla scripts and `deploy/valhalla` individually and read-only under `/workspace`. It also mounts the Docker socket. It discovers
the path of the host folder through its own container mounts so sibling Compose jobs resolve
bind mounts correctly even when the project moves to a different host directory. Keep the
standard container hostname (Docker container ID); do not override it. The Compose file
and `.env` must remain available in the read-only mounted deployment directory.

Access to the Docker socket gives this maintenance service control of the Docker daemon.
No `privileged` container is used; the API and client receive no Docker socket. Treat the
scheduler image and mounted repository as trusted administrative code. The supported setup
is local Linux Docker, defaulting to the rootless UID 1000 socket at
`/run/user/1000/docker.sock`, mounted inside the container at `/var/run/docker.sock`.
Set `COMPASS_DOCKER_SOCKET` in `.env` for another UID or to `/var/run/docker.sock` for
rootful Docker. Remote daemons and custom override files require explicit adaptation. The socket
source must already exist: Compose must not silently create a directory in its place.

## Deploy — operator only

After switching to the release, from the [host folder](../docker_host/README.md), with
`.env`, the database and an initial working Valhalla graph already present:

```bash
cd ~/docker/compass-host/docker_host
docker compose --profile routing config --quiet
docker compose --profile routing pull api scheduled-updates
docker compose --profile routing up -d
docker compose --profile routing ps
docker compose logs --tail 50 scheduled-updates
```

When upgrading from a checkout without `config/`, synchronize its public files along with
Compose and the tools, then pull the scheduler image. The scheduler resolves public
environment files under `/workspace/config/env` and uses the path of the host folder for the
bind mounts of the containers it starts. Wait for in-flight builds to finish before
recreating the scheduler. For a deployment using published images, use the matching
[backend release](backend-release.md#deploy-an-approved-release).

Expect a healthy scheduler and the log `Scheduler ready: Europe/Rome; map 03:00 then enforcement; CNG hourly
07:00–20:00`. Starting Compose outside the scheduled minute does not trigger a build/import.
On a new host bootstrap the graph using [deployment](deployment.md), then use the same
Compose commands. There is no additional host scheduling installation.

If you installed the superseded systemd timers, disable them **once on that existing host**
to prevent duplicate work. Do not interrupt an already running map activation:

```bash
sudo systemctl disable --now compass-map-update.timer compass-cng-update.timer
```

New hosts do not need this command. Old `.scheduled-updates` files in the repository are
not used by the container scheduler; automatic runtime state now lives in the named volume.

## Acceptance and diagnostics

After scheduled runs:

```bash
docker compose logs --since 24h --tail 200 scheduled-updates
docker compose exec -T scheduled-updates sh -c \
  'for f in /state/*.last-success /state/*.last-attempt-slot; do [ ! -f "$f" ] || { echo "$f"; cat "$f"; echo; }; done'
docker compose --profile routing ps
```

Last-success timestamps are UTC and written only on completion. The map job must leave
Valhalla healthy; the CNG job must complete normalization; enforcement must finish both
import and all association batches. `enforcement.last-success` records their completion. Verify a route and a CNG search
from the app. Return relevant bounded logs, timestamps and service status, without secrets.

For an immediate operator test, run each separately. These download data; the map test
can take hours and causes the activation restart:

```bash
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py cng
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py enforcement
```

Manual runs use the same per-job lock. Leave the scheduler running during builds. To stop
future scheduling, stop the service when no job is active:

```bash
docker compose stop scheduled-updates
```

A subsequent Compose `up` starts it again. Local tests mock Docker and providers; deployment,
image build, actual import and graph switch still require operator validation.

## Scheduler cannot connect to Docker

The container must mount the socket of the same daemon used to deploy this project.
The default host source is `/run/user/1000/docker.sock`; the container target remains
`/var/run/docker.sock`. Existing `.env` settings override this default, so update an old
`COMPASS_DOCKER_SOCKET=/var/run/docker.sock` entry when using rootless Docker. Startup checks
distinguish missing/non-socket paths, permission
failures and connection failures. The scheduler remains unhealthy and retries every
30 seconds without launching jobs until initialization succeeds.

On the host, from the host folder:

```bash
printf 'DOCKER_HOST=%s\n' "${DOCKER_HOST:-unset}"
docker context inspect --format '{{.Endpoints.docker.Host}}'
docker version --format '{{.Server.Version}}'
```

If DOCKER_HOST is set, it takes precedence over the context. For a `unix://` endpoint,
put its path (without `unix://`) in `.env` as `COMPASS_DOCKER_SOCKET`. Do not replace
`.env` or change socket permissions globally. An SSH/TCP endpoint is not a local bind
path; run this Compose deployment on the actual daemon host instead.

After syncing the fix and setting the correct socket, pull and recreate only the
scheduler (recreation also refreshes a stale bind after the daemon replaces its socket):

```bash
docker compose --profile routing pull scheduled-updates
docker compose --profile routing up -d --no-deps --force-recreate scheduled-updates
docker compose logs --tail 60 scheduled-updates
```

If startup still fails, return the host commands above and this one-shot read-only
inspection; it works even when the service is restarting:

```bash
docker compose --profile routing run --rm --no-deps --entrypoint sh scheduled-updates -c   'id; ls -ld /var/run/docker.sock; test -S /var/run/docker.sock; docker version'
```

Do not enable `privileged` or `chmod 666` the socket to mask an access error. Check
user-namespace/rootless ownership policies if the diagnostic reports permission denied.

For rootless UID 1000, set `COMPASS_DOCKER_SOCKET=/run/user/1000/docker.sock` in the existing
`.env`, then run from the host folder (no image rebuild is needed for this mount change):

```bash
test -S /run/user/1000/docker.sock
docker compose --profile routing up -d --no-deps --force-recreate scheduled-updates
docker compose exec -T scheduled-updates sh -c 'test -S /var/run/docker.sock && docker version --format "{{.Server.Version}}"'
docker compose logs --tail 40 scheduled-updates
```

Expected: both socket checks succeed, Docker prints a server version and the scheduler
logs `Scheduler ready`. If the host socket check fails, stop and inspect the active Docker
context with the commands above; do not create a placeholder file/directory. A `not a Unix
socket` error describes the mounted object, not a missing permission: do not mask it by
changing permissions. The long bind syntax keeps `create_host_path: false` so a missing
host socket fails clearly instead of creating a directory. Return the check output and
scheduler logs if startup still fails.

## Verify nightly enforcement

Expected startup log: `map 03:00 then enforcement`. To validate without another map build
(this downloads OSM inventory and updates associations), run:

```bash
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py enforcement
docker compose exec -T scheduled-updates cat /state/enforcement.last-success
```

Use the [association probe](enforcement.md#diagnostics) to inspect the outcome.
Expected: import result, per-batch progress ending with zero pending, exit code zero and a
new UTC success timestamp. Matching rates depend on source topology; ambiguous controls
must not be promoted to matched. If it fails, return command output, association diagnostic
and `docker compose logs --since 24h --tail 200 scheduled-updates`. Manual exec output is
not necessarily included in container logs. Confirm the next unattended nightly cycle
also advances the timestamp after the map job. Local mocked tests do not certify that run.

## Upgrade an existing graph to the stable store

Run from the host folder, with the existing `.env`, rootless Docker socket configuration
and working Valhalla container still present. Wait for active map/import maintenance to
finish before stopping the scheduler. The source volume must not be modified during copying.
Allow enough disk space for another copy of the current graph and supporting files (the
source PBF is not copied). Subsequent builds additionally need active, previous and candidate
storage. No API image rebuild, DB migration or APK is required.

```bash
docker compose --profile routing stop scheduled-updates
docker compose --profile routing-build stop valhalla-tiles
docker compose --profile routing pull scheduled-updates
docker compose --profile routing run --rm --no-deps scheduled-updates map-import
```

Run each command only after the previous one succeeds. `map-import` discovers the volume
mounted at `/custom_files` by the existing Valhalla container, checks it exists, mounts it
read-only, and copies the selected graph into `compass_valhalla_datasets`. A temporary
candidate must pass health and a route query before the selection is persisted. The existing
router is **not** restarted by import. A failed copy/probe leaves it untouched; retry after
resolving the reported failure. A repeated import into an initialized store does not replace
data. If the old container is already gone or has been recreated with the empty new store,
use the known source explicitly instead:

```bash
docker compose --profile routing run --rm --no-deps scheduled-updates \
  map-import --source-volume compass_valhalla_data-scheduled-20261113020009
```

After `Import verified`, switch the serving container to the permanent volume:

```bash
docker compose --profile routing up -d --wait --wait-timeout 180 valhalla
docker compose exec -T valhalla curl --fail --silent --show-error \
  -H 'Content-Type: application/json' http://127.0.0.1:8002/route \
  --data '{"locations":[{"lat":45.4642,"lon":9.1900},{"lat":45.4857,"lon":9.2045}],"costing":"auto","units":"kilometers"}' \
| jq '{status:.trip.status,km:.trip.summary.length,seconds:.trip.summary.time}'
docker compose --profile routing up -d scheduled-updates
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-status
docker inspect compass-valhalla --format '{{range .Mounts}}{{if eq .Destination "/custom_files"}}{{.Name}}{{end}}{{end}}'
```

Expected: healthy Valhalla, route `status: 0` with positive distance/time, active
`map-import-...`, previous null, no pending transaction, and mount name
`compass_valhalla_datasets`. No PBF download/build should occur during import or serving.
Return the import result, map-status, mount name and route summary. The old volume is not
removed automatically; keep it until live acceptance. The obsolete `.env` volume variable
can be removed at any time because Compose ignores it.

If import or startup fails, stop here and return the failed command output plus:

```bash
docker compose logs --tail 80 valhalla-config valhalla scheduled-updates
docker compose --profile routing config --format json | jq -r '.volumes.valhalla_data.name'
docker compose --profile routing run --rm --no-deps scheduled-updates map-status
```

Do not delete volumes or start an in-place rebuild. If import fails, the old serving container
still owns its original volume. If the subsequent serving redeploy fails, that backup is
still intact; report the logs before attempting recovery.

For the next nightly cycle (or a deliberately requested scheduler `map` run), expect a new
active `map-...` generation, previous `map-import-...`, healthy routing, the **same** physical
volume and refreshed enforcement associations. After another successful cycle, previous is
the earlier managed generation. Check ordinary container recreation retains the active
selection; exercise `map-rollback` only as a planned operator test. These checks, including
actual native read-only serving and build duration/disk use, are not established by mocks.

## Scheduler image and Compose configuration must match

An updated scheduler with an older `compose.yaml` cannot migrate datasets. The signature is
`configure-valhalla-runtime.py: error: unrecognized arguments: recover`, often accompanied
by warnings still selecting a dated volume. Failure occurs before copying the source graph.
Updating the scheduler image alone does not update the Compose file mounted at `/workspace`.
Synchronize the service entrypoints, commands, script mounts and fixed volume name together.
Preserve deployment-specific networks: all services currently use the external
`compass-backend` network; API additionally uses external `proxy`. These networks must already
exist on the operator's daemon. No automatic network creation or replacement is performed.

Startup now checks the resolved dataset configuration and required local tool files before
running jobs. A mismatch reports the incompatible fields and starts no dataset operation.
The check does not print resolved environment variables or secrets.

Before retrying import, from the server repository check:

```bash
docker compose --profile routing config --format json | jq '{volume: .volumes.valhalla_data.name, entrypoint: .services["valhalla-config"].entrypoint, command: .services["valhalla-config"].command}'
```

Expected volume: `compass_valhalla_datasets`, entrypoint:
`["python3", "/usr/local/bin/valhalla-datasets.py"]`, command: `["prepare"]`.
Keep the existing router running, rebuild `scheduled-updates`, then repeat `map-import`
using the upgrade procedure above. Do not recreate Valhalla until import is verified.

## Verify the hourly CNG job

No API container restart, DB migration, Valhalla rebuild or APK is required. At the next
hourly slot (07:00–20:00 Europe/Rome), expect one `compass-etl-run-...` container, logs for
MIMIT/OSM/normalization in sequence and one final JSON summary. A retained last-attempt
marker prevents a scheduler restart from repeating the same hourly slot.

```bash
docker compose logs --since 70m --tail 150 scheduled-updates
```

Return that output if the job fails or more than one CNG container is created per slot.
Check for another scheduler/manual ETL run before attributing unrelated jobs to this cycle.
