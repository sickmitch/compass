# ADR 0046: One folder for the servers

Status: Accepted. Extends [ADR 0030](0030-backend-release-line.md) and [ADR 0044](0044-routing-workers.md).

## Context

A server needed a checkout of the whole repository, Android app and tests included, although it uses only
the Compose files, the configuration, a few image builds and some scripts. These were spread over five
folders. A host that only runs a router needed the same checkout.

## Decision

- **`docker_host/` holds everything a server needs, and it is the only copy.** The files moved there; none
  is duplicated, except the version. The first host and a router use the same folder with different `.env` files.
- **Servers download the API and scheduler images.** Their builds need the source code, so they are in
  `deploy/compose.build.yaml`. The `compose.yaml` of the repository root adds them for development and CI.
- **`docker_host/backend-version.env` repeats the version of the Python package**, which cannot read a file
  outside `src`. Release preparation writes both files; verification and a test reject a difference.
- **Servers clone the `docker-host` branch**, whose root is this folder. Each backend release adds one commit to it,
  after its images are published, so `git pull` always fast-forwards. A sparse checkout of the release tag also
  works, but needs more commands and nests the folder. Nobody edits the branch by hand.
- The layout inside the folder is the one the scheduler and the watchdog already expect in `/workspace`.

## Consequences

- Project name, containers and volumes do not change. The mounted paths do, so moving a host recreates its
  containers once ([procedure](../../docker_host/README.md#move-an-existing-first-host)).
- `.env` and `offline_assets/` now belong in `docker_host/`.
- Without image settings in `.env`, Compose uses the published GHCR images instead of local names.
- Older release tags keep the previous layout. Going back before this release needs a full checkout.
- A test renders the folder alone and rejects any mount or build that leaves it.
