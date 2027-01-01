# Compass API v1

The runtime contract is [openapi.json](openapi.json). All distances are metres, durations seconds,
timestamps ISO 8601, and CNG prices explicit unit prices (normally EUR/kg). Unknown request fields
are rejected. Errors use `{"code":"...","message":"..."}` except dependency-state health responses.

`GET /api/v1/system/version` requires the existing API authentication and returns
`backend_version` (SemVer) and `api_version` (currently `v1`). The contract version is
independent of the Android build, database migration revision and offline datasets.
See [backend release compatibility](backend-release.md#compatibility).

## Alternative fuel stations

All fuel-station operations keep the existing v1 paths and accept optional
`fuel_type` (`cng`, `lpg`, `gasoline` or `diesel`, default `cng`). GET station detail uses a query
parameter. POST operations use the body for corridor, detour and ranked
candidates, predictive stops, and selected-stop or itinerary routing. Legacy
`*_cng_*` keys and leg kinds stay on the wire and refer to the requested fuel.
Distances and autonomy remain unchanged. Current CNG prices use `kg` and the
other prices use `l`; ranking never compares them across fuels.

Gasoline and diesel stations are far more numerous, so their requests differ in
four ways. CNG and LPG requests and responses are unchanged.

- Corridor, detour and ranked candidates may omit `effective_cng_range_km`. The
  corridor then uses its maximum width, and `corridor.effective_cng_range_km` and
  `corridor.uncapped_radius_km` are null. Without
  `estimated_remaining_cng_range_km` no candidate is verified as reachable.
- The corridor is at most 15 km wide on each side
  (`LIQUID_CORRIDOR_MAXIMUM_RADIUS_KM`). Candidates are spread along the whole
  route instead of being the nearest ones to it.
- Predictive stops can return `suggestion_state` `search_incomplete`: no
  plan was found, but the search was bounded and cannot exclude one. The other
  failure states are returned only when they are proven.
- The gasoline fallback fields are rejected: they describe a reserve fuel.

A backend older than this change answers 422 to `gasoline` and `diesel`.

`GET /api/v1/fuel/stations` accepts latitude, longitude, a radius of 100 to
100,000 metres, an optional station text filter, `fuel_type` and a bounded
result limit. It returns nearby active MIMIT stations with a current price
snapshot if available. The response includes the product and unit. This
endpoint uses the existing API authentication and request budgets.

## Ordinary stops along a selected route

`POST /api/v1/places/search-along-route` is reserved for the explicit
`ADD_STOP_ALONG_ROUTE` intent. The request carries a route ID/revision, ordered waypoints, one E6
polyline per selected Valhalla leg, baseline/current durations and the cumulative added-time budget.
A missing route returns `route_required`; obsolete contexts are never reused. The response reports
`route_biased`, `route_time_filtered` or `global_specific`, the route fingerprint, normalized Google
results and an optional opaque pagination cursor. Result fields distinguish marginal added time,
total added time, the nullable time-budget outcome and the evaluated `insertion_leg_index`.

Generic queries are Search Along Route candidates verified through full Valhalla waypoint routes;
the candidate is inserted into the route leg nearest its geometry instead of always after the last
existing stop. Existing itinerary coordinates are not proposed again. No query-specific category
filter is applied: all generic terms follow the same provider and Valhalla pipeline. Only eligible
candidates are returned,
ordered by marginal added seconds. Specific queries (and an
ambiguous query explicitly submitted with `full_search=true`) may return over-budget or unverified
results so that the route-preview confirmation is an informed override. Default bounded evaluation:
10 candidates, 20 seconds total, up to two recovery calls shared between provider pagination and
route-segment retries, target of three eligible results.

`POST /api/v1/places/search-along-route/resolve` resolves only a result retained in the same
transient owner/session/query/route context. It returns text for the mapless selection flow and a
separate neutral map target. Search does not modify the itinerary; Android asks the existing
Valhalla multi-waypoint endpoint for one preview after selection and commits it only on confirmation.

`GET /api/v1/places/search-along-route/metrics` exposes aggregate calls, latency, errors, result
count, stale-response discards and successful resolutions without query, Place ID or polyline labels.

## Authentication

Send a Keycloak access token as `Authorization: Bearer <access-token>` over HTTPS. The backend validates issuer, signature, audience, client, scope and roles. Use `GET /api/v1/auth/check` to verify an authorized session. Missing or invalid credentials produce 401. Insufficient privileges produce 403. Liveness is public; readiness requires an administrator.

## Place search

```http
GET /api/v1/places/search?q=Duomo%20di%20Milano&limit=8&language=it
```

The endpoint accepts addresses, cities/localities, POI/business/place names and decimal coordinate
pairs. Text is resolved by the configured server-side `PlaceSearchProvider`; Android never talks to
that provider directly. Coordinate input such as `45.4642, 9.19` is normalized locally even when
external geocoding is disabled. For a street address, put the civic in its own comma-separated
segment: `Via Cappafredda, 12, Roverchiara`. Only that explicit segment is interpreted as a civic,
so route numbers such as `SS 434` are not mistaken for house numbers.

Each result contains `display_name`, nullable normalized `address`, `location`, `kind` (`address`,
`locality`, `poi`, `coordinate` or `unknown`), optional `category`/`poi_name`, and provider identity.
The top-level `cacheable` flag tells clients whether that result ordering may be persisted.
Provider outages return `503 search_unavailable`; invalid upstream data returns
`502 search_provider_error` without raw provider details.

With `GEOCODING_PROVIDER=nominatim_google`, all returned records and coordinates still come from
Nominatim. Google Places API (New) is queried concurrently and used only during the request to
corroborate POI name/proximity or exact civic/street/locality/proximity. Explicitly conflicting
civics are omitted. Google failures degrade to query-ranked Nominatim output and emit a bounded
warning without credentials. Because Google can influence ordering, these responses have
`cacheable=false`; Google text, coordinates and identifiers are never returned or stored.

The endpoint above is retained for the dormant legacy adapter. The Android destination
flow uses the authenticated endpoints below while `GEOCODING_PROVIDER=none`.

```http
POST /api/v1/destinations/suggest
POST /api/v1/destinations/resolve
POST /api/v1/destinations/locate
GET /api/v1/destinations/metrics
```

`suggest` requires an explicit `intent` (`ORIGIN_SEARCH` or `DESTINATION_SEARCH`) and accepts
`query`, a Compass UUID-v4 `session_id`, monotonically increasing `revision`, `operation`, language
and optional location/bias context. `operation=autocomplete` returns at most five predictions while
typing; `operation=text_search` performs the explicit full search and returns at most ten selected
results. When a valid current location is present Compass orders known geodesic distances ascending,
uses provider rank for ties and places unknown distances last. `resolve` accepts a suggestion's
session, revision, provider and
`provider_ref`; it returns a text-capable `selection` plus a separate `navigation_target` containing
only WGS84 `location`, optional Place ID and the literal map label `Destinazione selezionata`.
`place_names: false` is accepted with `operation=text_search`. The server then asks Google only for Place IDs
and coordinates: `title` is empty, `kind` is `unknown`, and `resolve` returns no address. The client shows
each place with Places UI Kit ([ADR 0047](adr/0047-places-ui-kit.md)). `/places/search-along-route` accepts
the same field. It defaults to `true`.

`locate` accepts only `provider` and `provider_ref` and returns them with the current WGS84 `location`,
without name or address. Clients use it to renew the expired coordinates of a favorite chosen from a
search. Each call is a billable Place Details request.
Errors distinguish `rate_limited`, `place_not_found`, `destination_unresolvable`, `stale_selection`,
`search_provider_error` and `search_unavailable`.

The admin-only metrics endpoint exposes aggregate operation counts, total latency and lifecycle counters. It
never exposes query, coordinate or Place-ID labels; `tomtom_destination_calls` must remain zero for
the Google-only gate.

## Station detail

```http
GET /api/v1/cng/stations/43690?arrival_at=2026-08-30T10%3A19%3A11%2B02%3A00
```

Representative response (values are illustrative; source timestamps remain live data):

```json
{
  "mimit_station_id": "43690",
  "name": "S.ZENONE OVEST",
  "address": "A1 km 15",
  "municipality": "SAN ZENONE AL LAMBRO",
  "province": "MI",
  "brand": "Enilive",
  "manager": null,
  "station_type": "Autostradale",
  "is_active": true,
  "location": {"latitude": 45.321004, "longitude": 9.376063, "source": "mimit"},
  "source_observed_at": "2026-08-29T06:00:00Z",
  "updated_at": "2026-08-29T06:10:00Z",
  "price_reference_at": "2026-08-30T10:19:11+02:00",
  "current_cng_prices": [{"fuel_type": "cng", "unit_price": 1.599, "currency": "EUR", "unit": "kg", "service_mode": "served", "observed_at": "2026-08-29T04:00:00Z", "ingested_at": "2026-08-29T06:00:00Z", "source_name": "mimit", "age_seconds": 101951, "freshness_state": "fresh"}],
  "osm": {"osm_type": "node", "osm_id": 123, "name": "San Zenone Ovest", "opening_hours": "24/7", "phone": null, "brand": "Enilive", "operator": null, "source_observed_at": "2026-08-29T05:00:00Z", "match_method": "proximity_v1", "confidence": 0.95, "distance_meters": 4.2, "is_manual": false},
  "opening_at_arrival": {"status": "evaluated", "evaluation": {"state": "open", "validation": "valid", "opening_hours": "24/7", "source": "osm", "source_confidence": 0.95, "evaluated_at": "2026-08-30T10:19:11+02:00", "timezone": "Europe/Rome", "next_change_at": null, "comment": null, "warnings": []}}
}
```
Without `arrival_at`, `opening_at_arrival.status` is `not_requested`; missing hours evaluate
`unknown`, never open.

## Route through a selected CNG stop

```http
POST /api/v1/routes/with-cng-stop
Content-Type: application/json

{"origin":{"latitude":45.4642,"longitude":9.19},"destination":{"latitude":44.4949,"longitude":11.3426},"mimit_station_id":"43690"}
```

Representative response shape:

```json
{
  "selected_stop": {"mimit_station_id": "43690", "name": "S.ZENONE OVEST", "municipality": "SAN ZENONE AL LAMBRO", "province": "MI", "location": {"latitude": 45.321004, "longitude": 9.376063}},
  "distance_meters": 210930,
  "duration_seconds": 6839,
  "legs": [
    {"kind": "origin_to_cng_station", "origin": {"latitude": 45.4642, "longitude": 9.19}, "destination": {"latitude": 45.321004, "longitude": 9.376063}, "distance_meters": 23106, "duration_seconds": 1151, "geometry": {"format": "polyline6", "encoded_polyline": "..."}, "maneuvers": []},
    {"kind": "cng_station_to_destination", "origin": {"latitude": 45.321004, "longitude": 9.376063}, "destination": {"latitude": 44.4949, "longitude": 11.3426}, "distance_meters": 187824, "duration_seconds": 5688, "geometry": {"format": "polyline6", "encoded_polyline": "..."}, "maneuvers": []}
  ],
  "provider": "valhalla"
}
```

Real successful legs contain one or more maneuvers. The abbreviated empty arrays above keep the
example readable; OpenAPI defines every maneuver field.

Maneuvers preserve provider-backed junction guidance instead of requiring clients to parse
localized instructions. Nullable `sign` contains `exit_number_elements`, `exit_branch_elements`,
`exit_toward_elements` and `exit_name_elements`; every element has `text` plus nullable
`consecutive_count`. Nullable `roundabout_exit_count` carries Valhalla's structured exit ordinal.
Absent data remains null. These fields are identical on base routes and every CNG route leg.

Every route response also contains `navigation`. `duration_seconds` remains driving time for
backwards compatibility and for Valhalla cost comparisons. `navigation.total_trip_duration_seconds`
adds `CNG_REFUEL_DWELL_SECONDS` for every CNG stop (1,200 seconds by default), while
`navigation.total_refueling_dwell_seconds` exposes that non-driving component explicitly. Route
IDs are derived from the returned geometry and ordered fuel-stop IDs; they change when the route or
fuel plan changes. Selected stops expose `expected_arrival_at` and `dwell_time_seconds`.

Route requests optionally accept `origin_heading_degrees` in `[0, 360)` together with
`origin_heading_tolerance_degrees` in `[0, 180]`. Compass uses these fields only for a moving
off-route recalculation; the Valhalla adapter adds `heading` and `heading_tolerance` to the origin
location and never to the destination or intermediate stops. Supplying a tolerance without a
heading is rejected. Ordinary route creation omits both fields.

Every route-producing request, `/fuel/stations/nearest` and the along-route search context also accept
`optimize_for`: `time` (default), `distance` or `consumption`. It applies to cars only; pedestrian and
bicycle requests ignore it. Station matrices and refuelling plans use the same objective, but still limit
detours and rank stations by time. `consumption` is an estimate that ignores gradients
([ADR 0045](adr/0045-route-objectives.md)). Durations always describe the returned route.

Every route-producing request also accepts `allow_highways` (default `true`). When it is `false`,
Compass sends Valhalla both the hard motorway exclusion and a zero highway preference, then rejects
any provider response whose leg summary still reports motorway use. The same policy is propagated
through ordinary-waypoint search, CNG candidate matrices, predictive planning and route
recalculation. Route and route-leg responses expose `uses_highways`, derived from Valhalla's leg
summaries, so clients can ask for an explicit confirmation only when the selected route actually
contains a motorway.

Base routes and ordinary intermediate-waypoint routes accept `costing="auto"` (default) or
`costing="pedestrian"` or `costing="bicycle"`. Walking/cycling requests do not use live automotive
motorway policy or
graph speed-limit enrichment. CNG corridor, candidate, selected-station and predictive-planning
operations remain strictly `auto`: fuel-range semantics do not apply to walking or cycling.
The selected costing is also accepted in along-route search context and used to verify stop detours;
it participates in the route fingerprint so search results cannot be reused across travel modes.
Cycling uses the existing Valhalla bicycle profile (default hybrid/city bicycle); distance, duration
and maneuvers come from its graph, not from rescaling a driving route. The compatibility fields
named `driving_duration_seconds` denote travel duration for the requested mode.

## Route through ordinary intermediate waypoints

`POST /api/v1/routes/with-intermediate-stops` accepts WGS84 departure, one to eight ordered ordinary
waypoints and destination. It asks the existing Valhalla adapter for one waypoint route and returns
one sequenced leg more than the stop count. The outer kinds are `origin_to_intermediate_stop` and
`intermediate_stop_to_destination`; inner legs are `intermediate_stop_to_intermediate_stop`.
Navigation timing has `refueling_stop_count=0` and no added dwell. The singular endpoint remains for older clients.

```json
{
  "origin": {"latitude": 45.4642, "longitude": 9.19},
  "intermediate_stops": [
    {"latitude": 45.4384, "longitude": 10.9916},
    {"latitude": 45.5416, "longitude": 10.2118}
  ],
  "destination": {"latitude": 45.0703, "longitude": 7.6869},
  "costing": "auto",
  "language": "it-IT"
}
```

The endpoint returns route costs; it does not decide the Android search corridor. Android first
calculates the direct route and compares its duration with the waypoint route. The accepted maximum
added driving time defaults to one third of the direct route duration. Search Along Route only
biases Google results to the selected route; the final eligibility decision is the like-for-like
Valhalla duration comparison after the user selects a result. A point explicitly selected on the
map is not rejected by that search budget.

`POST /api/v1/cng/ranked-candidates` and `POST /api/v1/cng/predictive-candidates` also accept an
optional ordered `intermediate_stops` array (zero to eight WGS84 coordinates). When present,
Compass asks Valhalla for the waypoint itinerary first and uses its joined E6 geometry, distance
and duration as the authoritative corridor and range context. Each candidate is assigned to the
mandatory route leg containing its projection. Origin-to-station, station-to-destination and
station-to-station costs include the intervening user waypoints, so reachability and reserve checks
cannot shortcut a manual stop. Every predictive itinerary stop exposes `insertion_leg_index`, the
zero-based user-route leg where the client must insert it before the final mixed-waypoint reroute.
The field is omitted by older clients and therefore remains backwards compatible.

The ranked-candidate request also accepts optional `estimated_remaining_cng_range_km`. When it is
present, Compass excludes every candidate whose road-network distance from the route origin is
greater than that inclusive limit. This check runs after the routing matrix: route-corridor
distance remains only a spatial prefilter, while `maximum_detour_minutes` remains an independent
extra-travel-time constraint. `network_evaluation.excluded_by_range_count` reports this pruning
separately from `excluded_by_detour_count`.

Candidate detour time and extra distance use a direct origin-to-destination comparison cell from
the same Valhalla matrix request as the origin-to-station cells. This keeps the base and constrained
costs on the same routing algorithm, nominal speed model. The `/route` result remains
authoritative for preview geometry and maneuvers, but is not mixed arithmetically with matrix costs.

## Route through a predictive CNG itinerary

`POST /api/v1/routes/with-cng-itinerary` accepts the ordered official MIMIT IDs produced by the
predictive planner plus the same full, remaining and reserve ranges. It resolves all stops in one
database query, asks Valhalla for one multi-waypoint route, and independently rechecks every actual
road leg before returning it. An itinerary contains between 1 and 32 unique official station IDs.

```json
{
  "origin": {"latitude": 45.4642, "longitude": 9.19},
  "destination": {"latitude": 44.4949, "longitude": 11.3426},
  "mimit_station_ids": ["43690", "3473", "3618"],
  "effective_cng_range_km": 100,
  "estimated_remaining_cng_range_km": 65,
  "reserve_cng_range_km": 30
}
```

The first leg may consume at most `remaining - reserve`; every leg after a refuelling stop may
consume at most `effective - reserve`. The response contains `selected_stops`, one more `legs` item
than stops, range arithmetic on each leg and
`range_validation=all_legs_preserve_reserve`. If Valhalla's actual multi-waypoint route violates
the reserve, the API returns HTTP 409 with `code=cng_itinerary_out_of_range` instead of presenting
an unsafe route. The response total is the sum of those validated legs, avoiding cumulative
rounding drift between Valhalla's independently serialized trip and leg summaries.

## Predictive CNG candidates

```http
POST /api/v1/cng/predictive-candidates
Content-Type: application/json

{
  "origin": {"latitude": 45.4642, "longitude": 9.19},
  "destination": {"latitude": 44.4949, "longitude": 11.3426},
  "effective_cng_range_km": 300,
  "estimated_remaining_cng_range_km": 120,
  "reserve_cng_range_km": 30,
  "estimated_remaining_gasoline_range_km": 200,
  "reserve_gasoline_range_km": 30,
  "maximum_detour_minutes": 10,
  "departure_at": "2026-08-30T10:00:00+02:00",
  "excluded_mimit_station_ids": []
}
```

The remaining range is a caller estimate at `origin`, not vehicle telemetry. Usable range is
`estimated_remaining_cng_range_km - reserve_cng_range_km`. Candidate reachability uses road distance
from that origin; straight-line corridor distance is only a prefilter.

The response stage is `predictive_ranking` and `suggestion_state` is one of:

- `not_needed`: destination is within usable range; station/matrix/enrichment work is skipped;
- `suggested`: `itinerary` contains a complete ordered reserve-preserving chain from origin to
  destination; `candidates` exposes exactly its ranked first stop for compatibility/explanation;
- `gasoline_fallback`: no complete CNG itinerary exists, but the direct route is reachable by
  consuming CNG only down to its reserve and then gasoline only down to its separate reserve;
- `no_reachable_station`: no eligible station is reachable before reserve;
- `no_eligible_station`: reachable stations exist, but none survives opening/availability policy;
- `no_complete_itinerary`: a safe first stop exists, but no complete chain reaches the destination.

The itinerary assumes `full_effective_range_after_each_stop`. Its first leg starts with the supplied
remaining range; subsequent legs start with the effective full range. Each stop and the destination
leg expose road distance, ETA, remaining range and non-negative reserve margin. Stops also expose
opening state at their own ETA, price/freshness and contact enrichment. `range_basis` exposes the
input arithmetic, remaining road distance, shortfall, `remaining_route_origin=request_origin`,
`consumption_model=caller_estimated_remaining_range`.
`reachability_evaluation` and the existing spatial/network/ranking metrics make all pruning stages
auditable. The exact required fields and nested schemas are authoritative in
[openapi.json](openapi.json).

During an explicit in-navigation replacement, Android sends the unavailable station and all prior
session exclusions in `excluded_mimit_station_ids`. The list accepts at most 32 distinct numeric
official IDs. Compass removes them in the PostGIS corridor query before applying the candidate
limit or calling Valhalla matrices, and echoes the applied list in the response. A strict client
must verify that echo before accepting the replacement plan.

Each itinerary stop also exposes its configured `dwell_time_seconds`. Later station ETAs and their
opening-hours evaluations include dwell at all previous stops. The itinerary's
`total_duration_seconds` remains driving time; `total_refueling_dwell_seconds` is the stop sum and
`total_trip_duration_seconds` is their total.

The two gasoline fields are optional but must be supplied together. They are caller estimates, not
telemetry. `gasoline_fallback` never outranks an available complete CNG itinerary and does not assume
a gasoline refuelling stop. Its metrics expose usable gasoline range, estimated gasoline required on
the direct route and the remaining margin at destination. If gasoline is absent or insufficient,
the original CNG failure state is preserved.

### Reserve fuel of a gas vehicle

A `cng` or `lpg` request may include `mixed_fuel` instead of the two gasoline fields:

```json
"mixed_fuel": {
  "fuel_type": "diesel",
  "estimated_remaining_range_km": 60,
  "reserve_range_km": 30,
  "full_range_km": 500,
  "refuel_intermediate_stop_indexes": [0]
}
```

- `fuel_type` is `gasoline` or `diesel`. The residual range may be zero.
- `full_range_km` is optional. Without it Compass uses only the residual range and proposes no stop
  for this fuel.
- `refuel_intermediate_stop_indexes` lists the `intermediate_stops` where the driver fills this
  tank. It requires `full_range_km`.
- `estimated_remaining_cng_range_km` may equal the reserve when no usable gas is left.

Only these responses contain `mixed_fuel_plan`, because released clients reject unknown fields.
`suggestion_state` is `mixed_fuel` when gas alone is not enough and a plan was found; `itinerary`
is then null and `candidates` is empty. The plan is a proposal for the driver, never an automatic
change. Its `stops` can be empty when the residual fuel completes the trip. Each stop has its
`fuel_type`, and two consecutive stops with the same station buy both fuels there. Every `leg`
reports the ranges of both tanks and the distance driven on the reserve fuel. When no plan is found,
the failure states cover both fuels and `search_incomplete` means that a limit prevents a definite
answer. The search order is described in [ADR 0040](adr/0040-gasoline-and-diesel.md#mixed-plan).

A backend older than this change answers 422 to `mixed_fuel`.

## Data freshness

```http
GET /api/v1/data-freshness
```

```json
{
  "evaluated_at": "2026-08-29T06:00:00Z",
  "overall_state": "degraded",
  "sources": [
    {"source_name": "mimit_cng", "state": "stale", "source_observed_at": "2026-08-25T06:00:00Z", "completed_at": "2026-08-27T05:39:20Z", "age_seconds": 345600, "freshness_threshold_seconds": 172800},
    {"source_name": "osm_cng", "state": "fresh", "source_observed_at": "2026-08-27T05:43:42Z", "completed_at": "2026-08-27T05:46:20Z", "age_seconds": 173778, "freshness_threshold_seconds": 604800},
    {"source_name": "reconciliation", "state": "fresh", "source_observed_at": "2026-08-27T06:40:00Z", "completed_at": "2026-08-27T06:40:00Z", "age_seconds": 170400, "freshness_threshold_seconds": 172800}
  ]
}
```

## Error examples

```json
{"code":"station_not_found","message":"The CNG station was not found."}
```

```json
{"code":"station_location_unavailable","message":"The CNG station has no usable location."}
```

```json
{"code":"invalid_request","message":"The request payload is invalid."}
```

### Route speed-limit profile

Every base route response includes `speed_limits` and nullable `speed_limit_source`. Each profile
entry contains `begin_shape_index`, exclusive `end_shape_index`, and `speed_limit_kph`. A source of
`valhalla_graph` means Compass successfully walked the returned polyline through Valhalla
`/trace_attributes`; an empty profile can still mean the graph has no numeric limit on those edges.
If enrichment is disabled, unavailable or malformed, the source is `null`, the list is empty, and
the otherwise valid route remains available. The same fields exist on every selected-stop and
predictive-itinerary leg. Values `0` (unknown) and `255` (unlimited) are never serialized as numeric
limits.

## Enforcement snapshots

`GET /api/v1/enforcement/map-package?latitude=45&longitude=9&radius_meters=2000`
returns up to 200 controls with source metadata and current directed-road association evidence.
Radius is bounded to 100–10000 meters. Source/graph version changes suppress obsolete geometry;
a graph replacement during the request produces HTTP 503. Every record retains
`alert_eligible=false`; this contract is not a vehicle-approach decision. See the
[contract, limits and server check](enforcement.md#snapshots).

### Vehicle approach warnings

`POST /api/v1/enforcement/approach` uses the authenticated `RoadContextRequest` trace schema.
It returns `state` (`approach`, `none`, `uncertain`), `reason`, nullable `graph_identity`,
`observed_at` (UTC evaluation time) and nullable `alert`. An alert includes source/physical IDs,
kind, directed OSM way, optional km/h limit, road distance in meters, polyline6 approach geometry
and target coordinates. Inventory/package `alert_eligible=false` remains unchanged: only this
vehicle-specific check supplies approach evidence. The endpoint makes no persistence changes.
Responses use `Cache-Control: no-store`; failures return 503 `enforcement_approach_unavailable`.
See [eligibility, timing and offline limits](enforcement.md#approaches).

## Offline routing packages

These authenticated endpoints remain available for older clients. Current Android clients
use the [public catalog](offline-routing.md#catalog-and-device-acceptance).

`GET /api/v1/offline-routing/packages` returns the latest complete publication with
`graph_family`, `created_at`, and `packages` (area, geographic label, filename, bytes, SHA-256).
Before the first publication the two metadata fields are null and the list is empty.
`GET /api/v1/offline-routing/packages/{filename}` streams an authenticated ZIP; supports
HTTP Range / If-Range and uses its SHA-256 as ETag. Filenames are selected from retained
complete-set manifests only. Missing/expired files return `offline_package_not_found` (404);
a damaged catalog returns `offline_catalog_unavailable` (503). Both use the standard
code/message error shape. See OpenAPI and the offline-routing deployment/acceptance guide.

## Ranking diagnostics

Compare sanitized JSON responses from identical ranked candidate requests, first
with defaults and then with `include_closed=true`. Keep captures outside Git.

```bash
python scripts/validate-ranking.py --default "$DEFAULT_JSON" --with-closed "$CLOSED_JSON" --openapi docs/openapi.json
```

Add `--require-closed` for a known closed-at-arrival scenario. Use the checked-in
schema because production disables schema discovery.

For direct, waypoint, manual CNG and predictive itinerary routes, run
`python scripts/validate-route.py "$ROUTE_JSON" "$ITINERARY_JSON"` in the project virtual
environment. Supply one or more successful response bodies from the same API revision.
The check uses current response models, route identity, driving and dwell totals and
stop arrival times. Keep real captures private. For predictive trips separately confirm
reserve on each leg, the no-stop case and refusal when no feasible chain exists.
