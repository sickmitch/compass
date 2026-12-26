# ADR 0037: Offline street and locality search in regional packages

Status: accepted. Implemented in backend 0.6.0 and Android 0.37.0. Packages with the
index were published on 24 December 2026 in the schema 2 catalog. The operator confirmed device
acceptance of street search on 26 December 2026.

## Context

Destination search used only the backend (Google Places New, ADRs 0021/0022). Without a
server the planner blocked search entirely, even with regional routing packages installed,
so offline users could only route to favorites, coordinates or map points. The weekly
offline build already reads the Geofabrik Italy PBF and already ships one extra payload per
regional ZIP (the fuel inventory).

## Decision

Ship a street and locality index derived from the same OSM snapshot in every regional
package, and search it on the device only while the backend is unreachable.

- **Extraction.** `compass-etl offline-streets` (pyosmium, already a backend dependency)
  writes `streets.tsv` into the active `/osm-cache` snapshot directory, tagged with the PBF
  SHA-256 from `source.json`; it is reused when already current. The scheduler runs it after
  the Geofabrik refresh and before the offline build. The builder resolves the snapshot
  before the graph build and refuses an index for another PBF.
- **Content.** Named drivable/residential/pedestrian/service ways, grouped by normalized
  name and comune (admin level 8) and merged into connected chains; `place=city|town|
  village|hamlet|suburb|quarter` nodes; comuni without such a node at their label node.
  Comune and province (admin level 6 `ref`) are assigned by point-in-polygon over the
  boundary segments (even-odd rule, no ring assembly, no new dependency). No house numbers,
  no POIs.
  Same-name pieces of one comune whose ends lie within 250 m are one street (dual
  carriageways, roundabouts, squares drawn as several ways); a piece that still starts within
  250 m of a written street is dropped. `name:it` is the displayed name when present, and the
  local (for example bilingual) `name` stays searchable as an alias.
- **Street point.** A street resolves to its start: the end of the merged chain closest
  to the comune centre (label node, same-named place node, or boundary box centre). This
  follows the usual Italian house-numbering origin and is an approximation, not an address.
- **Format.** A line-oriented UTF-8 TSV (`C` comuni, `L` localities, `S` streets) so the
  splitter and Android stream it without a document tree. The splitter keeps the rows inside
  each region's bounds and renumbers the comuni; the manifest gains `streetIndex`
  (`bytes`, `sha256`, at most 64 MiB) and the ZIP a `streets.tsv` member after the fuel
  inventory. The builder's export probe verifies its digest.
- **Android.** Import verifies size and SHA-256, validates every row against the package
  bounds and writes a pre-normalized `streets.search` file next to the graph. Queries stream
  the files of the installed areas line by line (constant memory, no SQLite, no new
  dependency): every non-numeric query word must start a word of the name, an alias or the
  comune; results rank exact name, name prefix, whole words, prefixes, then alias/comune
  matches; within a tier more query words in the name win, then localities, then distance to
  the existing search bias. Overlapping areas are deduplicated by OSM id, and equal labels
  within 3 km are shown once. A selected result carries its coordinate and needs no provider
  resolution. Along-route search, Google pagination and coordinate-only confirmation still
  require the server. The search screen states that the search is local, covers only streets
  and localities of the downloaded areas, has no POIs and that streets lead to their start.

## Consequences

- Packages grow by an estimated few MiB compressed per region; the ETL job holds the OSM
  snapshot lock while indexing once a week. pyosmium's `IdFilter` uses a dense bitmap over
  the node-id range (about 1.6 GiB for Italy); the job is expected to peak near 3 GiB, within
  the 4 GiB `ETL_MEMORY` default.
- **Compatibility.** Android clients before 0.37.0 decode the manifest strictly and reject
  packages that carry `streetIndex`; their installed areas stay usable but updates fail.
  Release Android 0.37.0 before deploying the backend/tools that publish the index. Packages
  without the index remain valid on new clients, which then keep the old offline behavior.
- Server-side search is unchanged; offline results never replace Google results while the
  server is reachable. ODbL attribution is shown with offline results.
- Rollback: deploy the previous tools; packages without `streetIndex` are accepted by every
  client.
