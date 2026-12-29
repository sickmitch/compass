# Scaling the server

Compass uses the CPU and memory you give it. First let one host use all its hardware, then add
replicas, then add hosts. The app and its address do not change.

| You want | Do this |
| --- | --- |
| More plans per second on one host | [Raise the container limits](#use-the-whole-host) |
| No interruption when a container stops or a map changes | [Start the replicas](#start-the-replicas) |
| More plans, using a small second computer | [Add only a router](#add-only-a-router) |
| More than one host can give | [Add a host](#add-a-host) |
| Less load on the database | [Add a read replica](#read-replicas-of-the-database) |

## How requests travel

```mermaid
flowchart LR
    Ingress --> B[compass-balancer]
    B --> A1[compass-api] & A2[compass-api-2]
    A1 & A2 --> V[compass-valkey]
    A1 & A2 --> P[compass-pgbouncer] --> D[(compass-db)]
    A1 & A2 --> VB[compass-valhalla-balancer]
    VB --> R1[compass-valhalla] & R2[compass-valhalla-2]
```

- `compass-balancer` answers on port 8000 and as `compass-api:8000` on the `proxy` network, so the
  ingress keeps its configuration. It checks every node each 2 seconds and skips those that fail. A node that
  stops or reports 503 is skipped at once; one that is only busy keeps its work.
- `compass-pgbouncer` lets any number of API processes share 60 PostgreSQL connections
  (`DATABASE_POOLER_CONNECTIONS`). ETL and migrations connect directly.
- The API trusts the balancer by its name. `SECURITY_TRUSTED_PROXIES` still lists only your ingress.

## Use the whole host

Print limits that fit the host, review them and add them to the private `.env`:

```bash
python3 scripts/resource-profile.py
docker compose --profile routing up -d --no-build
```

This recreates PostgreSQL, so put the [watchdog in maintenance](watchdog.md#maintenance-and-shutdown)
first. The API starts one process per CPU and Valhalla one thread per CPU.

## Start the replicas

`compass-api-2` and `compass-valhalla-2` use the same limits as the first containers. Print divided
limits first, then start them:

```bash
python3 scripts/resource-profile.py --replicas 2
docker compose --profile routing --profile replicas up -d --no-build api-2 valhalla-2
docker compose logs --tail 20 balancer valhalla-balancer
```

The balancers find them by name. A nightly map update then recreates one router at a time, while the
other one answers. An API that stops first leaves the balancer, then finishes its running plans.

On one host, a replica adds continuity rather than speed: both share the same CPUs. To stop using
them, remove the containers:

```bash
docker compose --profile routing --profile replicas rm --stop --force api-2 valhalla-2
```

For a third replica, copy the four lines of `api-2` in `compose.services.yaml` as `api-3`, with the
name `compass-api-3`. Then list every node in `API_NODES`. For Valhalla, use `VALHALLA_NODES`.

The watchdog does not monitor replicas. Docker restarts one that crashes, and the balancers skip one
that does not answer.

## Add only a router

Plans are limited by the processors of Valhalla. A second computer can run just a router: no API, no
database and no secret of the server. It needs about 3 GB of memory for the map and 300 MB for each
core, and the same processor type (x86-64). If it stops, the first host continues alone.

The examples give 4 cores to the router and use the [private link](#private-link): `10.80.0.1` is the
first host, `10.80.0.2` the router. The link is required on a home network too.

**1. On the first host**, add `PRIVATE_LINK_ADDRESS=10.80.0.1` to the private `.env`. Only a graph that
the `map` job built can be copied: if `map-status` reports `legacy` as active, wait for the next nightly
update.

```bash
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-status
docker compose --profile routing --profile hosts up -d --no-deps --no-build --wait gateway graph-share
```

In its firewall, allow only port 8003 from the router.

**2. On the second computer**, check out the same release and write this `.env`. The services that need
the `unused` values do not run here; never copy the real ones.

```dotenv
COMPASS_SCHEDULER_IMAGE_REPOSITORY=ghcr.io/sickmitch/compass-scheduler
PRIVATE_LINK_ADDRESS=10.80.0.2
GRAPH_SOURCE_URL=http://10.80.0.1:8003
VALHALLA_RUNTIME_CPUS=4
VALHALLA_RUNTIME_MEMORY=6g

RUNTIME_DATABASE_URL=unused
MIGRATION_DATABASE_URL=unused
ETL_DATABASE_URL=unused
POSTGRES_OWNER=unused
POSTGRES_OWNER_PASSWORD=unused
VALKEY_PASSWORD=unused
SECURITY_IDENTITY_KEY=unused
SECURITY_ALLOWED_HOSTS=unused
OIDC_ISSUER=unused
OIDC_JWKS_URL=unused
```

Set `COMPASS_DOCKER_SOCKET` too if Docker is not rootless with user ID 1000. Then prepare the images,
copy the map and start:

```bash
docker network create compass-backend
docker compose --profile routing pull scheduled-updates
docker compose --profile routing --profile hosts build valhalla gateway
docker compose --profile routing run --rm --no-deps scheduled-updates map-sync
docker compose --profile routing --profile hosts up -d --no-deps --no-build --wait \
  valhalla gateway scheduled-updates
```

In its firewall, allow only port 8002 from the first host.

**3. On the first host**, add the router with the calls it runs at once, as many as its cores:

```dotenv
VALHALLA_WORKERS=10.80.0.2:8002*4
```

```bash
docker compose --profile routing --profile hosts up -d --no-deps --no-build --wait \
  graph-share valhalla-balancer
docker compose logs --since 2m valhalla-balancer
```

Expect no lasting `DOWN` line for `worker1` or `same-graph`. Then measure with the [load test](load-testing.md).

The balancer uses the router only while its map is the one confirmed on the first host. After a nightly
update it therefore rests until its next hourly copy, instead of mixing two maps in one plan. It also
rests if `graph-share` stops. To remove it, delete `VALHALLA_WORKERS` and recreate `valhalla-balancer`.
Update both computers to the same release together.

## Add a host

The first host keeps the database, Valkey, the scheduled jobs and the public address. Each added host
runs an API and a router, with its own copy of the graph.

### Private link

The hosts must talk over an encrypted link that authenticates both ends, such as WireGuard. The
examples use `10.80.0.1` for the first host and `10.80.0.2` for the second.

Only `compass-gateway` accepts connections from other hosts, on `PRIVATE_LINK_ADDRESS`:

| Port | Service | Used by |
| ---: | --- | --- |
| 6379 | Valkey | API of the added hosts |
| 6432 | PgBouncer | API of the added hosts |
| 8001 | API | Balancer of the first host |
| 8002 | Valhalla | Balancer of the first host, for [a router](#add-only-a-router) |
| 8003 | Graph copy, read-only | Scheduler of the added hosts |

**Never set `PRIVATE_LINK_ADDRESS` to a public address.** Valhalla and the graph copy have no login,
and the link is what encrypts all this traffic. In the firewall, allow these ports only on the private
interface and only from the other hosts.

### On the first host

Add to the private `.env`:

```dotenv
PRIVATE_LINK_ADDRESS=10.80.0.1
API_NODES=api:8000 api-2:8000 10.80.0.2:8001
```

Other hosts can copy only a graph that the `map` job built. If `map-status` reports `legacy` as active,
wait for the next nightly update. Then start the gateway and the graph copy:

```bash
docker compose --profile routing run --rm --no-deps scheduled-updates map-status
docker compose --profile routing --profile hosts up -d --no-build gateway graph-share
docker compose --profile routing up -d --no-deps --no-build balancer
```

### On the added host

Check out the same release, create the `compass-backend` and `proxy` networks, and prepare the images
as in the [release procedure](backend-release.md#deploy-an-approved-release). In its private `.env`,
copy from the first host `RUNTIME_DATABASE_URL`, `SECURITY_IDENTITY_KEY`, the `OIDC_` and `GOOGLE_`
settings, `SECURITY_ALLOWED_HOSTS` and `SECURITY_TRUSTED_PROXIES`. Then add:

```dotenv
PRIVATE_LINK_ADDRESS=10.80.0.2
SHARED_STATE_URL=valkey://:THE_VALKEY_PASSWORD@10.80.0.1:6379/0
DATABASE_POOLER=10.80.0.1:6432
SECURITY_BALANCER_HOST=gateway
GRAPH_SOURCE_URL=http://10.80.0.1:8003
```

Compose also requires `VALKEY_PASSWORD`, `POSTGRES_OWNER`, `POSTGRES_OWNER_PASSWORD`,
`MIGRATION_DATABASE_URL` and `ETL_DATABASE_URL`. Set them to `unused`: these services do not run here,
and their real passwords must stay on the first host.

Copy the graph, then start the services. Name them, so that no database starts here:

```bash
docker compose --profile routing run --rm --no-deps scheduled-updates map-sync
docker compose --profile routing --profile hosts up -d --no-deps --no-build \
  valhalla valhalla-balancer api gateway scheduled-updates
docker compose ps
```

`map-sync` compares the SHA-256 of the copied files, tries a route on them and only then activates
them. With `GRAPH_SOURCE_URL` set, the scheduler repeats it every hour and runs no other job.

### Check

On the first host, expect no `DOWN` line for the new node:

```bash
docker compose logs --since 5m balancer
curl -fsS http://127.0.0.1:8000/health/live
```

Then run the [load test](load-testing.md) and compare it with the previous one.

### Limits to know

- After a nightly update, an added host keeps the previous map until its next hourly copy.
- Offline packages are files of the first host, so only `API_PACKAGE_NODES` serve them.
- The first host is still required: it holds the database, Valkey and the public address.
- Deploy the same release on every host. To remove a host, delete it from `API_NODES` and recreate the
  balancer before you stop it.

## Read replicas of the database

Set `DATABASE_READ_HOSTS` to one or more streaming replicas of the same PostgreSQL cluster, separated
by commas, then recreate PgBouncer. They must use the port of the primary.

```bash
docker compose up -d --no-deps --no-build pgbouncer
```

Station and price queries then use the replicas. The daily Google budget, the ETL and migrations stay
on the primary. Setting up the replicas is a PostgreSQL task that Compass does not automate.

## Go back

- Set `DATABASE_POOLER=` (empty) to connect the API straight to PostgreSQL.
- Remove the added nodes from `API_NODES` to return to one host.

Recreate `api` and `balancer` after either change.
