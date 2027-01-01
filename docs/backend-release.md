# Backend releases and deployment

The backend uses SemVer and annotated tags `backend/vMAJOR.MINOR.PATCH`. The retired
transition release `backend/v0.4.0.1` ([ADR 0035](adr/0035-transition-release-index.md))
remains a valid tag, and the next increment drops its fourth index. The source of
truth is `src/compass/backend-version.env`. Release preparation copies it to
`docker_host/backend-version.env` for the servers. Compose interpolates it, both image builds
verify it, and Python package metadata, FastAPI and the scheduler image use it. Keep
user-facing changes in [the backend changelog](../CHANGELOG.backend.md) under Unreleased.
Use Conventional Commits. The release tooling selects the highest applicable increment
once per release. A breaking change bumps major, `feat` bumps minor, and `fix`, `perf`
and `revert` bump patch. Use a breaking marker only for a deliberate compatibility break.

## Compatibility

| Component | Compatibility for backend 0.18.0 |
| --- | --- |
| Android APKs | Existing clients retain their API URLs, authentication and response formats. The Info panel displays the server version from the existing liveness response. An APK built with a [Places UI Kit key](android.md#places-ui-kit-key) needs 0.18.0 or newer; before a rollback to 0.17.0, go back to an APK built without it. Android tags and signing remain independent. |
| API contract | `/api/v1` remains the contract. The authenticated `GET /api/v1/system/version` returns only `backend_version` and `api_version`. Liveness retains its existing schema. |
| Images | Use API and scheduler from the same backend release. The watchdog uses the scheduler image. ETL and Alembic run from the API image with their existing database roles. Published images target Linux amd64. |
| Database | Revision `0008` is the Alembic head for this release ([gasoline and diesel](fuels-and-vehicles.md#migrazione-0008-benzina-e-gasolio)). An installation at `0007` must run it before the new ETL image starts; one at `0006` must follow the [fuel migration](fuels-and-vehicles.md#deploy-e-migrazione), which reaches the same head. Future releases must record the migration and rollback constraints. |
| Shared state | 0.11.0 adds the `valkey` service. Set `VALKEY_PASSWORD` in the private `.env` first ([shared state](deployment.md#shared-state)). A rollback to 0.10.x leaves it unused. |
| Host folder | Since 0.17.0 servers use only [`docker_host`](../docker_host/README.md), with `.env` and `offline_assets` inside it. Containers and volumes keep their names. A rollback to an older release uses the old full checkout. |
| Balancer | 0.12.0 adds `balancer`, `valhalla-balancer` and `pgbouncer`. The ingress address does not change. Before a rollback, remove `balancer`: the older API publishes port 8000 itself. |
| Offline navigation | The weekly graphs retain their own artifact dates, schema and graph-family identity. The ZIPs are assets of the `offline-packages` prerelease and the catalog is on the `offline-assets` branch. Backend releases never publish offline assets. Since 0.13.0 each publication keeps only the last set ([retention](scheduled-updates.md#offline-package-retention)); a rollback does not restore deleted sets. |

The old Docker image variables and image tags can be removed from deployment configuration
after the first migration. Keep the previous images and release metadata for rollback.

## GitHub repository controls

- The **Compass main delivery** ruleset requires a PR, resolved discussions and all five
  GitHub Actions Security Gates on an up-to-date branch. GitHub auto-merge can complete
  a reviewed PR as soon as these requirements pass. The ruleset also blocks force pushes
  and deletion of `main`.
- The **Compass release tag integrity** ruleset prevents updates and deletions of existing
  numeric Android and backend release tags. The Android signing and publication environments
  accept `v*` tags. The **backend-release** environment accepts only the `main` branch.
  Publication needs no reviewer: merging a new version into `main` is the decision to
  release it. The workflow refuses to publish if the environment loses its branch rule.
  A reviewer configured in the environment still makes each publication wait.
- **Allow GitHub Actions to create and approve pull requests** lets the preparation job
  open a PR. GitHub can require approval to **run the checks** on a PR opened by
  `GITHUB_TOKEN`. To avoid that wait, push the prepared commit to a branch of your own, open
  the PR from it and close the generated one. Review the version, changelog and OpenAPI diff
  before enabling auto-merge.
- The protected publication job needs write access to the two Dromav GHCR packages.
  Keep the packages public for anonymous pulls or use a separate read-only registry
  credential on the deployment host. Production deployment is a separate operator action.

See [GitHub environments](https://docs.github.com/en/actions/deployment/targeting-different-environments/managing-environments-for-deployment)
and [GitHub Container Registry](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry).

## Prepare and publish

```bash
gh workflow run backend-release.yml --repo sickmitch/compass --ref main -f operation=prepare
```

Record changes under Unreleased before preparing. Review the generated PR and confirm the
changelog, source version and OpenAPI together. Use GitHub auto-merge after review when
the checks are still running. Merging the new version into `main` starts release
verification automatically. The verifier waits for a successful Security Gates run on
the exact `main` commit. A failed gate or one older than 24 hours blocks the release
and links to that run for retry.

Publication starts on its own after verification. It reconfirms the gate, scans the exact
API and scheduler images, publishes their versioned tags to GHCR and records both digests
on GitHub Releases. Backend releases are excluded from GitHub's Latest selection, which
the Android updater uses. Publication keeps using the verified revision if `main`
advances. A retry can reuse images carrying the same version and revision. Review the
registry and tag state before recovery from a conflict.

If publication needs a fresh dispatch and `main` is still the intended revision, pass
its exact version. For an older approved revision, rerun its original release workflow
so the commit and the version stay paired.

```bash
VERSION=$(python scripts/backend-release.py version)
gh workflow run backend-release.yml --repo sickmitch/compass --ref main \
  -f operation=publish -f version="$VERSION"
gh run list --repo sickmitch/compass --workflow backend-release.yml --limit 5
gh run watch RUN_ID --repo sickmitch/compass --exit-status
gh release view "backend/v$VERSION" --repo sickmitch/compass
```

If a candidate needs revision before merge, update its PR or close it and delete its
branch before preparing again.

## Deploy an approved release

**A host that still uses a full checkout must first [move to the host folder](../docker_host/README.md#move-an-existing-first-host)**,
which also installs 0.17.0. For later releases, put the [watchdog in maintenance](watchdog.md#maintenance-and-shutdown)
and use this procedure from the host folder. Publication updates the `docker-host` branch, which servers clone.

Use the existing Compose project, private `.env`, network and named volumes. Compose
2.20 or newer supports the included service model. Keep the previous Git revision,
image references and database backup together. On the first cutover, record the
currently running image IDs before replacing the containers:

```bash
cd ~/docker/docker_host
git rev-parse HEAD
docker inspect --format '{{.Name}} {{.Config.Image}} {{.Image}}' compass-api compass-scheduled-updates
git pull --ff-only
VERSION=$(sed -n 's/^COMPASS_BACKEND_VERSION=//p' backend-version.env)
```

In the existing `.env`, remove any `COMPASS_IMAGE`, `COMPASS_BACKEND_VERSION` or
`COMPASS_VERSION_FILE` entry. Compose uses the published GHCR images by default.

Authenticate Docker to GHCR on the server if the packages are private. Pull both images
and check their digests against the release notes:

```bash
docker compose --profile routing config --quiet
docker compose --profile routing pull --policy always api scheduled-updates valkey
docker compose build pgbouncer balancer
docker image inspect --format '{{json .RepoDigests}}' \
  "ghcr.io/sickmitch/compass-api:$VERSION" "ghcr.io/sickmitch/compass-scheduler:$VERSION"
docker compose exec -T db sh -ec \
  'exec psql -X -At -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT version_num FROM alembic_version"'
```

Before the `0008` migration expect `0007`, the revision of backend 0.4.0 through 0.7.1; after it
expect `0008`. Backend 0.8.0 and newer already use `0008`, so they need no migration to reach 0.17.0. If the revision differs, verify schema and migration
compatibility using the [database procedure](../SECURITY_DEPLOYMENT.md#compose-and-ingress)
before proceeding. Run any required migrations with the existing migration role and
database backup. After operator approval recreate only application services:

```bash
docker compose --profile routing up -d --no-deps --no-build --pull never --wait \
  valkey pgbouncer valhalla-balancer
docker compose --profile routing up -d --no-deps --no-build --pull never --wait api
docker compose --profile routing up -d --no-deps --no-build --pull never --wait \
  balancer scheduled-updates watchdog
docker compose logs --tail 50 balancer api scheduled-updates
curl -fsS http://127.0.0.1:8000/health/live
```

Since 0.16.0 Valhalla starts with other settings, read from a mounted file. When updating from an
older version, recreate it once. New routes fail for the short time it needs to start:

```bash
docker compose --profile routing up -d --no-deps --no-build --pull never --wait --force-recreate \
  valhalla valhalla-balancer balancer
```

`VALKEY_PASSWORD` must already be in the private `.env` ([shared state](deployment.md#shared-state)).
Adjust the loopback URL if the host uses a different private bind. Expect version
`0.17.0` and healthy services. Use an existing authenticated client to verify the API
version endpoint reports `{"backend_version":"0.17.0","api_version":"v1"}`.

## Rollback

Confirm that the live Alembic revision is compatible with the target release first.
[Select the previous release](../docker_host/README.md#update-or-go-back) and both matching images, check their digests,
then run the same application-only Compose command. For the first cutover, return to
the recorded pre-release Git revision and private configuration and use the recorded
local images. Preserve volumes and scheduled job state. If reverting code requires
an older schema, use the release-specific restore or forward-fix procedure and
reconcile subsequent writes. Alembic downgrade requires a separate reviewed decision.

See the [multi-fuel deploy and rollback procedure](fuels-and-vehicles.md#deploy-e-migrazione)
for backend 0.4.0 and Alembic revision 0007.
