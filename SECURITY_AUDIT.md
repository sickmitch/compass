# Compass public exposure review

**Release decision: hold public ingress.** This review covers the working tree on `security/public-exposure-hardening`, based on `0a457c9`. Staging sign-off requires the operator's proxy, identity provider, signed Android client, role grants, graph and backup-restore evidence. Use [the deployment runbook](SECURITY_DEPLOYMENT.md) for setup, acceptance and rollback.

## Trust boundaries and route inventory

The reverse proxy connects to the API. The API calls PostgreSQL/PostGIS, Valhalla, configured search providers and the configured identity-provider key service. The Android client receives routing and search data and can use its locally stored routes, favorites and graphs offline. The scheduler controls jobs through the Docker daemon. Host database credentials, IdP administration, package signing and provider billing belong to separate operator trust domains.

The following paths come from the routers registered by `src/compass/api/main.py`. Paths below use the prefix `/api/v1` unless they begin with `/health`. No WebSocket handler is registered.

| Production access | Method | Resources and downstream work |
| --- | --- | --- |
| Public | GET | `/health/live`, static process metadata |
| Account | GET | `/auth/check`, `/data-freshness` (database) |
| Account | POST | `/routes`, `/routes/with-intermediate-stop`, `/routes/with-intermediate-stops`, `/routes/with-cng-stop`, `/routes/with-cng-itinerary` (routing, some also use PostGIS) |
| Account | POST | `/cng/corridor-candidates`, `/cng/detour-candidates`, `/cng/ranked-candidates`, `/cng/predictive-candidates` (spatial pruning, routing, matrices, ranking) |
| Account | GET | `/cng/stations/{mimit_station_id}` (shared station inventory) |
| Account | POST | `/destinations/suggest`, `/destinations/resolve`, `/places/search-along-route`, `/places/search-along-route/resolve` (search sessions, billable provider calls, route evaluations) |
| Account | GET | `/places/search` (configured geocoder), `/offline-routing/packages`, `/offline-routing/packages/{filename}` (manifest and large files) |
| Account | GET | `/enforcement`, `/enforcement/association`, `/enforcement/map-package` (shared road-control inventory) |
| Account | POST | `/enforcement/road-context`, `/enforcement/approach` (GPS trace, Valhalla and PostGIS) |
| Admin with account entitlement | GET | `/health/ready`, `/destinations/metrics`, `/places/search-along-route/metrics` |
| Disabled in production | GET | `/docs`, `/redoc`, `/openapi.json`, `/docs/oauth2-redirect` |

The standalone traffic code, TomTom adapters and traffic health router remain in this checkout; the Compass API does not register the traffic router and Compose does not run a traffic updater. Destination configuration rejects enabling TomTom search. Google Places New, optional Nominatim and the Google corroboration path have configured base URLs. Google key restrictions, regional terms and actual provider billing settings are external checks.

## Findings and evidence

Line numbers identify representative code in this change. Severity describes the impact under the stated prerequisite, not evidence that a deployed service has been compromised.

| File and location | Evidence / severity | Prerequisite and impact | Correction or release gate |
| --- | --- | --- | --- |
| `compose.yaml` API environment and ports; `src/compass/api/auth.py:51` | Confirmed original defaults, **high** | Exposing development Compose could permit anonymous requests or share one credential and quota across customers | Loopback binding and authenticated Compose default. Public overlay mandates OIDC, account scope/role and production setting validation |
| `src/compass/security/oidc.py:51`; `api/auth.py`, `require_admin_user` | Missing account identity in original Basic flow, **high** | Any holder of the shared secret could consume account resources; separate revocation unavailable | Verify RS256, trusted issuer keys, kid, issuer, audience, authorized client, access-token type, temporal claims and bounded lifetime. Partition session ownership by issuer and subject; admin and user roles must differ |
| `src/compass/search/destination_service.py:107`; `search/along_route.py:331` | Conditional ownership risk, **high** under shared Basic | Another client with the same identity and selection references could act as the same owner | Existing tuple keys now receive individual OIDC identities. Regression tests resolve a selection under another account for both search paths |
| `src/compass/security/middleware.py:56`, `security/limits.py:40`, `migrations/versions/0006_security_admission.py` | Confirmed lack of shared admission across operations, **high** | Parallel requests and provider fan-out consume CPU, database capacity and paid calls | Shared PostgreSQL windows and expiring leases, IP/account/global budgets, dedicated downloads and per-call Google budgets. Overload returns 429; unavailable admission storage closes access. The private loopback liveness probe is independent of storage |
| `src/compass/api/routes.py:217`, `api/stations.py:136`, `api/contracts.py`, `api/offline_assets.py:117` | Oversized work and file downloads, **high** conditional on public access | Unbounded ingress consumes memory and large downloads occupy transfer slots | Bound body before JSON, bound header length, finite coordinates, schema caps, request deadlines and download slots. Package identifiers must match the area/date grammar and published inventory |
| `src/compass/config.py:233`, `src/compass/api/main.py` | Conditional credential disclosure / diagnostic exposure, **high** | Incorrect upstream URL, verbose errors or public diagnostics disclose provider material or internal state | Bind production Google URL to official HTTPS endpoint. Redact authentication material and suppress HTTP transport access logs. Log validation counts and route templates. Restrict diagnostics |
| `tests/test_migrations.py:8`; `.gitignore`, `.dockerignore` | Confirmed password-shaped literal in test history, **high if reused** | Someone with access to a clone can read historical values | Replaced with synthetic percent-escaping fixture. Operator must establish reuse/rotation status before exposure. See separate secret review below |
| `compose.yaml`, scheduler socket mount; `scripts/scheduled-update.py:27` | Confirmed daemon-control privilege, **high** | A compromised scheduler can act with the Docker daemon user's authority, including through sibling jobs | Restricted mounts, offline control plane and separate production Compose inputs. Require a dedicated rootless daemon/account with tightly scoped host access. A shared daemon with unrelated workloads is a deployment blocker |
| `deploy/security/database-grants.sql`, `src/compass/db.py` | Conditional broad database privileges, **high** | Shared owner DSN gives a compromised API control of business data | Separate runtime, ETL and migration DSNs. Runtime reads business data and writes admission metadata. Operator must inspect actual memberships, ownership and effective grants |
| `src/compass/candidates/repository.py:37`; `scripts/scheduled-update.py:27`; `src/compass/api/offline_assets.py:117` | Defensive review of SQL, process and filesystem boundaries | Query coordinates, IDs and filenames are client controlled | Candidate values use SQL parameters, including a string-typed expanding parameter for empty and populated exclusion lists. Scheduler uses argument vectors and has no public HTTP command route. Downloads check filenames, publication metadata and symlinks. Only the trusted publisher may write the asset directory |
| `android/app/src/main/AndroidManifest.xml`, `auth/OidcSession.kt`, `update/ClientUpdateViewModel.kt:145` | Device credential/update trust, **high** if public rollout uses development identity or signer | A client with a shared credential or incorrect origin binding undermines individual access | Public-client browser login with PKCE and Keystore-backed storage. Validate API origin. APK installer path checks package, signer set and increasing versions. Device-level verification and signing custody are mandatory |
| `pyproject.toml`, `.github/workflows/security.yml` | Confirmed dependency findings in original environment | Affected Starlette serves offline ZIP ranges; development pytest runs on shared machines | Updated FastAPI, Starlette and pytest and re-ran dependency audit. CI adds pinned-action SHA references, read-only repository permissions and scanning |

### Data and residual risks

* PostgreSQL stores public station, price, ingestion, reconciliation and enforcement data. New tables store HMAC-derived identity/IP keys, counts and lease IDs with expiry; expired records are reclaimed during admission. Production search and route handlers reviewed do not write user GPS history to application business tables. Search sessions retain transient queries, results and selection references in process until expiry/collection. Conditional logging at Valhalla, PostgreSQL, ingress, identity and provider boundaries must be inspected on staging.
* Search session content is worker-local. Keep a single API worker or enforce affinity across the whole suggest/resolve exchange. Admission is shared regardless of affinity. Cancellation and pressure tests with the actual Valhalla/PostGIS graph are a staging gate. Budgets bound calls, not the invoice; configure upstream project quotas as well.
* Favorites, vehicle settings, parking and last trip are device-local. Shared devices need separate Android profiles if users require local confidentiality. Package files and the public station inventory are common resources. Subscription entitlement is the operator-managed API client role. Refresh revocation and logout at the IdP can leave an already issued access token valid until its configured expiry and skew.
* Infrastructure secrets provided to an individual service can be read by administrators of that daemon. Image tags alone cannot identify a reviewed production image. Record exact release digests and scan them before opening ingress. Billing, provider licensing and commercial terms require separate review.
* Protect logs and backups with explicit access and expiry policies. No cleanup or migration of operator data has been run in this work. Readiness must be checked using an administrative identity, including after a graph switch.

### Secret review

The tracked-file and reachable-history environment scan returned zero findings across 95 reachable commits. The specifically reported `.env.before-phase15` was absent from these refs. This result does not cover remote forks, dangling objects, private backups, past build artifacts or another repository history. Signature-based scans also report preference-key names and an environment-documentation example; a scanner does not detect every password. The migration fixture was identified separately by source review. Treat database credentials as potentially compromised until the operator checks reuse. Verify the reported old environment file against Basic, PostgreSQL, Google Places and TomTom credential inventories using identifiers only. Record revocation and replacement-key restrictions in the operator's private incident record. The runbook covers clone/fork cleanup and verification.

### Android client validation

The merged release manifest disables cleartext transport and Android backup. AppAuth's browser callback is exported so the browser can return to the app. The authorization management activity and update FileProvider are private. The offline update job and AndroidX profile receiver require platform permissions. The debug manifest permits HTTP for development. Kotlin source inspection found no custom trust-all certificate verifier or embedded server API key in the main source set.

For OIDC, the client requests `openid compass:access`, checks issuer discovery and endpoint origin, and requires the S256 code challenge. A private encrypted AuthState persists access and refresh tokens. The OkHttp interceptor checks the request origin, API path and expected account. Release packaging requires explicit HTTPS API and issuer settings plus a public client ID. Invoking `:app:validatePublicAuthentication` without those properties failed with the expected missing-configuration diagnostic.

Regression tests exercise API origin and path boundaries, binding a request to its originating account, and the non-administrative availability probe. API JSON reads have a 16 MiB default cap and smaller caps for the session probe and enforcement data. Offline archives use a separate streaming client. Device and staging acceptance still need to exercise browser sign-in, process recreation during sign-in, refresh-token rotation, revoked sessions, logout, TLS and APK upgrade continuity. The production release needs the operator's signing key and trusted distribution channel. The existing updater rejects a package-name or signer mismatch.

On 2026-12-02, the repository Gradle wrapper, JDK 17 and local Android SDK built both APK variants offline. `:app:testDebugUnitTest :app:assembleDebug -x publishDebugCompassApk` passed 405 tests in 49 suites, with zero failures, errors or skips. This includes the previously failing OIDC readiness test: a connection carrying an OIDC subject now decodes the account check response and requests the non-administrative endpoint. The Android SDK's `apksigner verify` accepted the debug APK.

`:app:assembleRelease -x publishReleaseCompassApk` passed, including `:app:lintVitalRelease`, with synthetic Gradle properties `COMPASS_API_BASE_URL=https://api.example.test/`, `COMPASS_OIDC_ISSUER=https://id.example.test/realms/compass` and `COMPASS_OIDC_CLIENT_ID=compass-android`. Gradle produced an unsigned release APK under the ignored build directory. The negative build checks also rejected an absent OIDC configuration and an HTTP API origin. Publication, device tests and end-to-end IdP tests remain operator acceptance steps.

## Local verification and operator acceptance

The final Python run passed all 724 tests with 22 warnings and zero skips in 27.54 seconds. It used a disposable PostgreSQL 16.9 / PostGIS 3.5.2 database and the pyvalhalla 3.9.0 native binding. It caught an untyped empty exclusion list in the candidate query during this iteration. Specifying the string parameter type restored the corridor, detour and ranking results. The cluster was shut down after the tests. The debug JVM suite passed all 405 Android tests. The OpenAPI artifact matched the application schema.

* Bandit found no medium or high findings after reviewing the loopback probes, filesystem output and parameterized SQL. The configured scan covers Python source, scripts and tools. The resolved Python environment passed pip-audit and pip check. These results cover the versions available at the time of the check.
* The production Compose merge passed configuration checks with synthetic settings. Grants were exercised on newly provisioned test roles. Production HTTP tests used signed fixture tokens, a mock trusted key server, and fixture routing/search providers. The offline Valhalla 3.9.0 constructor check used the native binding. The Android test and build results are recorded above.
* Removed the 26 previously approved obsolete cases (historical traffic-only behavior and the Milan-string assertion). Nominal routing and the surviving adapter tests remain. Two PostGIS fixtures now provide a distinct cost for the direct baseline column of the routing matrix. The staging guardrails and credential rotation checklist are in [SECURITY_DEPLOYMENT.md](SECURITY_DEPLOYMENT.md).
* Image scanning remains a release gate. The Grype vulnerability database was obtained locally but no complete final-image scan result was available. Review every high/critical finding against the pinned image and actual reachable service, and verify images built by the release pipeline. No live proxy, Keycloak, provider account or device acceptance was performed.

### Files in this iteration

Paths below include updated and newly added files. The removed file was `tests/test_traffic_alert_only.py`.

- `.dockerignore`
- `.env.example`
- `.github/workflows/security.yml`
- `.gitignore`
- `.gitleaks.toml`
- `.gitleaksignore`
- `.pre-commit-config.yaml`
- `README.md`
- `SECURITY_AUDIT.md`
- `SECURITY_DEPLOYMENT.md`
- `android/app/build.gradle.kts`
- `android/app/src/main/AndroidManifest.xml`
- `android/app/src/main/java/org/compass/cng/auth/OidcConnectionContent.kt`
- `android/app/src/main/java/org/compass/cng/auth/OidcSession.kt`
- `android/app/src/main/java/org/compass/cng/data/api/CompassApiClient.kt`
- `android/app/src/main/java/org/compass/cng/di/AppContainer.kt`
- `android/app/src/main/java/org/compass/cng/domain/server/ServerConnection.kt`
- `android/app/src/main/java/org/compass/cng/offline/OfflineAssetClient.kt`
- `android/app/src/main/java/org/compass/cng/ui/route/RoutePlannerScreen.kt`
- `android/app/src/main/java/org/compass/cng/ui/route/RoutePlannerViewModel.kt`
- `android/app/src/test/java/org/compass/cng/auth/OidcBoundaryTest.kt`
- `android/app/src/test/java/org/compass/cng/data/api/CompassApiClientTest.kt`
- `compose.production.yaml`
- `compose.yaml`
- `deploy/security/database-grants.sql`
- `deploy/security/public.env.example`
- `docs/deployment.md`
- `docs/openapi.json`
- `docs/traffic.md`
- `migrations/versions/0006_security_admission.py`
- `pyproject.toml`
- `scripts/check-enforcement-approach.py`
- `scripts/check-enforcement-associations.py`
- `scripts/check-enforcement-road-context.py`
- `scripts/run-traffic-synthetic-live.py`
- `scripts/scheduled-update.py`
- `scripts/security-secrets.py`
- `scripts/security-tools.py`
- `scripts/security-worktree.sh`
- `src/compass/api/along_route_search.py`
- `src/compass/api/auth.py`
- `src/compass/api/contracts.py`
- `src/compass/api/main.py`
- `src/compass/api/search.py`
- `src/compass/candidates/repository.py`
- `src/compass/config.py`
- `src/compass/db.py`
- `src/compass/logging.py`
- `src/compass/search/dependencies.py`
- `src/compass/security/limits.py`
- `src/compass/security/middleware.py`
- `src/compass/security/oidc.py`
- `src/compass/traffic/cli.py`
- `tests/test_along_route_search.py`
- `tests/test_api.py`
- `tests/test_destination_search.py`
- `tests/test_logging.py`
- `tests/test_migrations.py`
- `tests/test_navigation_ui_phase16_script.py`
- `tests/test_offline_assets.py`
- `tests/test_phase5_postgis.py`
- `tests/test_phase6_postgis.py`
- `tests/test_security_admission.py`
- `tests/test_security_auth.py`
- `tests/test_security_compose.py`
- `tests/test_security_local_probes.py`
- `tests/test_security_secrets.py`
- `tests/test_traffic.py`
- `tests/test_traffic_alert_only.py`
- `tests/test_traffic_health.py`
- `tests/test_traffic_synthetic_live_script.py`
- `tools/build-offline-assets.py`
