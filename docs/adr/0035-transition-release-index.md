# ADR 0035 — Fourth version index for transition releases

Status: Accepted.

## Context

During the current transition phase, Compass publishes releases more often than its
SemVer base changes meaningfully. The operator chose to keep `MAJOR.MINOR.PATCH`
stable and count these releases with a fourth index.

## Decision

Release versions are `X.Y.Z` or `X.Y.Z.N`, where `N` is a positive transition index
without leading zeros. `X.Y.Z` sorts before `X.Y.Z.1`, and `X.Y.Z.N` sorts before
`X.Y.(Z+1)`. Every component is compared numerically.

- **Backend.** `scripts/backend-release.py prepare` uses the `transition` scheme by
  default. It keeps the base of the latest backend tag and increments `N`, starting
  from 1 (`0.4.0` → `0.4.0.1` → `0.4.0.2`). Conventional Commits still determine
  whether a backend change is releasable, but not the increment size. The `semver`
  scheme (`backend-release.yml` input `scheme: semver`) ends the transition. It
  applies the usual SemVer increment to the base and drops `N`
  (`0.4.0.3` + `feat` → `0.5.0`). Publication accepts either scheme's result. Tags
  remain annotated `backend/vX.Y.Z[.N]`, and images use the same version.
- **Android.** Tags are `vX.Y.Z[.N]` and assets are `compass-X.Y.Z[.N].apk`.
  versionCode must still increase with every release. Installed clients up to
  0.30.0 parse only three-part tags and would silently ignore a four-part Latest
  release. The first transition-aware APK therefore ships as the three-part bridge
  **0.30.1**. Later Android transition releases are `0.30.1.1`, `0.30.1.2` and so on.
  Do not publish a four-part Android release while devices older than 0.30.1 still
  need the in-app update path.
- Android, backend, API contract, Alembic revisions and offline graph identifiers
  keep independent versions.

## Consequences

The release tooling (`backend-release.py`, `verify-release-apk.sh`,
`publish-android-release.sh`) and the Android `ClientVersion` parser accept the
optional fourth index. `git tag --sort=version:refname` and `sort -V` already order it
correctly. PEP 440 and container tags accept four numeric components. Ending the
transition requires no code change: prepare the next backend release with the
`semver` scheme, and give the next Android release a higher three-part versionName.
