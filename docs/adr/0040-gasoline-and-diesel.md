# ADR 0040: Gasoline and diesel as primary or reserve fuels

Status: Accepted. The data layer, the single-fuel API and planner, the Android primary fuels and
per-fuel stops, the backend mixed plan, the Android mixed proposal and the offline data are
implemented.

Extends [ADR 0034](0034-multifuel-stations-and-vehicle-profiles.md). Its reserve-fuel planner will
replace the fallback of [ADR 0016](0016-vehicle-profiles-and-gasoline-fallback.md).

## Context

A CNG or LPG vehicle also has a liquid-fuel tank, and some trips need it. Compass could only check
whether the residual gasoline covered the direct route. It had no gasoline stations. Drivers of
gasoline-only or diesel-only vehicles could not use fuel planning at all.

## Decision

- The primary fuel is CNG, LPG, gasoline or diesel. Only CNG and LPG vehicles have a reserve
  fuel, and it is either gasoline or diesel. Compass never proposes the other one.
- A reserve fuel enters a plan only when the primary fuel alone cannot solve it. The mixed plan is
  a proposal that the driver accepts or refuses.
- `gasoline` and `diesel` are stored with mask bits 4 and 8, in EUR per litre. A station keeps one
  row and one MIMIT ID whatever it sells.
- Only the ordinary MIMIT products `Benzina` and `Gasolio` are imported. Premium grades and HVO
  have other names and are ignored.
- A malformed liquid price row is skipped and counted. A malformed gas row still fails the
  import, as before.
- OSM evidence uses `fuel:octane_95` and `fuel:diesel`. A feature without a known fuel tag is not
  assigned a product. It was previously assumed to be CNG.
- A station that sells gas matches OSM features on its gas products only, and claims them before
  stations that sell only liquid fuels. Existing gas matches therefore do not change.
- The inventory inside the offline ZIP files stays limited to CNG and LPG, because installed
  clients reject an unknown product. Liquid fuels ship in a separate offline file.

## Search for gasoline and diesel

CNG and LPG keep their corridor query. Gasoline and diesel use another one, because thousands of
stations lie along a long route. The itinerary search is shared:

- The corridor query measures distance from short simplified pieces of the route, so the spatial
  index does most of the work.
- At most 200 candidates continue to routing. They are the nearest to the route in each of 40
  bands. A quarter of them is reserved for stations within the first usable range, otherwise a
  vehicle with little fuel could be told that no station is reachable.
- The itinerary search advances one stop at a time and requests road costs in blocks, only for the
  stations it leaves from. It returns the plan with the fewest stops, then the shortest duration.
  Arrivals at one station within 15 minutes of each other are merged.
- Explored labels and matrix calls have configurable limits. A limit yields `search_incomplete`.
  A failure is reported as definitive only if every relevant corridor station was considered and
  no merged arrival could have changed the outcome through opening hours.

On the Milan to Naples route with 18,000 points and 3,709 gasoline stations in the corridor, plans
with 1 to 13 stops took about one second and 10 to 19 matrix calls. Road costs were simulated, so
this excludes Valhalla response time, which still has to be measured on a real server.

CNG and LPG used an enumeration of every station sequence, without limits. It did not finish within
50 s for LPG on that route and blocked the API process meanwhile. They now use the shared search
with their original choice: among plans with the fewest stops, the one that reaches its last stop
first. Two differences remain. Merging arrivals can change a plan when opening hours refuse a
station. A search that reaches the label limit reports `no_complete_itinerary`, because released
clients reject `search_incomplete`. Merging per minute instead of 15 minutes was tested and
rejected: it reached the limit on trips that 15 minutes can plan.

## Measurements

Taken on 26 December 2026 with the MIMIT files of 25 December, the Geofabrik Italy extract of the
same period and a local PostGIS 3.5 on a developer machine.

| Measure | CNG and LPG | All four fuels |
| --- | --- | --- |
| Active stations | 5,110 | 21,599 |
| Imported price rows | 6,292 | 74,431 |
| OSM fuel features | 4,008 | 13,013 |
| MIMIT import | 3.3 s | 16.2 s |
| Reconciliation of new data | 8.2 to 15.5 s | 31.6 s |
| CNG corridor query, Milan to Naples, 50 km | 73 ms | 83 ms |
| LPG corridor query, same route | 174 ms | 182 ms |

The 3,226 OSM links of gas stations and the offline inventory of 5,084 stations were identical
before and after.

Of 11,521 OSM fuel stations with any gasoline tag, 11,179 use `fuel:octane_95`. Of 11,863 with any
diesel tag, 11,838 use `fuel:diesel`. After matching, 2,103 of 21,161 gasoline stations have
opening hours; the others stay unknown.

## Mixed plan

- `mixed_fuel` in a predictive request describes the reserve fuel: product, residual range, reserve
  and, optionally, full range. Without it the response keeps its previous fields and values.
- The vehicle burns gas down to its reserve, then the other fuel down to its own reserve. A stop
  refills only the fuel bought there. The residual range is the driver's estimate and may be zero.
- The gas-only search runs first and its result is final when it finds a plan. Otherwise the mixed
  search uses gas stops and the residual reserve fuel. It considers stops for the reserve fuel only
  when that also fails and the full range is known.
- Plans are ordered by fewer reserve-fuel stops, then fewer kilometres on that fuel, then shorter
  trip time including refuelling. Kilometres are compared as whole numbers: exact metres made the
  search add a stop to save a fraction of a metre.
- The driver's own reserve-fuel stop refills the tank when the request lists it, and its
  refuelling time then delays every later arrival. A stop for another liquid fuel is a waypoint.
- Both fuels at one station are two consecutive stops, each with its own refuelling time.
- The chosen trip is routed for real and driven again leg by leg. If that breaks a reserve or
  reaches a closed station, the answer is `search_incomplete`.
- Arrivals at a station are merged first and kept apart per 15 minutes only when nothing was found
  and a closed station may be the reason. When reserve-fuel stops are needed, a plan with a better
  order that depends on a later arrival can therefore be missed.
- The label limit is shared with the other searches. `MIXED_ITINERARY_MATRIX_CALL_LIMIT`, 60 by
  default (240 since [ADR 0043](0043-parallel-route-costs.md)), bounds the road costs of the mixed search.

On the Milan to Naples route with real stations and simulated road costs, starting without usable
gas took 0.5 to 1.1 s and 15 matrix calls between stations. A deliberately hard case, with 70 km of
usable gas range and required gasoline stops, took 4 to 6 s and up to 54 calls. Valhalla response
time is not included and still has to be measured on a real server. In 36 real-data scenarios CNG
and LPG plans without `mixed_fuel` were identical to those of the previous version.

## Android stops

- Every stop records its own fuel. A saved stop without one inherits the route fuel.
- A gas vehicle can add a stop for the liquid fuel of its pair, not for the other one. Its search never sends the gas range, so the
  app does not claim that the station is reachable. Only a stop for the primary fuel refills the
  planned range; the automatic plan keeps the others as mandatory waypoints.
- Two fuels at one station are two consecutive stops. Routing engines reject a zero-length leg, so
  the app routes the point once and restores the second stop as an empty leg.
- Gasoline and diesel need backend 0.8.0, read from its version. An older server disables them with
  an explanation. Without a connection they need an installed area that has their data.

## Android fuel pair

- The driver chooses one fuel between gasoline and diesel and one between LPG and CNG, for the app
  preference and for each vehicle. "None" in the gas group describes a vehicle with one tank, so
  gasoline-only and diesel-only vehicles remain supported.
- `FuelPair` derives the primary and reserve fuel from the two choices. Saved profiles and the API
  keep their primary and reserve fields. The app preference gains a reserve fuel, and older
  preferences mean gasoline.
- Changing only the liquid fuel beside the same gas needs no new range. It drops the planned stops
  and proposals that used the old one. A trip underway is left alone.

## Android mixed proposal

- The profile of a CNG or LPG vehicle names its reserve fuel, gasoline or diesel. Older profiles
  mean gasoline. The residual range is asked for each trip and never stored in the profile.
- The app asks for gas alone first and requests a mixed plan only after the driver has given the
  residual range. Gas already within its reserve is sent as equal to the reserve, so the reserve
  itself is never lowered.
- No dedicated route endpoint exists. The app routes the accepted stops as ordered waypoints and
  drives them again on both tanks. It refuses a route that would use a reserve.
- The accepted tanks are stored with the route. Reroutes, offline ones included, start from the
  range computed at the current position and count a stop only once it is completed.
- If a reroute would use a reserve, or a station is unavailable, the app replaces the planner's own
  stops and keeps the driver's. This does not ask again, because the driver already accepted a
  trip on both fuels. A gas-only trip never becomes a mixed one while driving.
- Editing stops while driving ends the two-tank check until the driver plans again, as it already
  did for gas plans.
- The app reads mixed support from the backend version, 0.9.0 or later. Older servers keep the
  direct gasoline check, and a diesel reserve is reported as unsupported.

## Offline data

- The ETL writes a second national inventory with only gasoline and diesel. A station that also
  sells gas appears in both. If the second export fails, the gas refresh still succeeds.
- Each area gets one gzip JSON file beside its ZIP, in the same schema as the gas inventory. It
  cannot go inside the ZIP: installed clients check every entry and reject an unknown product.
- The catalog names these files in an optional top-level `liquid_fuels` map. Installed clients
  ignore unknown keys, but require exactly four entries in `files`. A set without the map is valid.
- The app commits the areas first and then adds this file to each of them, so a failure never costs
  the maps. The file is verified, decompressed within a fixed limit and replaced atomically. If a
  new area is published without it, the app keeps the last one it had.
- An up-to-date area downloads only the missing file. A manually imported ZIP has none until the
  area is downloaded from the catalog.
- Offline, gasoline and diesel use the same 15 km corridor limit as the backend. The app takes the
  station nearest to the route in each of eight stretches, then the second nearest, and tries at
  most 16 of them on the road until eight fit the detour. CNG and LPG keep the nearest eight.
- Offline prices are always marked as not current, and opening hours at arrival stay unknown. The
  automatic plan, on one fuel or two, still needs the backend.

A synthetic area with 8,000 stations and four prices each takes 6 MB, or 0.6 MB compressed.

## Consequences

- The original corridor query took 17 s for gasoline on the same route at 20 km. The new one takes
  0.4 to 0.8 s at 15 km.
- Raw evidence grows by roughly 50 MB for each new daily data set, mostly raw prices, stations and
  OSM features. Compass has no retention job for it, so the operator must watch disk usage.
- Downgrading to `0007` deletes gasoline and diesel prices and deactivates stations that sell only
  those fuels. It also marks import runs that carried them as `superseded`: the previous ETL would
  otherwise publish those stations as CNG. The exact source files remain in
  `raw_source_snapshots`.
