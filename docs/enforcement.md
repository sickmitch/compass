# Enforcement

## Inventory

The importer reuses the existing bounded Overpass downloader, country configuration,
timeouts and Docker ETL image. Fixed camera nodes and maxspeed/average_speed relations
retain original tags and resolved members. Source-qualified identities permit a future MIT
adapter; MIT schema, licensing and availability are not yet verified. Nearby features are
not merged by distance; node/relation duplicates representing one device remain distinct
source records until semantic association, and must not produce duplicate driving alerts.
Unknown direction/speed stays null. Numeric direction is source metadata, not a verified
Valhalla travel direction. A Tutor relation is not converted to a straight-line section.

Imports are transactional, same-scope locked and content-hashed. Empty/explicitly partial
Overpass responses fail without modifying inventory. Complete changed snapshots retire
absent records in the imported scope. --input-file MUST be a complete extraction for the
configured country, never an arbitrary subset. Identical content reuses its import ID and
original fetch timestamp. Fetch time is not an observation of camera operational status.

GET /api/v1/enforcement accepts latitude, longitude and radius_meters (100–10000), returns
at most 500 records plus a truncation flag and OSM attribution. Geography/GiST supports
bounded spatial queries. Every item remains association_state=unmatched and
alert_eligible=false; inventory proximity must not be used to issue directional warnings.

## Licensing

[OSM camera semantics](https://wiki.openstreetmap.org/wiki/Tag:highway%3Dspeed_camera),
[enforcement relations](https://wiki.openstreetmap.org/wiki/Relation:enforcement).
OSM provenance and contributor attribution are preserved. Offline distribution must retain
[ODbL attribution and derived-database obligations](https://www.openstreetmap.org/copyright).
MIT must remain a separately licensed source; no MIT compliance is claimed.

## Fix for unresolved OSM relations (0004)

A single enforcement relation with no directly resolved device/from/to point no longer
aborts an otherwise valid extraction. These records (and invalid coordinates) are stored
in enforcement_imports.rejected with source key, reason and original/resolved membership.
No centroid, nearby camera or invented directed geometry is substituted. Existing valid
controls with rejected source keys retain their prior location and fetched timestamp;
missing records elsewhere still retire normally. Missing/invalid records are not new alerts. Empty, all-unusable and explicitly partial responses fail before writes.

## Associations

The import first requests controls and their members, then requests highway ways containing
explicit from/to nodes in sequential batches of at most 200 node IDs. It stores their node
order/geometry as source evidence. It does not search roads by camera proximity.
Standalone camera-facing direction is NOT treated as vehicle travel direction.

The association job supports relations with exactly one from and one to node, present once
on exactly one common highway way. Their order determines forward/reverse traversal. Missing
or multiple endpoints, ambiguous shared ways, closed-way ambiguity, missing geometry and
multi-way sections remain explicitly unmatched/ambiguous. Standalone nodes remain
unknown_direction; direction tags are preserved for display/provenance only.

Valhalla edge_walk must accept the actual OSM shape, with no nearest-road fallback. Every
returned edge must reference the expected OSM way and forward flag. Graph IDs, network lengths
and geometry must be valid; matched endpoints must be within 10 m of source endpoints.
A matched result stores the directed edge sequence and network distance, not Euclidean section
length. Source geometry is capped at 512 points, output at 512 edges/5000 shape points and 50 km.
This establishes a conservative association for the supported subset, not universal coverage.

Migration 0005 stores import ID, Valhalla version/tileset timestamp, state, reason, evidence
and match time. The job checks graph identity before and after processing, aborting publication
if it changed. It also locks/checks each source row before writing so concurrent reimports
cannot publish evidence against a different source version. One failed provider call aborts
the batch; no partial batch is published. Non-walkable geometry is recorded as unmatched.
The default batch limit is 100 (maximum 1000); requests are sequential with a reused client.
Relations run before standalone nodes. Repeated jobs skip records current for source+graph.

GET /api/v1/enforcement/association?source_key=osm:relation:ID checks the serving graph and
source import before exposing evidence. Changed versions return stale with empty evidence.
The inventory and association endpoints expose evidence only. Deduplicate warnings
by passage and direction while preserving opposite from/to associations.
Tutor section tracking would require matched road distance, monotonic timing and
invalidation after GPS gaps or deviations.

## Acquisition failure and legacy data

Only transient HTTP 429/502/503/504 and selected transport failures are retried, at most three
attempts per request with 10/30-second backoff. Retry-After is respected up to 120 seconds;
a longer or invalid server delay aborts instead of retrying too early. No parallel requests
or automatic rotation across public instances is used. The configured OVERPASS_URL,
HTTP_TIMEOUT_SECONDS and OVERPASS_MAX_DOWNLOAD_BYTES remain applicable; the byte budget
covers all successful batch responses together and the combined catalog.

A failed batch, invalid JSON or Overpass remark aborts acquisition before opening the importer
transaction. Previously imported controls and associations remain in the database. Smaller
queries/retries mitigate transient failures; they do not guarantee public provider availability.
The final fetched_at is acquisition completion time; runtime timestamps are excluded from the
combined content hash so identical inventories remain idempotent.

Relations from legacy imports without the road_ways key are reported as missing_source_geometry
with reason enriched_import_required, even if an old stored association said ambiguous.
The association job returns status=source_geometry_required, processed=0 and a missing count
without writing any associations until those legacy records are refreshed. A present but empty
road_ways list means enrichment was attempted but no supported topology was found; it is distinct
from a legacy import. Reimport changes source versions, allowing old associations to be processed
again automatically. No deletion or additional migration is needed for this repair.

Run association only after successful acquisition. Return the import JSON, association JSON and
diagnostic source_geometry/stored_states/API output. missing_source_geometry should be zero after
a complete reimport; matched is not guaranteed for unsupported or genuinely ambiguous topology.

## Road context

POST /api/v1/enforcement/road-context accepts 3–12 GPS points, each with latitude,
longitude, accuracy_meters and elapsed_seconds relative to the trace start. Maximum window
60 seconds, consecutive gaps <=10 seconds, finite coordinates and plausible movement.
Accuracy above 25 m or displacement below 20 m returns an explicit state without calling
Valhalla. Otherwise one map_snap trace_attributes request uses the existing lifecycle HTTP
pool, bounded search radius, selected attributes and a 10-second request timeout.
No GPS or request-body logging, no database writes and no external data-provider requests.

Matched points must all be direct matches (not interpolated), have valid edge indexes,
be within min(25 m, reported accuracy), and have no route discontinuities. Malformed provider
responses/timeouts return a machine-readable 503. Valid but unreliable matches are uncertain.
A candidate returns directed graph IDs, OSM way IDs, headings, optional forward direction,
optional limit and the last snapped point. It does NOT prove unique carriageway identity.
Graph IDs are returned as strings to avoid precision loss. They are request-scoped:
persistable=false, Cache-Control=no-store. There is no stable graph-version association yet;
they must not be cached as long-lived road identities across nightly graph replacement.

Inventory now includes physical_control_key. A fixed enforcement relation with exactly one
explicit node/device member shares the device node's key. Coordinates alone, from/to members,
Tutor relations and multiple-device relations never cause such aliasing. Original records
remain intact; conflicting speed/direction observations are not silently overwritten.

## Snapshots

For `GET /api/v1/enforcement/map-package`, authenticated query parameters are latitude, longitude, radius_meters (100–10000; default 2000).
The snapshot contains schema_version=1, graph_identity, generated_at, requested spatial extent,
controls, truncated and OSM/ODbL attribution. Existing inventory/association endpoints are unchanged.

Each control retains its source key, physical-device alias, source import ID, kind, location,
source-facing direction, optional limit, fetched_at and association state/reason. Different
relations sharing a device are not merged: opposite directed approaches must stay distinguishable.
`direction_degrees` describes source camera orientation, not a vehicle approach heading.

Only a matched association with the current source import AND graph identity contains a
directed_path: OSM way, from/to node IDs, forward flag, directed edge IDs, polyline6 geometry
and road-network length in meters. IDs are strings to preserve integer precision. Polylines
use 1e-6-degree latitude/longitude precision. The original raw OSM payload is not exposed.
Obsolete associations become stale with no path. Legacy geometry absence and malformed stored
proofs have explicit states; malformed evidence is not turned into a usable association.

One spatially indexed query joins controls to associations, outside the async event loop.
Results are ordered by distance/source key and capped at 200 records and 2 MB serialized JSON;
truncated=true means the returned set is incomplete. A package containing zero controls is not
proof that no enforcement exists in the area. There is no per-control Valhalla call.

Two internal Valhalla /status reads bracket the query/serialization. A graph change rejects the
entire response with 503 enforcement_graph_changed. Graph/DB failures return sanitized 503
errors, not an apparently empty successful snapshot. This endpoint never calls Overpass,
TomTom or another external provider and never writes database records.

The spatial basis is explicitly control_location: a long Tutor section intersecting the radius
may be omitted if its inventory anchor is outside. This is a local control snapshot, not a
complete routing graph or guaranteed route-wide warning package. Connecting sections to routes,
carriageway ambiguity resolution and graph-aware offline matching remain separate work.

Generated time is packaging time; fetched_at remains the source acquisition time. Neither
certifies that a camera is currently operational. Graph matching is verified at response time,
not indefinitely while offline. HTTP caching requires revalidation. An offline client
must retain attribution, version/source metadata and explicit incomplete/unknown coverage;
it must not treat cached graph IDs as current after a different graph version is observed.

## Approaches

Eligibility is intentionally narrower than displayed inventory: only current, matched,
single-OSM-way directional associations can produce an alert. The current import and graph must
agree with the stored proof. Unmatched/ambiguous controls and direction-unknown nodes remain map
icons. Do not infer that every visible camera will warn. Tutor alerts identify the **entry** of a
verified section; section tracking, exit handling and average-speed computation are not implemented
in Compass. MIT ingestion and multi-way associations remain pending.

## Backend

Authenticated `POST /api/v1/enforcement/approach` accepts the existing bounded GPS-trace contract:
3–12 points, increasing relative timestamps, at most 10 seconds between samples, no implausible
jumps. Approach checks additionally require accuracy within 12 m and at least 20 m displacement.
Stationary/poor fixes return `uncertain` before routing calls.

The API brackets processing with Valhalla graph identity checks, uses `trace_attributes` for
directed vehicle-road matching and verbose `locate` to inspect alternative roads. Heading-compatible
roads within max(10 m, twice reported accuracy) must agree on the matched OSM way and forward flag;
the matched edge must be present. Missing/incomplete evidence suppresses the alert. This conservative
check reduces parallel/opposite-road false positives; it is not a field-validated guarantee.

One spatial DB query selects at most 100 current controls within 1.5 km on that directed way.
The full imported source-way geometry extends the short matched control zone upstream. Distance
is measured along that shape, up to 1.2 km; fixed devices must project within 50 m of their verified
zone, while Tutor targets use its from-node. Duplicate-node loops are rejected. Conflicting limits
for the same physical device produce an unknown limit. The nearest eligible control is returned
with its short approach geometry. No import, write, new table, external provider or route-ETA
change occurs. The API returns `approach`, `none` or `uncertain`; failures use a generic 503 code.
Logs contain outcome/reason, never GPS traces, credentials or request bodies.

## Android

The app-scoped coordinator reuses existing locations and inventory cache. No extra GPS listener,
foreground service, dependency or permission is added. The existing navigation foreground service
updates it during guidance, including background navigation; free follow updates it only while
the map lifecycle is started. Six samples at least 10 m apart form a short in-memory trace.

Requests are limited to once per five seconds, with only one in flight, and only near a known
matched control with usable movement. Failure backoff doubles up to 60 seconds. GPS age >5 seconds,
accuracy >12 m, gaps >10 seconds, jumps, departure from the geometry, opposite direction, rerouting,
non-driving routes or a changed server/graph invalidate the approach. Delayed responses cannot
restore invalidated state. Active guidance additionally checks that the approach agrees with a
short window of the remaining planned route, including 150 m behind to accommodate request latency.

Prewarning distance is `clamp(speed_m_s * 15, 100, 600)`; stopped vehicles do not announce. The card
updates locally as GPS advances and disappears on passing/deviation/invalid evidence. A physical
control + way + direction receives one announcement per passage, independently of route IDs or
API refreshes. Muted passages are also consumed. Rearming requires at least two minutes and 1.5 km
separation; in-memory deduplication is bounded to 128 entries and does not survive process death.

Speech uses the existing Italian TTS/system media volume and transient ducking. During navigation
it shares the maneuver TTS instance; free follow owns a lifecycle-bound instance and respects the
voice default. The visual card is independent of mute. Actual audio focus/device behavior must be
tested on a phone.

During a transient network failure only the last verified in-memory approach can continue, for at
most 60 seconds and with uninterrupted reliable GPS on its geometry. An explicit negative response,
auth error or geometry/graph change clears it. Saved inventory alone cannot authorize a warning;
there is no fresh offline matching, full-route offline coverage or restart-persistent approach.

## Diagnostics

Run in `~/docker/compass` with active DB, API, graph and current enforcement associations.
Supply a short-lived account access token via stdin from a private file (mode 600, outside Git).
The scripts query loopback only. Never return tokens or raw traces.

```bash
for probe in associations road-context approach; do
  docker compose exec -T api python3 -c "$(cat "scripts/check-enforcement-$probe.py")" < "$COMPASS_TOKEN_FILE"
done
```

Check positive lengths and directed edges on matched samples. A graph change invalidates
old proofs until reassociation. A stationary trace should yield uncertain and invalid
timestamps should yield 422. Investigate zero matches without relaxing direction checks.
For acquisition and refresh see [scheduled updates](scheduled-updates.md).

## Device checks

Use a passenger or a stationary phone. Verify cached markers after restart within coverage,
expiry outside the area, no duplicate layers after theme/PiP changes and no per-fix requests.
Test ramps, parallel roads, tunnels, GPS interruption and opposite carriageways.

1. Base map: no persistent autovelox status label; camera icons and tap details remain.
2. Approach a **matched** camera on its carriageway with voice enabled: one spoken warning and
   a card with decreasing distance, a limit only if known. Repeat with A→B guidance; maneuver
   speech remains available and ETA is unchanged.
3. On the opposite carriageway/parallel street, or after turning away, no warning for that control.
   A route refresh must not repeat the same passage announcement. Muting suppresses speech only.
4. After an online approach has been verified, temporarily disconnect data while retaining GPS:
   that short corridor may continue; after expiry/GPS interruption no new warning is claimed.
5. Check light/dark theme and PiP for card visibility and unobstructed essential controls.

### Marker visibility

1. Open a known camera area in free follow and active guidance.
   Check a yellow camera with dark outline, clearly separated `Velox · 90 km/h` label,
   and preserved position on the road. Repeat in light theme and at different map tilts.
2. Tap the marker: existing limit/source details must open. In crowded areas labels may
   declutter, but the camera must remain visible from zoom 11 upwards.
3. On a verified directional approach, check a yellow distance/limit card and the existing
   voice warning. A map-only record must not generate an unverified automatic warning.
