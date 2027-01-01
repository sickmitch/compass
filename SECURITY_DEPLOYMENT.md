# Compass public deployment

## Release gate

Run from the [host folder](docker_host/README.md) of the deployed release. Before cutover, preserve the current image identifiers, configuration and a verified backup in protected storage. Keep public ingress closed while replacing the previous API. The FP4 login was confirmed with the debug callback; accept the signed release separately.

The API, migration and ETL services share the same image. Its Ubuntu 24.04 base is pinned by digest and receives distribution updates during the build. Python 3.12 runs the installed Compass package from a virtual environment. For a security refresh, use the [backend release workflow](docs/backend-release.md#prepare-and-publish), which scans both versioned images before publishing them.

On 2026-12-06 the operator confirmed Alembic head `0006` and a successful API image scan at the High threshold.

The operator subsequently confirmed the scheduler Compose version and successful image scan. The operator confirmed the PostGIS image scan and completed the logical restore rehearsal on the test server. The operator switched to the final restore volume and confirmed revision 0006, 1,551 stations, 26,495 station price rows, and recorded and actual collation versions of 2.39. Compose reported the database, API and scheduler healthy. The operator subsequently confirmed completion of the database transition and its verification.

### PostGIS image preflight

The source installation runs PostgreSQL 16 with PostGIS 3.5. Upstream moved the supported Debian variant to a different glibc version and removed some optional extensions. An existing cluster needs a logical restore rehearsal into a fresh volume before cutover. [Upstream image upgrade notes](https://github.com/postgis/docker-postgis#readme)

The local linux/amd64 candidate scans used the Grype database dated 2026-12-06. Both returned exit code 2. Counts below are package/advisory matches.

| Candidate | Image digest | Critical | High |
| --- | --- | ---: | ---: |
| `postgis/postgis:16-3.7` | `sha256:81a9ca54f7679a22e18d5098f2bd87ff9985c2a67ac71630d2a2fa1ca1bf0e68` | 21 | 195 |
| `postgis/postgis:16-3.7-alpine` | `sha256:90a5fce4614cd8ff4939fb5ea4284108f0ebfe921b8b1601d835f7c5270320c3` | 0 | 7 |

On Alpine, three High matches share a BusyBox advisory fixed in `1.37.0-r32`. The four High matches on `sqlite-libs 3.53.4-r0` have no fixed version listed. On Debian, Grype also flags the PostGIS package itself for `CVE-2026-144603` and `CVE-2026-73515`. Review the PostGIS advisories separately for source-built variants.

From the host folder with its private `.env`, collect the cluster inventory and list the extensions in the Compass database. These queries use the running container's configured owner and local socket.

```sh
docker compose exec -T db sh -ec 'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
BEGIN READ ONLY;
SHOW server_version;
SELECT datname, datlocprovider, datcollate, datctype, daticulocale, datcollversion
FROM pg_database WHERE datallowconn ORDER BY datname;
SELECT current_database(), extname, extversion FROM pg_extension ORDER BY extname;
SELECT version_num FROM alembic_version;
COMMIT;
SQL
```

The operator confirmed PostgreSQL 16.9, libc collation `en_US.utf8` version 2.31 and Alembic revision `0006`. The Compass database has PostGIS, topology and TIGER geocoder 3.5.2, plus fuzzystrmatch 1.2 and plpgsql 1.0. The destination uses the separately packaged TIGER geocoder 2025.2 alongside PostGIS 3.7.0. The Ubuntu 24.04 image uses the PostgreSQL Apt Repository and the official PostgreSQL initialization entrypoint. Local validation restored a PostgreSQL 16.9 fixture into PostgreSQL 16.16, including an application-owned TIGER data table, its geometry and its role grant. The final linux/amd64 image passed Grype at High with 0 Critical and 0 High using the 2026-12-06 database. The Python suite passed all 726 tests with a disposable PostGIS database configured.

The server rehearsal returned Alembic revision `0006`, 1,551 stations and 26,495 station price rows. The restore script verified those counts against the source and reported PostGIS and topology 3.7.0, TIGER geocoder 2025.2, fuzzystrmatch 1.2 and plpgsql 1.0.

### PostGIS rehearsal and cutover

Run in Bash from the host folder with the private `.env`, the current database running, Docker Compose, Python 3 and OpenSSL. Allow space for the retained source volume, a full second cluster with indexes, a protected backup and temporary restore writes. The restore script needs the existing database owner to read cluster roles and all databases. A rehearsal streams the logical dump over local Docker pipes and keeps its result in a new private Docker volume. It can run with the old DB online. ETL updates during the rehearsal can cause the source and restored counts to differ.

```bash
docker compose build --pull db
docker compose config --images db
bash scripts/restore-postgis.sh
```

To scan the printed image, run `python3 scripts/security-tools.py grype` and `.security-tools/grype docker:IMAGE --fail-on high` from a full repository checkout with access to the same Docker daemon. Expect scan exit zero, PostGIS and topology 3.7.0, TIGER 2025.2, and `0006|<station count>|<price count>`. The last line names the verified volume. The script compares databases and their owners, role flags, installed extension names, station and price counts, TIGER data table counts and database collation versions. A failed run leaves the printed new volume for diagnosis. Run again to get a fresh destination. Protect retained volumes as database backups.

**Maintenance window.** Keep ingress closed, take a verified protected backup and record the original image, volume and private configuration. Stop the scheduler after its current job finishes, stop the API and pause all other writers. Check for one-shot ETL or migration jobs. Keep the source DB running. Repeat the restore under this write freeze. Use only the volume printed by the successful final run.

```bash
old_db=$(docker compose ps -q db)
old_volume=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$old_db")
test -n "$old_volume" && echo "Original database volume: $old_volume"
docker image tag "$(docker inspect -f '{{.Image}}' "$old_db")" compass-postgis:before-noble
docker compose --profile routing stop scheduled-updates api
docker compose --profile '*' ps
# Once all writers are stopped:
bash scripts/restore-postgis.sh
```

Set `POSTGIS_DATA_VOLUME` in the private `.env` to the final verified volume. Confirm the effective volume and the value printed by the final restore agree before recreating `db`.

```bash
docker compose config --format json | python3 -c 'import json,sys; print(json.load(sys.stdin)["volumes"]["postgres_data"]["name"])'
docker compose up -d --no-deps --no-build --wait db
docker compose exec -T db sh -ec 'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
SELECT extname, extversion FROM pg_extension ORDER BY extname;
SELECT version_num, (SELECT count(*) FROM stations), (SELECT count(*) FROM station_prices) FROM alembic_version;
SELECT datcollversion, pg_database_collation_actual_version(oid) FROM pg_database WHERE datname=current_database();
SQL
docker compose up -d --no-deps --wait api
docker compose --profile jobs run --rm --no-deps -T migrate alembic current
docker compose exec -T api python -c 'import httpx; r=httpx.get("http://127.0.0.1:8000/health/ready", timeout=30); print(r.status_code, r.text); r.raise_for_status()'
```

Confirm database readiness and role access before allowing application traffic. Recreate the scheduler to pick up the updated mounted configuration and reopen ingress once accepted.

```bash
docker compose --profile routing up -d --no-deps --force-recreate --wait scheduled-updates
```

**Rollback before accepting writes.** Stop the API and scheduler, restore the original private configuration, and use the recorded original volume and image. The following command expects `old_volume` to contain the recorded volume name. Keep the restored volume for diagnosis. After writes resume on the new cluster, reconcile them before reverting.

```bash
: "${old_volume:?Set the recorded original volume name}"
POSTGIS_DATA_VOLUME="$old_volume" docker compose --env-file backend-version.env --env-file .env -f compose.services.yaml -f - up -d --no-deps --no-build --pull never --wait db <<'YAML'
services:
  db:
    image: compass-postgis:before-noble
YAML
```

Restore the previous deployment revision before subsequent routine Compose operations on the old volume. For failures return the first restore or scan error, `docker compose ps db`, and the relevant sanitized lines from `docker compose logs --tail 40 db`. Keep role dumps and credentials private.

## Compose and ingress

Use one project with the `compose.yaml` entry point, its included `compose.services.yaml` and a private `.env`, all in the [host folder](docker_host/README.md). For the existing installation back up both old private files outside the checkout, merge their values manually and set mode 0600. For a fresh install use `install -m 600 .env.example .env` only if .env does not already exist. Remove old shell aliases/functions or exported Compose options pointing to an overlay, another project name or a second env file. Run `docker compose config -q`; expanded configuration contains passwords.

Populate the private file using the deployment secret manager. Configure distinct database DSNs with URL-encoded passwords, an independent high-entropy admission HMAC key and Valkey password shared across replicas, exact API host names (include 127.0.0.1 for the container probe), HTTPS issuer and JWKS on the same trusted origin and the provider settings needed in this deployment. Allow browser origins only if required. Set provider-side quotas and billing alerts on a production-only Google key restricted to Places API (New) and the server egress IPs. Inventory any older TomTom credentials separately.

Attach only the ingress and approved Compass services to their respective external networks. Terminate TLS at Traefik or the Pangolin ingress. If ingress and API cross hosts or another trust boundary, protect that hop with TLS or an authenticated encrypted tunnel. Configure the route for the exact public host and API container port 8000. Restrict direct connectivity to this upstream. Keep PostgreSQL, Valhalla and the daemon socket off the public listener. Configure the first trusted ingress to discard client-supplied forwarding headers and create its own. Configure downstream hops to trust only the actual immediate upstream. Leave SECURITY_TRUSTED_PROXIES empty until those peers have been verified. A shared Docker subnet with unrelated workloads is unsuitable as a trusted proxy range.

Bound ingress request bodies to the application cap (default 2 MiB), headers to 16 KiB, and slow header/body reads; keep a separate response timeout for authenticated large offline-package downloads. Disable logging of query strings, authorization, cookies, provider keys and request/response bodies in ingress, tracing and error collection. Configure a documented retention period in each log sink and restrict access to operators. Database admission metadata uses keyed identifiers and short expiry. Restrict and encrypt database, identity-provider and configuration backups, set operator-approved lifetimes and rehearse restoration into isolation. Review PostgreSQL statement, parameter and diagnostic logging for coordinate and address retention.

The scheduler image uses Ubuntu 24.04 with Python and the Europe/Rome timezone data. It uses a digest-pinned Docker client and builds the versioned Compose plugin from checksum-verified source with a pinned Go toolchain. The operator builds or pulls the job images before scheduled execution.

The [Compose watchdog](docs/watchdog.md) uses the same scheduler image and
daemon socket, plus an isolated bridge for outbound Telegram HTTPS. Treat both
as daemon clients and use a dedicated rootless deployment account. Enter
watchdog maintenance before restore, rollback or planned service stops.

The scheduler has no network and uses its Unix socket for local Compose jobs. It can still control **every container and every file accessible to the daemon account**. Use a dedicated rootless daemon/account for Compass with a filesystem and network trust boundary appropriate to that privilege. Verify `COMPASS_DOCKER_SOCKET` is the socket path on that daemon's host. Recreate the scheduler after changing any individually mounted configuration file or upgrading the socket. The API has no socket mount. [Docker rootless deployment](https://docs.docker.com/engine/security/rootless/)

## Cutover of an existing installation

1. Preserve the existing database name, owner and password, the three role DSNs, admission HMAC key, Google/provider settings, map settings and rootless socket. Keep the existing Compose project name `compass`. Copy the issuer, certs URL, audience and Android client ID from the working OIDC configuration. Set `SECURITY_ALLOWED_HOSTS` to the final API hostname and `127.0.0.1`. Retire shared Basic credentials and obsolete API_PORT overrides. Store the superseded env outside the deployment directory.
2. Build the signed Android release for the final HTTPS origin and issuer. Register the exact release callback in Keycloak. Close the old public API and test ingress routes during cutover. Stop the retired test container explicitly if it exists. Avoid removing unrelated containers.
3. On the existing production DB, already reported at revision 0006, check revision against repository head. If they differ, review the migration and backup before applying it. Schedule recreation outside active ETL/build jobs. Keep DB and router running.

```sh
cd ~/docker/docker_host
dc() { docker compose --env-file .env -f compose.yaml --profile routing "$@"; }
dc config -q && dc pull api scheduled-updates
dc --profile jobs run --rm --no-deps migrate alembic heads
dc --profile jobs run --rm --no-deps migrate alembic current
# After confirming revisions match and ingress is closed:
if docker container inspect compass-api-oidc-test >/dev/null 2>&1; then
  docker stop compass-api-oidc-test && docker rm compass-api-oidc-test
fi
dc up -d --no-deps --force-recreate --wait --wait-timeout 180 api scheduled-updates
dc ps
```

The targeted cutover assumes healthy running DB and Valhalla containers. If they still run the old base configuration, confirm their current named volumes and backup, then during the maintenance window apply the full long-running stack with `dc up -d --wait --wait-timeout 180`. Check the effective limits, mounts and service health. Keep one-shot jobs in their profiles.

Connect the ingress connector to the existing proxy network. Route the exact final host to `http://compass-api:8000` on that network: this is the balancer, the only Compass container there. List the ingress address in SECURITY_TRUSTED_PROXIES; the API trusts the balancer by itself. Other hosts connect only through `compass-gateway`, on a [private encrypted link](docs/scaling.md#private-link). For ingress through the Docker host, set API_BIND_ADDRESS in .env to the private host interface reachable by the connector. Recreate the API and use http://<private-host-IP>:8000 as its upstream. Preserve the final public Host header and restrict TCP 8000 to approved peers. The default 127.0.0.1 binding serves host-local clients. Remove the old host-port 8100 target. Check liveness and unauthenticated rejection before enabling general access. Complete the authenticated checks below from the ingress path. Roll back with ingress closed if they fail.

## Database provisioning

Existing databases keep their accounts and ownership when Compose environment variables change. Inspect current ownership and privileges before making changes. Use operator-controlled accounts for bootstrap/extension installation and backup. Create separate logins `compass_migrate`, `compass_runtime` and `compass_etl` with unique passwords through an interactive administration channel. Each should have NOSUPERUSER, NOCREATEDB, NOCREATEROLE, NOREPLICATION and NOBYPASSRLS and no inherited elevated memberships. Keep PostGIS installed by the DBA. Give the migration role CREATE/USAGE on the dedicated application schema and ownership of the application tables and sequences required for Alembic. Plan an explicit transfer on existing databases. Check effective PUBLIC grants in upgraded clusters, especially CREATE on schema public. Keep the restricted roles out of all database and schema owner roles.

With the database operator's approval, after validating a backup restore and confirming the private credentials:

```sh
dc pull api scheduled-updates
dc up -d db
dc run --rm --no-deps migrate
dc exec -T db sh -c 'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < deploy/security/database-grants.sql
dc exec -T db sh -c 'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
SELECT rolname, rolsuper, rolcreaterole, rolcreatedb, rolbypassrls
FROM pg_roles WHERE rolname IN ('compass_runtime','compass_etl');
SELECT has_schema_privilege('compass_runtime', 'public', 'CREATE') AS can_create,
       has_table_privilege('compass_runtime', 'stations', 'UPDATE') AS can_modify_inventory,
       has_table_privilege('compass_etl', 'security_budgets', 'UPDATE') AS can_change_budgets,
       has_table_privilege('compass_runtime', 'security_budgets', 'UPDATE') AS can_admit;
SQL
```

Expect two restricted logins with all listed flags false. Expect the four privileges in order to be false, false, false, true. The grants file adds permissions; audit existing grants and group memberships independently. Rerun grants after an approved migration adds necessary tables. The API and ETL do not automatically run migrations at startup.

## Identity provider and Android

In the deployment realm configure a public Android client, authorization code flow, required PKCE S256, exact redirect and post-logout URI `org.compass.cng.oauth:/callback`. Disable password grants, implicit grant and service accounts for the Android client. Configure an audience mapper for `compass-api`, RS256 signing, issuer matching the published HTTPS realm URL, authorized party equal to the Android client ID, client scope `compass:access` and client role `compass-user` under `resource_access.compass-api.roles`. Give authorized operators the additional `compass-admin` role. Set access-token lifetime to at most five minutes by default. Enable refresh-token rotation and a bounded session lifetime. Test revocation by terminating the individual IdP session, checking refresh refusal and checking expiry of previously issued access tokens. JWT validation permits existing sessions to use already issued access tokens until expiry plus clock skew. Keep host time synchronized. Rehearse rotation of realm signing keys with an overlap covering access-token lifetime and verifier cache.

Android requests `offline_access` at the next interactive login when discovery advertises it. Assign this optional client scope and the corresponding realm role to eligible mobile users before rolling out the APK. For deployments restricted to online sessions, build with `-PCOMPASS_OIDC_OFFLINE_ACCESS=false`. If the realm rejects the optional scope, the app retries authorization once with the online scopes. Existing encrypted sessions retain their original grant. Updating in place with the same package and signing identity preserves the Keystore key and preferences.

Keep the five-minute access token within `OIDC_TOKEN_MAX_LIFETIME_SECONDS`. Review SSO Session Idle/Max and any client overrides for online sessions. Set Offline Session Idle to cover the permitted interval between app uses, enable Offline Session Max Limited and set a finite Offline Session Max according to your access policy. Enable Revoke Refresh Token. Android serializes rotation and saves the replacement before sending the API request. Offline grants survive browser SSO logout. Use the user's client consent in Keycloak to revoke an offline grant. If mobile logout reports a revocation failure, remove that consent manually. See the [Keycloak session administration guide](https://www.keycloak.org/docs/latest/server_admin/#_offline-access).

On a test handset, sign in, search for an address, select it, then repeat after the access-token lifetime. From a workstation with ADB run `adb shell am force-stop org.compass.cng`, reopen Compass and repeat. Test an in-place signed update using `adb install -r "$APK"`. Next revoke the test user's offline consent, wait for the access token to expire, and repeat the search. Expect one new sign-in. Test explicit logout and check the client's offline sessions in Keycloak. For failures, from the Compose directory run `docker compose ps api`. Return only the HTTP status and Compass error code for the suggest/resolve request. HTTP 403 indicates an authorization policy denial, 429 a quota, and 502/503 can identify provider or admission problems through the error code. Verify the server-side Google Places key, Places API (New) access, billing and quota if the provider fails.

Build a release APK with Gradle properties COMPASS_API_BASE_URL, COMPASS_OIDC_ISSUER and COMPASS_OIDC_CLIENT_ID matching the final deployment. Sign it using the established production identity. The release package ID differs from the debug APK tested on the FP4 and requires its own login. After acceptance remove the debug redirect from the production client. Verify login, refresh, logout, routing, destination search and an offline download through the final origin.

## Acceptance and diagnostics

Start API, router and scheduler only after the database is prepared and a valid graph has been provisioned. Use a low-privilege test identity for navigation and a separate admin account. Keep the test tokens in mode-600 curl config files supplied by the operator, with an Authorization header only. Define COMPASS_API_ORIGIN as the final HTTPS API origin without a trailing slash.

```sh
dc ps
dc exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-status
curl -sS -o /dev/null -w '%{http_code}\n' "$COMPASS_API_ORIGIN/health/live"
curl -sS -o /dev/null -w '%{http_code}\n' "$COMPASS_API_ORIGIN/api/v1/auth/check"
curl -sS -o /dev/null -w '%{http_code}\n' "$COMPASS_API_ORIGIN/openapi.json"
curl -sS --config "$COMPASS_USER_CURL_CONFIG" -o /dev/null -w '%{http_code}\n' "$COMPASS_API_ORIGIN/api/v1/auth/check"
curl -sS --config "$COMPASS_USER_CURL_CONFIG" -o /dev/null -w '%{http_code}\n' "$COMPASS_API_ORIGIN/health/ready"
curl -sS --config "$COMPASS_ADMIN_CURL_CONFIG" -o /dev/null -w '%{http_code}\n' "$COMPASS_API_ORIGIN/health/ready"
```

Expect a confirmed map generation and HTTP 200, 401, 404, 200, 403, 200 respectively when dependencies are healthy. Verify TLS certificate and exact host at the actual ingress. Confirm external clients cannot connect directly to 8000, 8002, 5432 or the Docker API, and no additional router exposes diagnostics. Check actual attachment, port binding and container restrictions with:

```sh
dc ps -a
docker inspect compass-api compass-db compass-valhalla compass-scheduled-updates \
  --format '{{.Name}} ports={{json .HostConfig.PortBindings}} network={{.HostConfig.NetworkMode}} readonly={{.HostConfig.ReadonlyRootfs}}'
dc logs --since 10m --tail 40 api valhalla scheduled-updates
```

Review diagnostics locally. Return status codes, health, runtime version and sanitized error categories only. Confirm an authorized Android client can calculate a route, find a destination and CNG candidate, retrieve an offline package and resume navigation. Verify two identities while budgets are shared across API processes; size budgets with representative navigation and offline downloads. Monitor 401/403/429/503 counts and aggregate provider usage. Verify the next scheduled job and retain the previous graph for rollback.

### Staging checks before public exposure

Keep ingress closed pending sign-off. Compare the deployed routes with the
[API contract](docs/openapi.json) and verify this access matrix.

The following paths come from the routers registered by `src/compass/api/main.py`. Paths below use the prefix `/api/v1` unless they begin with `/health`. No WebSocket handler is registered.

| Production access | Method | Resources and downstream work |
| --- | --- | --- |
| Public | GET | `/health/live`, static process metadata |
| Account | GET | `/auth/check`, `/data-freshness` (database) |
| Account | POST | `/routes`, `/routes/with-intermediate-stop`, `/routes/with-intermediate-stops`, `/routes/with-cng-stop`, `/routes/with-cng-itinerary` (routing, some also use PostGIS) |
| Account | POST | `/cng/corridor-candidates`, `/cng/detour-candidates`, `/cng/ranked-candidates`, `/cng/predictive-candidates` (spatial pruning, routing, matrices, ranking) |
| Account | GET | `/cng/stations/{mimit_station_id}` (shared station inventory) |
| Account | POST | `/destinations/suggest`, `/destinations/resolve`, `/destinations/locate`, `/places/search-along-route`, `/places/search-along-route/resolve` (search sessions, billable provider calls, route evaluations) |
| Account | GET | `/places/search` (configured geocoder), `/offline-routing/packages`, `/offline-routing/packages/{filename}` (manifest and large files) |
| Account | GET | `/enforcement`, `/enforcement/association`, `/enforcement/map-package` (shared road-control inventory) |
| Account | POST | `/enforcement/road-context`, `/enforcement/approach` (GPS trace, Valhalla and PostGIS) |
| Admin with account entitlement | GET | `/health/ready`, `/destinations/metrics`, `/places/search-along-route/metrics` |
| Disabled in production | GET | `/docs`, `/redoc`, `/openapi.json`, `/docs/oauth2-redirect` |

* PostgreSQL stores public station, price, ingestion, reconciliation and enforcement data. A table stores the daily provider budget; per-minute counts, HMAC-derived identity/IP keys and lease IDs live in Valkey with expiry. Production search and route handlers reviewed do not write user GPS history to application business tables. Search sessions retain transient queries, results and selection references in Valkey until they expire. Valkey never writes to disk, requires a password and is reachable only on the internal network. Conditional logging at Valhalla, PostgreSQL, ingress, identity and provider boundaries must be inspected on staging.
* Search session content is worker-local. Keep a single API worker or enforce affinity across the whole suggest/resolve exchange. Admission is shared regardless of affinity. Cancellation and pressure tests with the actual Valhalla/PostGIS graph are a staging gate. Budgets bound calls, not the invoice; configure upstream project quotas as well.
* Favorites, vehicle settings, parking and last trip are device-local. Shared devices need separate Android profiles if users require local confidentiality. Package files and the public station inventory are common resources. Subscription entitlement is the operator-managed API client role. Refresh revocation and logout at the IdP can leave an already issued access token valid until its configured expiry and skew.
* Infrastructure secrets provided to an individual service can be read by administrators of that daemon. Image tags alone cannot identify a reviewed production image. Record exact release digests and scan them before opening ingress. Billing, provider licensing and commercial terms require separate review.
* Protect logs and backups with explicit access and expiry policies. No cleanup or migration of operator data has been run in this work. Readiness must be checked using an administrative identity, including after a graph switch.

Exercise cancellation, per-account and IP pressure, lease expiry and recovery across workers.
Verify one account cannot resolve another's place references. Check body and range limits,
timeouts, provider quota errors, sanitized responses and logs, TLS and redirect rejection.
Review parameter binding, fixed job arguments and archive path containment after changes.
Confirm the scheduler socket stays isolated and all service images pass the configured scans.

Inspect the merged production manifest for disabled cleartext and backup, protected jobs,
private update FileProvider and the intended browser callback. Test browser interruption,
process recreation, rotation, revocation, logout and compatible signed upgrades with saved
profiles and navigation. Verify requests cannot cross origins or switch accounts in flight.
Check historical migration test passwords for reuse even if secret scans pass.

## Secret incident and rollback

Inventory the reported `.env.before-phase15`, historical deployments, old clones, APK build systems, CI artifacts, forks, cached diffs and backups. Determine affected providers without printing values. Where exposure is possible, replace shared Basic credentials, database credentials, Google Places and TomTom keys under operator approval, restrict scopes, disable old values, confirm provider revocation and review historical usage/billing. Record identifiers and completion dates only. Inventory signing keys, CI tokens and OIDC material separately if evidence indicates exposure.

If a credential file is confirmed in history, rotate first. Freeze pushes, coordinate fork owners and preserve a restricted recovery copy. With explicit authorization, use a separate fresh mirror and git-filter-repo sensitive-data removal to remove all historical paths of the file. Scan the rewritten branches and tags with redaction before authorizing replacement of remote refs. Review changed hashes, invalidated signatures, open PRs and branch protections; arrange GitHub cache/PR cleanup and fresh collaborator clones. Verify a fresh clone of the updated remote with `python3 scripts/security-secrets.py --history` and `.security-tools/gitleaks git --redact=100 --log-opts=--all`. Old private copies and inaccessible forks require independent treatment. [GitHub procedure and effects of history rewriting](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/removing-sensitive-data-from-a-repository)

For rollback, close public ingress first. Stop the affected API/scheduler, preserve sanitized diagnostic evidence and keep the database and graph volumes intact. Restore the approved prior image/configuration in a private network using immutable identifiers. Migration 0006 adds admission tables; leave them in place pending schema review. A database restore, downgrade or credential change requires a separate approved operation. Reopen ingress only after the selected release passes the same authentication, isolation, device and routing checks. Record image digests, migration revision, graph generation, signer fingerprint and the operator's acceptance.

## Repository-local deployment checks

From the repository root, validate all profiles with `docker compose --env-file docker_host/.env.example --profile "*" config -q`. Run the repository Compose boundary tests to check the resolved authentication, service networks, mounts and published ports without starting services.

In an isolated local PostGIS database, the restricted migration login applied revisions 0001 through 0006 after a DBA installed PostGIS. The grants script completed. The four privileges listed above returned false, false, false, true. The ETL login imported MIMIT and OSM fixtures and normalized them; the runtime login read the two expected CNG corridor candidates and wrote admission metadata. This exercised newly provisioned roles. Existing operator databases can have different inherited privileges.

The private-config scanner returned zero findings on the current Git inputs and all 95 reachable commits. Gitleaks 8.30.1 returned zero after reviewing three current and four historical matches. The exact exceptions in `.gitleaks.toml` and `.gitleaksignore` cover two Android preference identifiers and an empty TomTom example before a concurrency setting in the documentation. Ignored local configuration, off-repository copies and provisioned secrets need a separate operator review.

CI defines read-only secret scanning, Python SAST/dependency audits, unit tests, disposable PostGIS integration and grants checks, an Android release build/JVM test job with synthetic OIDC settings, and Grype scans for the API, scheduler, PostGIS and router/build images. Require these jobs on the protected release branch and review findings for actual reachability and remediation. The local Grype database update succeeded. The release still requires completed image scan reports, Compose runtime smoke tests and evidence from the GitHub-hosted jobs.

### Rebuild the patched Valhalla images

From the host folder, build both images on the Docker host before enabling routing
or scheduled offline builds. The server and offline builder retain their respective
upstream engine versions. The build applies Ubuntu package updates and checks the
Brotli security revision. Use a fresh build to pick up later package updates.

```bash
docker compose --env-file .env --profile '*' build --pull --no-cache valhalla offline-assets
```

For a pre-deployment check, substitute `.env.example`. The build does not start
services or write routing volumes. To apply an accepted build to the running server
during maintenance, run `docker compose --env-file .env --profile routing up -d --wait valhalla`
and check `docker compose --profile routing ps valhalla`. New offline jobs use the
rebuilt worker image on their next run.
