# Compass host folder

Everything a Compass server needs: Compose files, public configuration, local image builds, jobs and
maintenance scripts. The first host and a second one that only runs a router use the same folder with a
different `.env`. No other part of the repository is needed.

| Path | Content |
| --- | --- |
| `compose.yaml`, `compose.services.yaml` | Services of both hosts |
| `.env.example` | Settings of the first host |
| `router.env.example` | Settings of a host that only runs a router |
| `backend-version.env` | Release that these files belong to. Do not edit it |
| `config/` | Public configuration read by the containers |
| `deploy/` | Images built on the host, and the database grants |
| `tools/` | Map and offline package jobs |
| `scripts/` | Resource profile, database restore and checks |
| `.env`, `offline_assets/` | Private settings and generated packages, never in Git |

The API and scheduler images are downloaded from GHCR. Requirements: Linux x86-64, Git, Docker with
Compose 2.20 or newer, and Python 3 for the scripts.

## Get only this folder

The `docker-host` branch holds only these files and always matches the last backend release. Run this on
each host. All commands in the guides start from `~/docker/docker_host`.

```bash
git clone -b docker-host --single-branch https://github.com/sickmitch/compass.git ~/docker/docker_host
cd ~/docker/docker_host
```

Git ignores `.env`, `offline_assets/` and the token file, so they stay on the host.

## Update or go back

`git pull --ff-only` brings the files of the last release. The running containers do not change until you
follow the
[release procedure](https://github.com/sickmitch/compass/blob/main/docs/backend-release.md#deploy-an-approved-release).
Use the same release on every host.

Each release is one commit. To go back, find it, select it and deploy it with the same procedure, after
checking that the database revision is compatible:

```bash
git log --oneline
git switch --detach COMMIT
```

`git switch docker-host` returns to the last release. The branch starts from 0.17.0: for an older release use
the full repository.

## Move an existing first host

The Compose project, container names and volumes stay the same, so the database and the maps are not
copied. The services restart once: choose a quiet moment, away from the 03:00 map job and the Sunday
01:00 packages. The old checkout, here `~/docker/compass`, stays untouched until the end.

**1. Prepare.** From the new folder:

```bash
cp -p ~/docker/compass/.env .env
grep -nE '^COMPASS_(OFFLINE_[A-Z]+_TOKEN_FILE|VERSION_FILE|BACKEND_VERSION|CONFIG_ENV_DIR|COMPOSE_SERVICES_FILE|HOST_REPOSITORY)=' .env
docker compose --profile '*' config --quiet
docker compose --profile routing pull --policy always api scheduled-updates valkey
```

If `grep` prints a token file inside the old checkout, move that file elsewhere and correct its path.
Delete the other lines it prints. When you come from a release
older than 0.16.0, also run `docker compose build db pgbouncer balancer` and
`docker compose --profile routing build valhalla`. Check that the database is at
[the revision of this release](https://github.com/sickmitch/compass/blob/main/docs/backend-release.md#compatibility).

**2. Pause the old services.** The second command must list no running job:

```bash
cd ~/docker/compass
docker ps --filter name=compass-scheduled-job- --filter name=compass-map-check-
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance on
docker compose --profile routing stop watchdog scheduled-updates
```

**3. Start from the new folder:**

```bash
cd ~/docker/docker_host
mv ~/docker/compass/offline_assets .
docker compose --profile routing up -d --no-build --pull never --wait \
  db pgbouncer valkey valhalla valhalla-balancer api balancer scheduled-updates
```

If the host also serves a router or uses replicas, start those too:

```bash
docker compose --profile routing --profile hosts up -d --no-deps --no-build --wait gateway graph-share
docker compose --profile routing --profile replicas up -d --no-deps --no-build --wait api-2 valhalla-2
```

**4. Check, then restart the watchdog.** Use your `API_BIND_ADDRESS` if it is not the default:

```bash
curl -fsS http://127.0.0.1:8000/health/live
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-status
docker compose --profile routing up -d --no-deps --no-build --pull never watchdog
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance off
docker compose --profile '*' ps -a
```

No container may still use the old checkout. This must print nothing:

```bash
docker ps -aq --filter label=com.docker.compose.project=compass \
  | xargs docker inspect --format '{{.Name}} {{range .Mounts}}{{.Source}} {{end}}' | grep "$HOME/docker/compass/"
```

Keep the old checkout until the next nightly update succeeds, then delete it. **To go back**, repeat step 2
from the new folder, move `offline_assets` back and run the commands of steps 3 and 4 from the old one.

## Set up a new first host

Create the private settings and the networks, then follow the
[deployment guide](https://github.com/sickmitch/compass/blob/main/docs/deployment.md#database-and-source-data):

```bash
install -m 600 .env.example .env
docker network create compass-backend
docker network create proxy
```

## Set up or move a router host

It runs only Valhalla, the gateway and the hourly map copy: no API, no database and no secret. Prepare
the first host and the private link as described in
[Add only a router](https://github.com/sickmitch/compass/blob/main/docs/scaling.md#add-only-a-router).

On a new router, write the addresses and cores in `.env` and create the network:

```bash
install -m 600 router.env.example .env
docker network create compass-backend
```

On an existing one, copy the current settings instead: `cp -p ~/docker/compass/.env .env`. Then, in both
cases:

```bash
docker compose --profile routing pull scheduled-updates
docker compose --profile routing --profile hosts build valhalla gateway
docker compose --profile routing run --rm --no-deps scheduled-updates map-sync
docker compose --profile routing --profile hosts up -d --no-deps --no-build --wait \
  valhalla gateway scheduled-updates
```

While Valhalla restarts, the first host works alone. The old checkout can then be deleted.
