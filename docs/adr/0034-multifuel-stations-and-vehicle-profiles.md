# ADR 0034 — Alternative fuels at a single station

Status: Accepted. Extended by [ADR 0040](0040-gasoline-and-diesel.md).

## Decision

A physical station keeps its official MIMIT ID. Compass stores CNG and LPG as
separate products using stable wire identifiers `cng` and `lpg`. A bounded
availability mask allows product filtering in the same PostGIS query as the
spatial filter. Current prices are keyed by station, product and service mode.
Each product has a fixed unit. The raw MIMIT snapshots and OSM feature identities
remain available for provenance. A dual-fuel MIMIT station has one physical row
and up to one OSM enrichment link. A Geofabrik node, way or relation can advertise
both products, but OSM enrichment alone does not assert official availability.

API v1 extends existing fuel requests with an optional selector and defaults to
CNG. Historical URL paths, range keys and route-leg discriminators stay
compatible. A new geographic station query requires the same authorization as
the other station endpoints. Ranking compares only prices for the selected
product.

Android persists the manual default separately from the active vehicle ID and
resolves the effective product once for each request. Planning range estimates
remain trip data. A navigation checkpoint also stores the route's product so
recalculation and refuelling use the accepted itinerary after a process restart.

Regional graph builds include a checksummed, independently versioned public
station inventory, built from the committed ETL state. The graph encoding and
tile digests remain the same. A legacy graph without this file still routes
ordinary trips. Manual station discovery and detour calculation work locally
with an updated package. An offline snapshot exposes observation times and
does not assert live price or opening status.

## Consequences

The database change is forward-compatible with the existing Android API
contract. Rolling back a server with imported LPG data requires the matching
database and release procedure. Older Android builds keep installed legacy
graphs, and the new inventory format requires the updated Android build.
No Google Places data or local vehicle data enters the offline distribution.
