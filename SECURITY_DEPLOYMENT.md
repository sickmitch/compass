# Compass public deployment

## Release gate

Run from the synchronized deployment checkout. Before cutover, preserve the current image identifiers, configuration and a verified backup in protected storage. Keep public ingress closed while replacing the previous API. The FP4 login was confirmed with the debug callback; accept the signed release separately.

## Compose and ingress

Use one project, one `compose.yaml` and a private `.env` in the project root. For the existing installation back up both old private files outside the checkout, merge their values manually and set mode 0600. For a fresh install use `install -m 600 .env.example .env` only if .env does not already exist. Remove old shell aliases/functions or exported Compose options pointing to an overlay, another project name or a second env file. Run `docker compose config -q`; expanded configuration contains passwords.

Populate the private file using the deployment secret manager. Configure distinct database DSNs with URL-encoded passwords, an independent high-entropy admission HMAC key shared across replicas, exact API host names (include 127.0.0.1 for the container probe), HTTPS issuer and JWKS on the same trusted origin and the provider settings needed in this deployment. Allow browser origins only if required. Set provider-side quotas and billing alerts on a production-only Google key restricted to Places API (New) and the server egress IPs. Inventory any older TomTom credentials separately.

Attach only the ingress and approved Compass services to their respective external networks. Terminate TLS at Traefik or the Pangolin ingress. If ingress and API cross hosts or another trust boundary, protect that hop with TLS or an authenticated encrypted tunnel. Configure the route for the exact public host and API container port 8000. Restrict direct connectivity to this upstream. Keep PostgreSQL, Valhalla and the daemon socket off the public listener. Configure the first trusted ingress to discard client-supplied forwarding headers and create its own. Configure downstream hops to trust only the actual immediate upstream. Leave SECURITY_TRUSTED_PROXIES empty until those peers have been verified. A shared Docker subnet with unrelated workloads is unsuitable as a trusted proxy range.

Bound ingress request bodies to the application cap (default 2 MiB), headers to 16 KiB, and slow header/body reads; keep a separate response timeout for authenticated large offline-package downloads. Disable logging of query strings, authorization, cookies, provider keys and request/response bodies in ingress, tracing and error collection. Configure a documented retention period in each log sink and restrict access to operators. Database admission metadata uses keyed identifiers and short expiry. Restrict and encrypt database, identity-provider and configuration backups, set operator-approved lifetimes and rehearse restoration into isolation. Review PostgreSQL statement, parameter and diagnostic logging for coordinate and address retention.

The scheduler has no network and uses its Unix socket for local Compose jobs. It can still control **every container and every file accessible to the daemon account**. Use a dedicated rootless daemon/account for Compass with a filesystem and network trust boundary appropriate to that privilege. Verify `COMPASS_DOCKER_SOCKET` is the socket path on that daemon's host. Recreate the scheduler after changing any individually mounted configuration file or upgrading the socket. The API has no socket mount. [Docker rootless deployment](https://docs.docker.com/engine/security/rootless/)

## Cutover of an existing installation

1. Preserve the existing database name, owner and password, the three role DSNs, admission HMAC key, Google/provider settings, map settings and rootless socket. Keep the existing Compose project name `compass`. Copy the issuer, certs URL, audience and Android client ID from the working OIDC configuration. Set `SECURITY_ALLOWED_HOSTS` to the final API hostname and `127.0.0.1`. Retire shared Basic credentials and obsolete API_PORT overrides. Store the superseded env outside the deployment directory.
2. Build the signed Android release for the final HTTPS origin and issuer. Register the exact release callback in Keycloak. Close the old public API and test ingress routes during cutover. Stop the retired test container explicitly if it exists. Avoid removing unrelated containers.
3. On the existing production DB, already reported at revision 0006, check revision against repository head. If they differ, review the migration and backup before applying it. Schedule recreation outside active ETL/build jobs. Keep DB and router running.

```sh
cd ~/docker/compass
dc() { docker compose --env-file .env -f compose.yaml --profile routing "$@"; }
dc config -q && dc build api scheduled-updates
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

Connect the ingress connector to the existing proxy network. Route the exact final host to `http://compass-api:8000` on that network. For ingress through the Docker host, set API_BIND_ADDRESS in .env to the private host interface reachable by the connector. Recreate the API and use http://<private-host-IP>:8000 as its upstream. Preserve the final public Host header and restrict TCP 8000 to approved peers. The default 127.0.0.1 binding serves host-local clients. Remove the old host-port 8100 target. Check liveness and unauthenticated rejection before enabling general access. Complete the authenticated checks below from the ingress path. Roll back with ingress closed if they fail.

## Database provisioning

Existing databases keep their accounts and ownership when Compose environment variables change. Inspect current ownership and privileges before making changes. Use operator-controlled accounts for bootstrap/extension installation and backup. Create separate logins `compass_migrate`, `compass_runtime` and `compass_etl` with unique passwords through an interactive administration channel. Each should have NOSUPERUSER, NOCREATEDB, NOCREATEROLE, NOREPLICATION and NOBYPASSRLS and no inherited elevated memberships. Keep PostGIS installed by the DBA. Give the migration role CREATE/USAGE on the dedicated application schema and ownership of the application tables and sequences required for Alembic. Plan an explicit transfer on existing databases. Check effective PUBLIC grants in upgraded clusters, especially CREATE on schema public. Keep the restricted roles out of all database and schema owner roles.

With the database operator's approval, after validating a backup restore and confirming the private credentials:

```sh
dc build api scheduled-updates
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

## Secret incident and rollback

Inventory the reported `.env.before-phase15`, historical deployments, old clones, APK build systems, CI artifacts, forks, cached diffs and backups. Determine affected providers without printing values. Where exposure is possible, replace shared Basic credentials, database credentials, Google Places and TomTom keys under operator approval, restrict scopes, disable old values, confirm provider revocation and review historical usage/billing. Record identifiers and completion dates only. Inventory signing keys, CI tokens and OIDC material separately if evidence indicates exposure.

If a credential file is confirmed in history, rotate first. Freeze pushes, coordinate fork owners and preserve a restricted recovery copy. With explicit authorization, use a separate fresh mirror and git-filter-repo sensitive-data removal to remove all historical paths of the file. Scan the rewritten branches and tags with redaction before authorizing replacement of remote refs. Review changed hashes, invalidated signatures, open PRs and branch protections; arrange GitHub cache/PR cleanup and fresh collaborator clones. Verify a fresh clone of the updated remote with `python3 scripts/security-secrets.py --history` and `.security-tools/gitleaks git --redact=100 --log-opts=--all`. Old private copies and inaccessible forks require independent treatment. [GitHub procedure and effects of history rewriting](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/removing-sensitive-data-from-a-repository)

For rollback, close public ingress first. Stop the affected API/scheduler, preserve sanitized diagnostic evidence and keep the database and graph volumes intact. Restore the approved prior image/configuration in a private network using immutable identifiers. Migration 0006 adds admission tables; leave them in place pending schema review. A database restore, downgrade or credential change requires a separate approved operation. Reopen ingress only after the selected release passes the same authentication, isolation, device and routing checks. Record image digests, migration revision, graph generation, signer fingerprint and the operator's acceptance.

## Repository-local deployment checks

Validate all profiles with `docker compose --env-file .env.example --profile "*" config -q`. Run the repository Compose boundary tests to check the resolved authentication, service networks, mounts and published ports without starting services.

In an isolated local PostGIS database, the restricted migration login applied revisions 0001 through 0006 after a DBA installed PostGIS. The grants script completed. The four privileges listed above returned false, false, false, true. The ETL login imported MIMIT and OSM fixtures and normalized them; the runtime login read the two expected CNG corridor candidates and wrote admission metadata. This exercised newly provisioned roles. Existing operator databases can have different inherited privileges.

The private-config scanner returned zero findings on the current Git inputs and all 95 reachable commits. Gitleaks 8.30.1 returned zero after reviewing three current and four historical matches. The exact exceptions in `.gitleaks.toml` and `.gitleaksignore` cover two Android preference identifiers and an empty TomTom example before a concurrency setting in the documentation. Ignored local configuration, off-repository copies and provisioned secrets need a separate operator review.

CI defines read-only secret scanning, Python SAST/dependency audits, unit tests, disposable PostGIS integration and grants checks, an Android release build/JVM test job with synthetic OIDC settings, and Grype scans for the API, scheduler, PostGIS and router/build images. Require these jobs on the protected release branch and review findings for actual reachability and remediation. The local Grype database update succeeded. The release still requires completed image scan reports, Compose runtime smoke tests and evidence from the GitHub-hosted jobs.

### Rebuild the patched Valhalla images

From the checkout root, build both images on the Docker host before enabling routing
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
