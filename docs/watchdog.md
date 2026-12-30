# Stack watchdog

`watchdog` starts with the `routing` profile and uses the same published image as
`scheduled-updates`. It observes the regular Compose containers for `db`, `pgbouncer`,
`valkey`, `valhalla`, `valhalla-balancer`, `api`, `balancer` and `scheduled-updates` by
project and service label. [Replicas](scaling.md#start-the-replicas) are not monitored. It runs
independently of their health. Startup grace is 180 seconds and recovery requires
three consecutive failures for the same service. Healthcheck startup budgets are
respected. A Docker inspection error interrupts the sequence of observations.

During recovery the watchdog stops the scheduler first and PostgreSQL last.
PostgreSQL receives its configured stop signal with escalation disabled. Docker
commands have bounded client waits. The watchdog starts the DB and router first.
The API waits for the DB, PgBouncer and Valkey, and the scheduler waits for the DB and router. Existing
containers are started by ID. To recreate a missing container, the watchdog uses
the synchronized Compose files for the exact project, checks that the image,
named volumes and networks exist locally, and starts only the requested service.
Valhalla reads its already prepared graph in the existing volume. Use the
[dataset bootstrap procedure](deployment.md) for a new or missing graph store.

The 300-second deadline includes the shutdown and startup commands. Three
consecutive positive health checks complete recovery. An unsuccessful attempt
leaves a durable incident lock. Ten minutes of continuously observed healthy
state rearms autohealing. An unavailable observation or watchdog restart resets
the stabilization timer. If the watchdog dies during recovery, it resumes health
verification and any startup operations it has not journaled. It never repeats
the stop phase. An already journaled command with uncertain outcome is left for
verification and eventual manual intervention. A Docker daemon can finish a
previously accepted command after the watchdog's client timeout.

## Deploy 0.3.0

These commands use the full checkout of that release. Since 0.17.0 servers use the
[host folder](../docker_host/README.md). From the existing deployment checkout, pause the watchdog if one is already
running. For the first deployment of 0.3.0 this step is unnecessary.

```sh
cd ~/docker/compass
git fetch origin tag backend/v0.3.0
git switch --detach backend/v0.3.0
```

Add the following to the existing private `.env`. Keep permissions at `0600`,
the same Compose project and the same configured database volume. Fill both
Telegram values to receive notifications. Set optional variables only when
the socket or daemon hostname defaults need overriding.

```dotenv
COMPASS_API_IMAGE_REPOSITORY=ghcr.io/sickmitch/compass-api
COMPASS_SCHEDULER_IMAGE_REPOSITORY=ghcr.io/sickmitch/compass-scheduler
WATCHDOG_ENABLED=true
WATCHDOG_CHECK_INTERVAL=30
WATCHDOG_STARTUP_GRACE_PERIOD=180
WATCHDOG_FAILURE_THRESHOLD=3
WATCHDOG_RECOVERY_TIMEOUT=300
WATCHDOG_SUCCESS_THRESHOLD=3
WATCHDOG_STABILIZATION_PERIOD=600
WATCHDOG_TELEGRAM_BOT_TOKEN=
WATCHDOG_TELEGRAM_CHAT_ID=
WATCHDOG_TZ=Europe/Rome
# WATCHDOG_DOCKER_SOCKET=/run/user/1000/docker.sock
# WATCHDOG_HOSTNAME=docker
```

The watchdog uses `COMPASS_DOCKER_SOCKET` by default. Both services must point at
the daemon that manages this project. The default in the sample is appropriate
for rootless UID 1000. Use the correct `/run/user/<uid>/docker.sock` or
`/var/run/docker.sock` for the deployment. Set any recovery-relevant overrides,
including image repositories and bind paths, in the private `.env` and the
tracked Compose inputs. Recovery uses the repository's standard Compose file
pair and the mounted service env files. If a custom Compose file or shell-only
override is required for safe recreation, set `WATCHDOG_ENABLED=false` until the
same settings are present in the recovery inputs.

```sh
docker compose --profile routing config --quiet
docker compose --profile routing pull --policy always api scheduled-updates
docker image inspect --format '{{json .RepoDigests}}' \
    ghcr.io/sickmitch/compass-api:0.3.0 ghcr.io/sickmitch/compass-scheduler:0.3.0
```

Compare the digests with the [backend release](https://github.com/sickmitch/compass/releases/tag/backend%2Fv0.3.0).
Verify the [existing Alembic revision](backend-release.md#deploy-an-approved-release)
is `0006`. The update requires no database migration. Apply the API and scheduler
images during a maintenance window, then start the watchdog.

```sh
docker compose --profile routing up -d --no-deps --no-build --pull never --wait api scheduled-updates
docker compose --profile routing up -d --no-deps --no-build --pull never watchdog
docker compose --profile routing ps -a db valhalla api scheduled-updates watchdog
docker compose logs --tail 60 watchdog
docker compose exec -T watchdog python3 /opt/compass/watchdog.py status
```

The new authenticated local Postgres health probe takes effect on the next
planned DB container recreation. For an in-place check first run
`docker compose exec -T db sh /etc/compass/postgres/healthcheck.sh`. Expect
exit code 0. The API probe checks local HTTP liveness. Valhalla checks its
local `/status`. Scheduler health requires a recent loop heartbeat and a responsive
Docker daemon. Job/provider failures are tracked separately in scheduler logs.

## Maintenance and shutdown

From the host folder, enable persistent maintenance before deployments,
backups that stop services, restores, or manual interventions.

```sh
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance on
docker compose exec -T watchdog python3 /opt/compass/watchdog.py status
docker compose stop watchdog
```

If status reports a recovery in progress, allow any already-issued Docker
command to settle and inspect the monitored containers before making manual changes.
To intentionally stop the stack, perform the steps above and then run
`docker compose --profile routing stop`. Leave the maintenance marker in place
until the stack is ready again. For rollback to a Compose revision without
the watchdog, stop it before checking out the older revision. Keep its state
volume so a later upgrade retains the incident and maintenance state.

To resume after maintenance, start the monitored services and confirm
health. Start or recreate the watchdog and clear the maintenance marker.

```sh
docker compose --profile routing up -d --no-build --pull never --wait \
  db pgbouncer valkey valhalla valhalla-balancer api balancer scheduled-updates
docker compose --profile routing up -d --no-deps --no-build --pull never watchdog
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance off
docker compose logs --tail 60 watchdog
```

Maintenance suspends new recovery and Telegram deliveries. Clearing maintenance
starts a fresh grace period for new incidents. Existing failed incidents still
require stabilization. Use `WATCHDOG_ENABLED=false` and recreate `watchdog` for
a longer configuration-level disable.

### Manual incident reset

Fix the service failures and verify health first. Reset requires the maintenance
marker and exclusive access to the state volume. Notification history and
pending notifications are retained.

```sh
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance on
docker compose stop watchdog
docker compose --profile routing run --rm --no-deps watchdog reset
docker compose --profile routing up -d --no-deps --no-build --pull never watchdog
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance off
```

### Telegram

After storing the bot token and chat ID privately, recreate the watchdog to
load the settings and send a labeled test message. This does not trigger a
recovery or change the journal.

```sh
docker compose --profile routing up -d --no-deps --no-build --pull never watchdog
docker compose exec -T watchdog python3 /opt/compass/watchdog.py telegram-test
```

Expect `Telegram test: sent` and one message in the chat. Initiate the bot
conversation first or add the bot to the group with permission to post.
Failures before submission, Telegram 429 and explicit temporary API failures
stay queued. Each dispatch sends at most one notice, with persisted retry
delays from 1 minute to 1 hour and longer delays when Telegram asks for them.
A permanent rejection or ambiguous delivery is marked for operator review
in `status` and logged. Telegram offers no send idempotency key. A lost
response after submission or a crash during sending can leave the outcome
unknown, so the watchdog avoids resending that message automatically. Inspect
the chat in this case. Successful recoveries generate zero notifications.

## Privileges and validation

The image is read-only, drops Linux capabilities, exposes no port and connects
only to its own Compose bridge for HTTPS egress. The daemon socket grants
control of containers and files available to the daemon account. The read-only
bind prevents replacing the socket file and still allows Docker API writes.
The application filters every target by project and service, but a compromised
process can bypass those application checks. Use a dedicated rootless daemon
and deployment account to limit impact. A generic endpoint-filtering socket
proxy would still grant daemon-wide create, start and stop operations. A
project-aware Docker authorization layer would need to validate those actions
and bind sources. See [Docker socket access](https://docs.docker.com/engine/security/protect-access/)
and [rootless socket paths](https://docs.docker.com/engine/security/rootless/tips/).

Recovery needs access to the private deployment `.env` and the selected Compose
inputs to recreate missing services with their current credentials. These are
mounted read-only, are absent from the image and are neither printed nor sent
to Telegram. Recreate the watchdog to pick up synchronized bind-mounted files
and a replaced daemon socket. Preserve the `watchdog_state` volume across
restarts. An unreadable or damaged journal requires review before restarting.
A named volume missing at recovery time requires manual intervention instead of
allowing Compose to create an empty replacement.

Use the unit suite for failure, restart and notification simulations.
The opt-in integration case requires a temporary rootless daemon with the
local scheduler image. It uses unique project names and synthetic containers.
Never inject failures into the live stack.

```sh
.venv/bin/python -m pytest -q tests/test_watchdog.py tests/test_security_compose.py
COMPASS_WATCHDOG_TEST_SOCKET=/tmp/compass-watchdog-docker.TEST/run/docker.sock \
    .venv/bin/python -m pytest -q tests/test_watchdog_docker_integration.py
```
