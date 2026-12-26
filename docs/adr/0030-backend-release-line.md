# ADR 0030: an independent backend release line

Status: implemented. The first release, 0.2.0, was published on 13 December 2026. The operator
confirmed the production cutover on 26 December 2026.

## Decision

Use independent backend SemVer and publish reviewed GitHub Releases under
`backend/vMAJOR.MINOR.PATCH`. Share the backend version across the package, API
and scheduler images. Record the version once in the package's Compose-readable
version file. Use the existing GitHub repository and GHCR for released images.

Expose the backend version and API contract identifier through the authenticated
system router. Keep API compatibility, Android APK releases, database revisions
and offline dataset identities independent. Reuse Security Gates and publish
only through the reviewed release environment.

## Consequences

Deployments check out the matching release tag and update the API and scheduler
together in the existing Compose project. GHCR holds released images. Production
deployment remains an operator decision. A rollback must respect the active
database schema and restore both application images from the same release.

See the [backend release guide](../backend-release.md) for the operator procedure.
