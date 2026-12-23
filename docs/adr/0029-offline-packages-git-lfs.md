# ADR 0029: Git LFS distribution for offline packages

Status: superseded by [ADR 0038](0038-offline-packages-release-assets.md). The frozen
`offline_assets/` catalog and its LFS objects remain for Android 0.37.0 and older.

## Decision

Generate four overlapping regional packages from a single graph on the deployment server.
Native Valhalla probes exercise the exported tiles, including cross-region routes. Publish
one complete snapshot to a dedicated Git branch with ordinary JSON and LFS ZIPs. A successful
fast-forward push precedes the local catalog switch. Record the successful weekly slot
so the scheduler can recover missed builds and retry failed publications.

Android downloads the public catalog and LFS objects from fixed HTTPS GitHub hosts without
account credentials. Check on startup and retain the persisted unmetered job for retry and
background updates. Keep the range and SHA-256 checks and the atomic verified replacement
described in [ADR 0027](0027-subscribed-offline-packages.md). Convert the former national
subscription into four regional subscriptions. Preserve already installed graphs.

## Consequences

The current branch lists only the newest complete snapshot. Prior objects continue to use
LFS storage. If the estimated history exceeds the configured budget, defer publication and
keep the current snapshot. The authenticated API remains available for compatibility.
See [server provisioning](../scheduled-updates.md#enable-and-validate-on-the-server) and
[device checks](../offline-routing.md#catalog-and-device-acceptance).
