# Dromav

Dromav is an open-source Android navigator with CNG/metano-aware route planning for
Italy. It combines FastAPI, PostgreSQL/PostGIS and Valhalla with a native Kotlin,
Jetpack Compose and MapLibre client.

Dromav was called Compass until version 0.44.0. The repository, the container images and the server configuration keep the
name `compass` ([ADR 0048](docs/adr/0048-dromav-identity.md)).

## Current capabilities

- A → B routes, ordinary waypoints, highway preferences, walking and bicycle costing.
- Manual CNG stops and predictive refuelling chains with road-distance reachability,
  reserve margins and user-defined maximum detour time.
- MIMIT station/pricing data enriched by explicitly reconciled OSM metadata; source
  timestamps, price units and unknown opening hours remain explicit.
- Arrival-aware station availability and explainable ranking after spatial pruning.
- GPS guidance, voice, stop management, PiP, saved-route recovery and automatic APK updates.
- OSM camera markers and directional approach warnings for verified controls, in guidance and free follow.
- Offline Italian voice input with downloadable NVIDIA FastConformer Italian INT8, local favorite lookup and existing POI/CNG search.

Durations use nominal Valhalla graph costs plus planned dwell. Android shows a pastel
green ETA and journey progress ring. Loaded routes can support guidance during an outage;
compatible regional graphs also support initial car routes with ordinary waypoints.
New CNG planning and provider searches require the backend. CNG inventory coverage and routing graph coverage
are distinct constraints.

Install the production APK from [GitHub Releases](https://github.com/sickmitch/compass/releases/latest).

## Documentation

| Guide | Purpose |
| --- | --- |
| [Architecture](docs/architecture.md) | Component boundaries and data flow |
| [Public deployment](SECURITY_DEPLOYMENT.md) | Single Compose deployment, Keycloak login, restricted database roles and cutover checks |
| [Host folder](docker_host/README.md) | The only folder a server needs: first host, router host and move from a full checkout |
| [Deployment](docs/deployment.md) | Docker setup, data imports, graph operations and diagnostics |
| [Scaling](docs/scaling.md) | Whole-host limits, replicas and more hosts |
| [Load testing](docs/load-testing.md) | Simultaneous plan stress test and how to read it |
| [Scheduled updates](docs/scheduled-updates.md) | Stable map storage; maps then velox/Tutor nightly from 03:00; CNG hourly 07:00–20:00; offline ZIPs Sunday 01:00, Europe/Rome |
| [API](docs/api.md) / [OpenAPI](docs/openapi.json) | Requests, responses, units and errors |
| [Android](docs/android.md) | Toolchain, configuration and device diagnostics |
| [Backend releases](docs/backend-release.md) | SemVer, compatibility, publication, deployment and rollback |
| [Offline routing](docs/offline-routing.md) | Android offline routing, regional subscriptions and release-asset downloads |
| [Client updates](docs/client-updates.md) | APK publishing, signing and installation |
| [Enforcement snapshots](docs/enforcement.md#snapshots) | Backend association evidence and client-integration limits |
| [Data sources](docs/data-sources.md) | Provenance, attribution and licensing |
| [ADRs](docs/adr/) | Architectural decisions |
| [Device acceptance](docs/android.md#device-validation-and-diagnostics) | Navigation, offline areas, speech and upgrade checks |

## Local validation

With Python 3.12+ and development dependencies installed:

```bash
python3 -m venv .venv
.venv/bin/pip install -e '.[dev]'
.venv/bin/ruff check src tests scripts tools docker_host
.venv/bin/pytest -q -m 'not integration'
.venv/bin/python scripts/export-openapi.py --check
docker compose --env-file docker_host/.env.example --profile routing config --quiet
```

Database integration tests require an isolated PostGIS database. Android JVM tests and
build instructions are in the Android guide. Local checks do not certify live providers,
deployment or physical-device navigation: the operator runs those gates separately.

## Layout and licensing

`src/compass` contains the API/domain/ETL code; `migrations` contains database migrations;
`android` contains the client; `tests` contains backend and repository contracts;
`docker_host` contains everything a server needs;
`scripts` contains local tooling and validation; `dist` contains
the frozen 0.28.67 migration APK and its legacy update pointer. Docker Compose is the reference server deployment.

Dromav is free software under the GNU Affero General Public License, version 3 only
(`AGPL-3.0-only`); see [LICENSE](LICENSE). If you distribute Dromav or a modified version, you must
provide its source under the same license. If you let people use a modified version over a network,
section 13 requires you to offer them its source too.

Versions published under GPL-3.0-only (Android up to 0.44.0, backend up to 0.17.0) keep that license.
Dataset, map and external-provider terms remain separate and are documented in the data-source guide.

[CONTRIBUTING.md](CONTRIBUTING.md) explains how to propose a change and the contributor agreement.
Keep credentials out of Git.

[Fuels and vehicle profiles](docs/fuels-and-vehicles.md) explains CNG/GPL planning,
regional offline station data, and migration from earlier releases.
