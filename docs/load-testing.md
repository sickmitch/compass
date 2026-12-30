# Load testing

`scripts/stress-plans.py` requests CNG and LPG plans at the same time for 5, 15, 30, 60 and 120
simulated users. It signs in like the app (authorization code with PKCE), releases all the users of
a step together, and signs out at the end. Run it only against a server you operate, outside the
nightly map build. It loads the live service.

## Run

From the repository root, with the project virtual environment:

```bash
mkdir -p config/local
install -m 600 config/stress-plans.env.example config/local/stress-plans.env
# Replace every CHANGE_ME. config/local is ignored by Git.
set -a; . config/local/stress-plans.env; set +a
.venv/bin/python scripts/stress-plans.py --output config/local/stress-report.json
```

Quote values that contain spaces or shell characters. `--levels 5 15` runs only those steps.
Accounts with a second factor or a pending password change cannot sign in.

## Read the report

Each step shows answers per second, the 50th and 95th percentile and the slowest answer, for each
fuel. Results are counted separately:

| Result | Meaning |
| --- | --- |
| `plan` | A plan, or confirmation that no stop is needed |
| `no_plan` | A valid answer without a feasible trip |
| `429 rate_limited` | An admission limit refused the request; the server is protecting itself |
| `503 admission_unavailable` | The shared state was busy or unreachable |
| `503 routing_unavailable`, other `503` | Valhalla, the database or Uvicorn had no free capacity |
| `504 request_timeout`, `client_timeout` | The plan did not finish in time |

The test pauses 10 seconds between steps, and 30 after a timeout. This suits a server with raised limits.
With the default limits use `--pause 70`: budgets renew each minute, and a request that timed out keeps
its slot for another 60 seconds. The test stops when most requests of a step fail, unless
`--keep-going` is given.

## Limits that shape the result

With the default limits one account runs 2 requests at a time, and the server 8 for each API
process (24 with the default container). Larger steps mostly return 429. To measure capacity instead of limits, raise these variables in the
private `.env` for the duration of the test, recreate the API, then restore them:

| Variable | Default | Scope |
| --- | ---: | --- |
| `SECURITY_CONCURRENCY_PER_PROCESS` | 8 | Each API process |
| `SECURITY_USER_CONCURRENCY` | 2 | Each account |
| `SECURITY_ROUTING_PER_MINUTE` | 60 | Each account |
| `SECURITY_RATE_PER_MINUTE` | 180 | Each account |
| `SECURITY_IP_PER_MINUTE` | 300 | Each client address |

Add numbered accounts (`COMPASS_STRESS_USERNAME_2`, ...) instead of raising the account limits when
possible. The capacity of the API processes is in
[deployment](deployment.md#capacity-of-the-api-processes).

## Find where the time goes

The API logs one line for each plan, without any position: the total time, then the time and the
number of matrices spent on the detours and on the costs between stations.

```bash
docker compose logs --since 10m --no-log-prefix api | grep 'plan computed'
```

`scripts/bench-routing.py` measures Valhalla alone. It asks for the matrices of one long plan, first
one at a time and then several together, and takes about a minute. Run it while nobody else plans a
trip, from the [host folder](../docker_host/README.md):

```bash
docker compose exec -T api python - < scripts/bench-routing.py
```

More matrices at a time help until they reach the CPUs of the router. When a higher number is no
faster, the CPUs are the limit.
