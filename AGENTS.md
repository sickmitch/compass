# AGENTS.md

## Scope and authority

Compass is an open-source Android navigator for Italy with CNG-aware routing, manual and predictive refuelling, ordinary waypoints, GPS guidance and regional offline routing. Preserve these capabilities and keep stop categories extensible without speculative implementations.

This file defines standing engineering rules. Read the relevant source, tests, current documentation and ADRs before changing behavior. Treat historical prompts, acceptance reports and superseded ADRs as historical evidence, not current requirements. The user's explicit task determines scope; do not impose the former numbered-phase roadmap.

## Working model

- Inspect the working tree, existing implementations and dependencies first. Preserve unrelated user changes. Implement the smallest coherent solution to the entire requested task, including necessary cross-component changes.
- Prefer existing abstractions, simple interfaces and measured optimizations over speculative rewrites, duplicated code or new infrastructure. Do not silently introduce features outside scope.
- Make repository changes rather than returning hypothetical implementations when asked to implement. Update affected tests, contracts, configuration examples and current documentation together.
- The operator controls the live server, physical Android devices, Keycloak, ingress, credentials and production deployment. Never assume access, deploy, publish a release, push commits, rewrite Git history or perform destructive data operations without explicit authorization for that action.
- Run available local checks. Never claim that deployment, provider integration, device acceptance or a release succeeded without corresponding evidence. Report unavailable checks and unresolved live gates explicitly.

## Architecture and deployment

- Backend: Python/FastAPI, PostgreSQL/PostGIS, SQLAlchemy/Alembic; routing: Valhalla; mobile: native Kotlin, Jetpack Compose and MapLibre Native. Use strict REST/JSON contracts. Significant architectural changes require an ADR.
- Docker Compose is the reference server deployment. Keep API, database, routing, scheduler and one-shot jobs separated. Use pinned dependencies/images, health checks, persistent volumes, configurable paths and reproducible builds. The Android app is not a Docker runtime workload.
- Preserve the stable graph store, validated activation and rollback, database volumes and scheduled job isolation. Do not change schedules, delete persistent state or activate unprobed graph generations as incidental cleanup.
- Keep provider-specific responses behind adapter boundaries. The server owns authoritative data, routing and ranking; Android owns presentation, device state and supported offline computations. Never send widget placement or colors as backend policy.
- Nominal Valhalla graph costs are the routing baseline. Keep driving duration, planned dwell and arrival timestamps distinct; use dedicated pedestrian/bicycle costing and enforce highway exclusions. Do not restore the retired dynamic-speed/TomTom traffic pipeline without an explicit new architectural decision.

## CNG data and routing invariants

- MIMIT is authoritative for official station identity, reported CNG availability and prices. OSM is complementary metadata and geography; do not silently overwrite authoritative data. Keep raw source evidence, source IDs, observation and ingestion timestamps, field provenance and auditable manual overrides.
- Reconciliation must be deterministic and versioned, with testable thresholds and explicit matched, ambiguous and unmatched results. ETL must be idempotent, restartable and observable; one source's failure must not erase another source's valid data.
- Spatially prune candidates with PostGIS indexes before costly routing. Default corridor radius is 20% of effective CNG range, subject to configurable bounds. Batch road-network costs and avoid routing against every station or issuing N+1 queries.
- Compute detour as candidate road travel time minus comparable base-route travel time, respecting remaining waypoints, routing options and the user's maximum detour. Keep extra distance, road distance to station and station/destination ETA explicit. Straight-line distance is a prefilter only.
- Predictive stops must be reachable within remaining fuel and reserve constraints; validate the entire stop chain. Keep refill assumptions, gasoline fallback and uncertainty explicit. Never recommend an unreachable stop under the modeled assumptions.
- Evaluate opening hours at predicted arrival in the appropriate timezone. Missing/unparseable hours are unknown, not open or closed. Ranking must be deterministic and explainable; expose relevant component values. Closed stations follow explicit exclusion/penalty policy; missing price alone must not invalidate a station.
- Represent fuel prices with currency, unit (normally EUR/kg for CNG), observation time, freshness, source and service mode where available. Never present stale data as live.

## API, search and persistence

- Preserve compatible `/api/v1` contracts, strict schemas, documented units, explicit unknown states and machine-readable errors. Never expose internal exceptions. Keep checked-in `docs/openapi.json` synchronized through `scripts/export-openapi.py`.
- Use Alembic for schema changes. Preserve historical migrations, spatial indexes, raw provenance and idempotent ingestion. Do not modify applied migrations or reset databases as a shortcut.
- Destination and along-route search use existing configured provider boundaries; Google Places (New) is the production destination provider. Keep optional supported adapters separate from retired configurations. Respect attribution, storage and licensing restrictions; never embed provider credentials in Android.
- Use bounded outbound requests, timeouts, appropriate retry/backoff, freshness rules, structured logs and correlation IDs. Separate liveness, readiness and source freshness. Do not log secrets, tokens or unnecessary location/personal data.

## Android and navigation

- Maintain a single authoritative navigation/session state. Put navigation logic in existing engine/domain abstractions, not Compose callbacks; reuse ViewModels, repositories and UI components.
- Preserve route/stop lifecycle, user profiles, favorites, parking, saved routes, CNG constraints and remaining waypoints during recalculation, process recreation and compatible app upgrades. Do not downgrade rerouting to plain A-to-B and silently discard CNG planning.
- Filter GPS noise, use reliable route matching, stable follow-camera transitions and debounced off-route detection. Do not invent maneuver, lane or road-direction evidence. Keep map presentation legible, day/night behavior consistent, controls accessible and guidance usable while driving.
- Maintain offline boundaries: visual map cache is not a routing graph; compatible installed Valhalla packages support only their actual geographic coverage and supported costing. Preserve safe subscription updates, atomic activation and failure recovery. Do not claim offline search or fresh CNG planning when the required data/provider is unavailable.
- Enforcement inventory is not warning eligibility. Preserve current association/graph identity, direction and competing-road checks, explicit uncertainty and passage deduplication. Never issue directional alerts from proximity alone.
- Offline speech input remains on-device; reuse existing search and favorite flows, pinned model integrity and explicit user confirmation. Do not upload audio or silently substitute a cloud speech service.

## Security and release integrity

- No credentials, tokens, private keys, signing material, private production configuration or secret-bearing logs in Git, tests, documentation or artifacts. Use environment/secrets and safe `.env.example` placeholders; retain synthetic test credentials only. Never print real secret values.
- Preserve Keycloak/OIDC authorization code + PKCE S256, public-client semantics, HTTPS and issuer/audience/client validation, role-based authorization, origin-bound credentials and encrypted session storage. Maintain refresh rotation, revocation and logout. Do not solve session persistence by disabling token validation or weakening expiry/security policy.
- Preserve API admission limits, input validation, restricted database runtime/ETL/migration roles, security headers and isolated production ingress. Do not expose PostgreSQL, Valhalla or Docker socket publicly; keep scheduler daemon privilege explicitly isolated and documented.
- Treat Android APKs as signed release artifacts, not source. GitHub Releases is the approved distribution target; until migration and operator acceptance, retain the legacy `dist/` bridge required by installed clients. Never break their update path during repository cleanup.
- Preserve production application ID and established signing identity, increasing versionCode/versionName and update consent. Reject unsigned, mismatched-package, mismatched-signer, invalid-version or downgrade APKs. Use an independent bounded HTTPS download client without backend/OIDC credentials; never ship debug builds as production updates.
- Release publication is explicit, never a side effect of ordinary builds or tests. Do not rotate credentials, publish secrets, bypass security checks or rewrite history without operator authorization. If a leak is suspected, report redacted evidence and prioritize rotation/revocation.

For significant completed Android development milestones, the operator authorizes an Android release as the final delivery step. After validation, increment versionName/versionCode, commit and push the release source and corresponding annotated version tag, dispatch android-release.yml on that tag with source=build, and verify the published signed asset. Keep the existing environment approvals and legacy bridge. Follow any task-specific request to defer publication.

## Backend versions and releases

- Use Conventional Commits for new changes. Scope backend commits when helpful and use
  a breaking marker only for an intentional compatibility break. Record user-visible
  backend changes under Unreleased in `CHANGELOG.backend.md`. Describe compatibility
  with distributed Android clients, the API contract, and current database revisions.
- Backend SemVer comes from `src/compass/backend-version.env` and is shared by API, ETL,
  migrations and scheduled-updates images. Keep Android versions, API contract versions,
  Alembic revisions and offline graph identifiers independent. Do not copy the backend
  version into build files or bump it during ordinary feature work.
- Prepare future versions with `backend-release.yml` and review the resulting PR,
  including the changelog and exported OpenAPI. Publish only the approved version from
  `main` after Security Gates pass and the protected `backend-release` environment is
  approved. Use annotated `backend/vX.Y.Z` tags and keep backend releases out of the
  Android Latest channel. Never move a published Git tag or overwrite a versioned image.
- Treat production deployment and database migrations as separate operator decisions.
  Preserve the matching API and scheduler image pair, previous release digests and
  rollback constraints. Follow [the backend release guide](docs/backend-release.md).

## Repository and documentation hygiene

- Track source, build definitions, dependency locks/wrappers, configuration examples, migrations, tests and small required fixtures, licenses, current operational guides and ADRs. Generated OpenAPI is an intentional checked-in contract.
- Exclude caches, local tooling state, build outputs, downloaded datasets/models, database dumps, private reports and temporary artifacts. Keep release binaries outside source Git except the explicitly required transition bridge.
- Maintain current, task-oriented documentation; use Git history for superseded prompts and iteration logs. Preserve pending operator checks and unique regression knowledge before removing old reports/scripts. Mark superseded ADRs instead of erasing decision history.
- Remove dead components as coherent dependency sets; check imports, entrypoints, Compose, CI, tests, assets and documentation references. Never infer obsolescence solely from a filename or disabled-by-default feature. Retain tests that protect current behavior, even if historically named.
- No blind recursive deletion, unrelated refactors, force pushes or history cleanup. Update `.gitignore` for recurring generated artifacts; it does not untrack existing files.

## Validation and definition of done

Run applicable checks using the repository's supported environment and current CI configuration. Typical local commands from the repository root:

```sh
python -m ruff check src tests scripts tools
python -m pytest -q -m 'not integration'
python scripts/export-openapi.py --check
docker compose --profile routing config --quiet
```

For Android, from `android/` run the applicable Gradle JVM tests, lint and build (`./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`); use synthetic release properties for release validation as documented, never publish during testing. Run isolated PostGIS integration, migration/grants tests, secret/security scans and additional affected checks when available. External services must be mockable; routine unit tests must not require public network access. Preserve meaningful regression coverage instead of deleting or weakening failing tests to obtain a green result.

Finish with a concise report:

1. Changed components and important design choices.
2. Commands actually run and results, including failures and skipped checks.
3. Compatibility, migration, security or rollback implications.
4. If live validation is needed: exact operator commands, working directory, prerequisites, expected invariants, targeted diagnostics and sanitized evidence to return.

Local validation and live acceptance are separate. Complete the requested implementation without artificial phase gates, but never label an unverified live operation as accepted.

## Token and context efficiency

- Prefer targeted repository exploration over full repository scans.
- Use `rg` and `git ls-files` to locate relevant code before reading files.
- Read only the relevant sections of large files.
- Avoid reading generated files, binaries, dependencies, caches, build artifacts and large datasets unless strictly necessary.
- Limit command output to relevant information.
- Do not repeatedly read unchanged files.
- Reuse established findings instead of restarting investigations.
- Avoid subagents unless parallel investigation provides a clear benefit.
- Prefer targeted tests during development and broader validation when required.
- Do not perform unrelated refactoring.
- Avoid redundant plans, explanations and progress summaries.
- Keep final responses concise: changes, validation, unresolved issues.
- Preserve correctness, security and necessary validation over token savings.
