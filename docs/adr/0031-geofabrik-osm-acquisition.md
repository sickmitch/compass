# ADR 0031: acquire OSM from one Geofabrik extract

Status: accepted.

Use the Geofabrik Italy PBF for CNG enrichment and enforcement inventory.
Derive both collections from the same immutable input and share it with
the default map and offline builders through a persistent cache. The ETL
job is the cache writer and publishes a new generation only after both
collections validate. Preserve source evidence and the existing import
transactions. Geofabrik replication time identifies the snapshot. It
does not measure station prices or camera operational status.

Keep the existing schedules, PostGIS schema, MIMIT authority, graph
activation procedure and Android API contracts. The cache adds a disk
requirement proportional to the compressed PBF and refreshes on demand.
See [scheduled updates](../scheduled-updates.md#shared-geofabrik-extract).
