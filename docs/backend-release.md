# Backend releases and deployment

The backend uses SemVer and annotated tags `backend/vMAJOR.MINOR.PATCH`. The source of
truth is `src/compass/backend-version.env`. Compose interpolates it, both image builds
verify it, and Python package metadata, FastAPI and the scheduler image use it. Keep
user-facing changes in [the backend changelog](../CHANGELOG.backend.md) under Unreleased.
Use Conventional Commits. The release tooling selects the highest applicable increment
once per release. A breaking change bumps major, `feat` bumps minor, and `fix`, `perf`
and `revert` bump patch. Use a breaking marker only for a deliberate compatibility break.

## Compatibility

| Component | Compatibility for backend 0.2.0 |
| --- | --- |
| Android APKs | Existing clients retain their API URLs, authentication and response formats. The Info panel displays the server version from the existing liveness response. Android tags and signing remain independent. |
| API contract | `/api/v1` remains the contract. The authenticated `GET /api/v1/system/version` returns only `backend_version` and `api_version`. Liveness retains its existing schema. |
| Images | Use API and scheduler from the same backend release. The watchdog uses the scheduler image. ETL and Alembic run from the API image with their existing database roles. Published images target Linux amd64. |
| Database | Revision `0006` is the Alembic head for this release. An installation already at that revision can switch images without schema changes. Future releases must record the migration and rollback constraints. |
| Offline navigation | The weekly graphs retain their own artifact dates, schema and graph-family identity on `offline-assets`. Backend releases never publish offline assets. |

The old Docker image variables and image tags can be removed from deployment configuration
after the first migration. Keep the previous images and release metadata for rollback.

## Configure GitHub once

1. Configure the **backend-release** environment with required reviewers and `main` as
   the allowed deployment branch. Approve deployment to the production server separately.
2. Enable **Allow GitHub Actions to create and approve pull requests** so the preparation
   job can open a PR. The workflow never approves or merges it. Keep branch protection on
   `main`. GitHub may require an operator to start the checks for an Actions-created PR.
3. Allow the repository's workflow to publish its two GitHub Container Registry packages.
   After the first push, make both packages public for anonymous pulls or provide a
   separate read-only registry credential on the deployment host. Treat backend version tags
   as immutable. Keep any token that can modify the registry scoped to authorized publishers.

See [GitHub environments](https://docs.github.com/en/actions/deployment/targeting-different-environments/managing-environments-for-deployment)
and [GitHub Container Registry](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry).

## Publish

Merge the initial implementation through the usual PR and wait for the checks on `main`.
Version `0.2.0` already has its release notes. Dispatch its publication directly:

```bash
gh workflow run backend-release.yml --repo sickmitch/compass --ref main \
  -f operation=publish -f version=0.2.0
gh run list --repo sickmitch/compass --workflow backend-release.yml --limit 5
gh run watch RUN_ID --repo sickmitch/compass --exit-status
gh release view backend/v0.2.0 --repo sickmitch/compass
```

Approve the waiting `backend-release` job after verification. The job runs Security Gates
on the selected revision, scans the exact release images, publishes the two versioned
images in GHCR, and records the image digests on the GitHub Release. Backend releases
are excluded from GitHub's Latest selection, which the Android updater uses. A retry of
a partially published version can reuse images carrying the same version and revision.
Publication uses the dispatched revision even if `main` advances during validation.
Review the registry and tag state before recovery from a conflicting publication.

For later versions, first record the changes under Unreleased, then dispatch preparation:

```bash
gh workflow run backend-release.yml --repo sickmitch/compass --ref main -f operation=prepare
```

Review and merge the generated PR, including the updated OpenAPI document. Dispatch
publication as above with the exact prepared version. If a candidate needs revision
before merge, update its PR or close it and delete its branch before preparing again.

## Deploy an approved release

For backend 0.3.0 and later, use the [watchdog-aware deployment procedure](watchdog.md#deploy-030).
It covers maintenance, verification and the shared scheduler image.

Use the existing Compose project, private `.env`, network and named volumes. Compose
2.20 or newer supports the included service model. Keep the previous Git revision,
image references and database backup together. On the first cutover, record the
currently running image IDs before replacing the containers:

```bash
cd ~/docker/compass
git rev-parse HEAD
docker inspect --format '{{.Name}} {{.Config.Image}} {{.Image}}' compass-api compass-scheduled-updates
git fetch origin tag backend/v0.2.0
git switch --detach backend/v0.2.0
```

In the existing `.env`, remove any `COMPASS_IMAGE`, `COMPASS_BACKEND_VERSION` or
`COMPASS_VERSION_FILE` entry. For first deployment using GHCR set:

```dotenv
COMPASS_API_IMAGE_REPOSITORY=ghcr.io/sickmitch/compass-api
COMPASS_SCHEDULER_IMAGE_REPOSITORY=ghcr.io/sickmitch/compass-scheduler
```

Authenticate Docker to GHCR on the server if the packages are private. Pull both images
and check their digests against the release notes:

```bash
docker compose --profile routing config --quiet
docker compose --profile routing pull --policy always api scheduled-updates
docker image inspect --format '{{json .RepoDigests}}' \
  ghcr.io/sickmitch/compass-api:0.2.0 ghcr.io/sickmitch/compass-scheduler:0.2.0
docker compose exec -T db sh -ec \
  'exec psql -X -At -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT version_num FROM alembic_version"'
```

Expect `0006` for this cutover. If the revision differs, verify schema and migration
compatibility using the [database procedure](../SECURITY_DEPLOYMENT.md#compose-and-ingress)
before proceeding. Run any required migrations with the existing migration role and
database backup. After operator approval recreate only application services:

```bash
docker compose --profile routing up -d --no-deps --no-build --pull never --wait api scheduled-updates
docker compose logs --tail 50 api scheduled-updates
curl -fsS http://127.0.0.1:8000/health/live
```

Adjust the loopback URL if the host uses a different private bind. Expect version
`0.2.0` and healthy services. Use an existing authenticated client to verify the API
version endpoint reports `{"backend_version":"0.2.0","api_version":"v1"}`.

## Rollback

Confirm that the live Alembic revision is compatible with the target release first.
Restore the previous approved Git tag and both matching images, check their digests,
then run the same application-only Compose command. For the first cutover, return to
the recorded pre-release Git revision and private configuration and use the recorded
local images. Preserve volumes and scheduled job state. If reverting code requires
an older schema, use the release-specific restore or forward-fix procedure and
reconcile subsequent writes. Alembic downgrade requires a separate reviewed decision.

See the [multi-fuel deploy and rollback procedure](fuels-and-vehicles.md#deploy-e-migrazione)
for backend 0.4.0 and Alembic revision 0007.
