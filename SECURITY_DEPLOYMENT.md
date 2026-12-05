# Compass public deployment

## Release gate

Start with an isolated staging host and database copy. Keep the public ingress closed until the identity provider, Android release, database permissions, scheduler, backup restore and proxy checks below have passed. The operator approves each schema, account, credential and production change. Run commands from the repository root on the target host. Preserve the currently deployed image digests, settings and graph identifier in protected operator storage before rollout.

## Compose and ingress

Use the two Compose files together. The base file requires Basic credentials by default. Operators may explicitly enable anonymous operation on an isolated development instance. Use a Compose version that accepts `!reset` and `!override`. Render quietly because the expanded YAML contains credentials.

```sh
umask 077
test -e .env.production || install -m 600 deploy/security/public.env.example .env.production
dc() { docker compose --env-file .env.production -f compose.yaml -f compose.production.yaml --profile routing "$@"; }
dc config -q
docker info --format '{{json .SecurityOptions}}'
docker network inspect proxy compass-backend --format '{{.Name}} {{range .Containers}}{{.Name}} {{end}}'
```

Populate the private file using the deployment secret manager. Configure distinct database DSNs with URL-encoded passwords, an independent high-entropy admission HMAC key shared across replicas, exact API host names (include 127.0.0.1 for the container probe), HTTPS issuer and JWKS on the same trusted origin and the provider settings needed in this deployment. Allow browser origins only if required. Set provider-side quotas and billing alerts on a production-only Google key restricted to Places API (New) and the server egress IPs. Inventory any older TomTom credentials separately.

Attach only the ingress and approved Compass services to their respective external networks. Terminate TLS at Traefik or the Pangolin ingress. If ingress and API cross hosts or another trust boundary, protect that hop with TLS or an authenticated encrypted tunnel. Configure the route for the exact public host and API container port 8000. Restrict direct connectivity to this upstream. Keep PostgreSQL, Valhalla and the daemon socket off the public listener. Configure the first trusted ingress to discard client-supplied forwarding headers and create its own. Configure downstream hops to trust only the actual immediate upstream. Leave SECURITY_TRUSTED_PROXIES empty until those peers have been verified. A shared Docker subnet with unrelated workloads is unsuitable as a trusted proxy range.

Bound ingress request bodies to the application cap (default 2 MiB), headers to 16 KiB, and slow header/body reads; keep a separate response timeout for authenticated large offline-package downloads. Disable logging of query strings, authorization, cookies, provider keys and request/response bodies in ingress, tracing and error collection. Configure a documented retention period in each log sink and restrict access to operators. Database admission metadata uses keyed identifiers and short expiry. Restrict and encrypt database, identity-provider and configuration backups, set operator-approved lifetimes and rehearse restoration into isolation. Review PostgreSQL statement, parameter and diagnostic logging for coordinate and address retention.

The scheduler has no network and uses its Unix socket for local Compose jobs. It can still control **every container and every file accessible to the daemon account**. Use a dedicated rootless daemon/account for Compass with a filesystem and network trust boundary appropriate to that privilege. Verify `COMPASS_DOCKER_SOCKET` is the socket path on that daemon's host. Recreate the scheduler after changing any individually mounted configuration file or upgrading the socket. The API has no socket mount. [Docker rootless deployment](https://docs.docker.com/engine/security/rootless/)

## Database rollout

Existing databases keep their accounts and ownership when Compose environment variables change. Inspect current ownership and privileges on a staging copy first. Use operator-controlled accounts for bootstrap/extension installation and backup. Create separate logins `compass_migrate`, `compass_runtime` and `compass_etl` with unique passwords through an interactive administration channel. Each should have NOSUPERUSER, NOCREATEDB, NOCREATEROLE, NOREPLICATION and NOBYPASSRLS and no inherited elevated memberships. Keep PostGIS installed by the DBA. Give the migration role CREATE/USAGE on the dedicated application schema and ownership of the application tables and sequences required for Alembic. Plan an explicit transfer on existing databases. Check effective PUBLIC grants in upgraded clusters, especially CREATE on schema public. Keep the restricted roles out of all database and schema owner roles.

With the staging operator's approval, after validating a backup restore and confirming the private credentials:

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

Expect two restricted logins with all listed flags false. Expect the four privileges in order to be false, false, false, true. The grants file adds permissions; audit existing grants and group memberships independently. Rerun grants after an approved migration adds necessary tables. The API and ETL do not automatically run migrations under this overlay.

## Identity provider and Android

In the staging realm configure a public Android client, authorization code flow, required PKCE S256, exact redirect and post-logout URI `org.compass.cng.oauth:/callback`. Disable password grants, implicit grant and service accounts for the Android client. Configure an audience mapper for `compass-api`, RS256 signing, issuer matching the published HTTPS realm URL, authorized party equal to the Android client ID, client scope `compass:access` and client role `compass-user` under `resource_access.compass-api.roles`. Give authorized operators the additional `compass-admin` role. Set access-token lifetime to at most five minutes by default. Enable refresh-token rotation and a bounded session lifetime. Test revocation by terminating the individual IdP session, checking refresh refusal and checking expiry of previously issued access tokens. JWT validation permits existing sessions to use already issued access tokens until expiry plus clock skew. Keep host time synchronized. Rehearse rotation of realm signing keys with an overlap covering access-token lifetime and verifier cache.

For a debug APK the application ID is `org.compass.cng.debug`. Register the exact redirect URI `org.compass.cng.debug.oauth:/callback` on the test client selected at build time. Register the same URI for post-logout redirects when testing logout. Keep debug redirects scoped to the test client. On the phone, open Compass and tap **Accedi con il browser**. Opening the protected API directly in the browser returns 401 before login. If discovery fails, open the configured issuer followed by `/.well-known/openid-configuration` on the phone and verify that it returns JSON with the exact configured issuer.

Build the client against the public **staging** HTTPS API and matching issuer, using the project Gradle properties COMPASS_API_BASE_URL, COMPASS_OIDC_ISSUER and COMPASS_OIDC_CLIENT_ID. Distribute the release through a trusted channel with the expected Android signing certificate. Test interactive login, refresh after expiry, logout/relogin, revoked refresh, Basic rejection, token absence on external requests, authorized routing, search, offline downloads and navigation recovery on a device. Distribute the compatible client before switching public ingress. Keep any required legacy Basic instance privately isolated during migration.

## Temporary OIDC check through Pangolin

From the repository root with the production `dc` function defined above, run
`dc --profile oidc-test up -d --no-deps api-test`. Set the Pangolin target to
`http://<docker-host-private-IP>:8100` and include the resource hostname in
`SECURITY_ALLOWED_HOSTS`. The test service binds all IPv4 interfaces by default.
Set `COMPASS_TEST_BIND_ADDRESS` in `.env.production` to select one host interface.
Check the mapping with `dc --profile oidc-test port api-test 8000`. After testing,
remove the test service with `dc --profile oidc-test rm -sf api-test`.

## Staging acceptance and diagnostics

Start API, router and scheduler only after the isolated database is prepared and a valid graph has been provisioned. Use a low-privilege test identity for navigation and a separate admin account. Keep the test tokens in mode-600 curl config files supplied by the operator, with an Authorization header only. Define COMPASS_TEST_ORIGIN as the approved HTTPS staging origin without a trailing slash.

```sh
dc up -d --wait --wait-timeout 180 valhalla api scheduled-updates
dc ps
dc exec -T scheduled-updates python3 /opt/compass/scheduled-update.py map-status
curl -sS -o /dev/null -w '%{http_code}\n' "$COMPASS_TEST_ORIGIN/health/live"
curl -sS -o /dev/null -w '%{http_code}\n' "$COMPASS_TEST_ORIGIN/api/v1/auth/check"
curl -sS -o /dev/null -w '%{http_code}\n' "$COMPASS_TEST_ORIGIN/openapi.json"
curl -sS --config "$COMPASS_USER_CURL_CONFIG" -o /dev/null -w '%{http_code}\n' "$COMPASS_TEST_ORIGIN/api/v1/auth/check"
curl -sS --config "$COMPASS_USER_CURL_CONFIG" -o /dev/null -w '%{http_code}\n' "$COMPASS_TEST_ORIGIN/health/ready"
curl -sS --config "$COMPASS_ADMIN_CURL_CONFIG" -o /dev/null -w '%{http_code}\n' "$COMPASS_TEST_ORIGIN/health/ready"
```

Expect a confirmed map generation and HTTP 200, 401, 404, 200, 403, 200 respectively when dependencies are healthy. Verify TLS certificate and exact host at the actual ingress. Confirm external clients cannot connect directly to 8000, 8002, 5432 or the Docker API, and no additional router exposes diagnostics. Check actual attachment, port binding and container restrictions with:

```sh
dc ps -a
docker inspect compass-api compass-db compass-valhalla compass-scheduled-updates \
  --format '{{.Name}} ports={{json .HostConfig.PortBindings}} network={{.HostConfig.NetworkMode}} readonly={{.HostConfig.ReadonlyRootfs}}'
dc logs --since 10m --tail 40 api valhalla scheduled-updates
```

Review diagnostics locally. Return status codes, health, runtime version and sanitized error categories only. In staging confirm an authorized Android client can calculate a route, find a destination and CNG candidate, retrieve an offline package and resume navigation. Verify two identities while budgets are shared across API processes; size budgets with representative navigation and offline downloads. Monitor 401/403/429/503 counts and aggregate provider usage. Exercise a full scheduled staging job and rollback of a candidate graph before switching ingress.

## Secret incident and rollback

Inventory the reported `.env.before-phase15`, historical deployments, old clones, APK build systems, CI artifacts, forks, cached diffs and backups. Determine affected providers without printing values. Where exposure is possible, replace shared Basic credentials, database credentials, Google Places and TomTom keys under operator approval, restrict scopes, disable old values, confirm provider revocation and review historical usage/billing. Record identifiers and completion dates only. Inventory signing keys, CI tokens and OIDC material separately if evidence indicates exposure.

If a credential file is confirmed in history, rotate first. Freeze pushes, coordinate fork owners and preserve a restricted recovery copy. With explicit authorization, use a separate fresh mirror and git-filter-repo sensitive-data removal to remove all historical paths of the file. Scan the rewritten branches and tags with redaction before authorizing replacement of remote refs. Review changed hashes, invalidated signatures, open PRs and branch protections; arrange GitHub cache/PR cleanup and fresh collaborator clones. Verify a fresh clone of the updated remote with `python3 scripts/security-secrets.py --history` and `.security-tools/gitleaks git --redact=100 --log-opts=--all`. Old private copies and inaccessible forks require independent treatment. [GitHub procedure and effects of history rewriting](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/removing-sensitive-data-from-a-repository)

For rollback, close public ingress first. Stop the affected API/scheduler, preserve sanitized diagnostic evidence and keep the database and graph volumes intact. Restore the approved prior image/configuration in a private network using immutable identifiers. Migration 0006 adds admission tables; leave them in place pending schema review. A database restore, downgrade or credential change requires a separate approved operation. Reopen ingress only after the selected release passes the same authentication, isolation, device and routing checks. Record image digests, migration revision, graph generation, signer fingerprint and the operator's acceptance.

## Repository-local deployment checks

On 29 November 2026 Docker Compose 5.8.0 rendered all profiles of both the development file and the merged production overlay with template values. The Compose, scheduler and private-configuration tests passed (66 tests). The resolved production services had zero host-published ports. The configuration check used the CLI without starting containers.

In an isolated local PostGIS database, the restricted migration login applied revisions 0001 through 0006 after a DBA installed PostGIS. The grants script completed. The four privileges listed above returned false, false, false, true. The ETL login imported MIMIT and OSM fixtures and normalized them; the runtime login read the two expected CNG corridor candidates and wrote admission metadata. This exercised newly provisioned roles. Existing operator databases can have different inherited privileges.

The private-config scanner returned zero findings on the current Git inputs and all 95 reachable commits. Gitleaks 8.30.1 returned zero after reviewing three current and four historical matches. The exact exceptions in `.gitleaks.toml` and `.gitleaksignore` cover two Android preference identifiers and an empty TomTom example before a concurrency setting in the documentation. Ignored local configuration, off-repository copies and provisioned secrets need a separate operator review.

CI defines read-only secret scanning, Python SAST/dependency audits, unit tests, disposable PostGIS integration and grants checks, an Android release build/JVM test job with synthetic OIDC settings, and Grype scans for the API, scheduler, PostGIS and router/build images. Require these jobs on the protected release branch and review findings for actual reachability and remediation. The local Grype database update succeeded. The release still requires completed image scan reports, Compose runtime smoke tests and evidence from the GitHub-hosted jobs.
