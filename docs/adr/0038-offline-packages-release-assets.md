# ADR 0038: GitHub release assets for offline packages

Status: accepted. Supersedes [ADR 0029](0029-offline-packages-git-lfs.md) for distribution.
Implemented in backend 0.7.0 and Android 0.38.0. The schema 2 catalog was published on
24 December 2026, and the operator confirmed device acceptance of package downloads on
26 December 2026.

## Context

ADR 0029 published each weekly set of four regional ZIPs (about 2 GB) as Git LFS objects.
LFS keeps every snapshot reachable from history, and public downloads consume the account's
10 GiB monthly LFS bandwidth. With the current budget, publication would stop in January 2027.

## Decision

Publish the ZIPs, under their existing `<area>_DDMMYYYY.zip` names, as assets of one fixed
GitHub release tagged `offline-packages`. It is a prerelease, never marked Latest, because the
Android updater reads `releases/latest`; it must not be immutable, since assets rotate.
The tag name differs from the `offline-assets` branch to keep refs unambiguous.

The public catalog is `offline_packages/latest.json` on the `offline-assets` branch. It carries
the same data as before plus `schema_version: 2` and `base_url`
(`https://github.com/sickmitch/compass/releases/download/offline-packages/`). Clients join
`base_url` and the file name, so storage can move without a new APK. `offline_assets/` on that
branch, its catalog and LFS objects stay frozen for installed clients with a fixed URL and a
strict schema 1 parser. The local `./offline_assets` files (schema 1), the authenticated
`/api/v1/offline-routing` API, the schedule and the graph build are unchanged.

`tools/publish-offline-packages.py` uses only the Python standard library and the GitHub REST
API, in this order: verify the release; stream uploads with bounded timeouts and retries;
check the reported `state`, `size` and `digest`; probe each ZIP with an anonymous Range
request; update the catalog through the Contents API with the read blob `sha`; delete old
assets. Verified assets are skipped, incomplete or mismatched ones are replaced unless the
public catalog cites them. The release originally kept the two newest sets; since backend 0.13.0
it keeps only the cited one (see *Retention* below). Only names matching the regional file
patterns are deleted; cleanup failures are warnings. The token is sent only to `api.github.com`
and `uploads.github.com`.

The scheduler success marker is renamed to `offline-packages.last-success` without fallback,
so the first run after deployment republishes the current slot's local set without rebuilding.
The offline image no longer contains git or git-lfs; the shared Valhalla Dockerfile takes its
bootstrap CA bundle from a digest-pinned Alpine stage.

Since backend 0.10.0 a set can also carry one gasoline and diesel file per area, listed under
`liquid_fuels` in the catalog and handled with the same checks and retention
([ADR 0040](0040-gasoline-and-diesel.md#offline-data)).

## Retention

Since backend 0.13.0 the release and the local `./offline_assets` directory keep only the last
successful set. The second remote set served clients holding the previous catalog. The publisher
now covers them by waiting out the catalog cache before it deletes, and Android retries an
unavailable download from a fresh catalog. The cost is that a published set cannot be rolled back
to the previous one.

## Consequences

Release assets have no Git LFS storage or bandwidth quota and no history accumulation.
GitHub redirects downloads to short-lived signed URLs, so Android must follow HTTPS redirects
and restart every resumed transfer from `base_url`. Until the updated Android client ships,
installed apps keep reading the frozen LFS catalog. Rolling back the server restores the Git
LFS publisher, which rewrites `offline_assets/` and is subject to the old budget.
