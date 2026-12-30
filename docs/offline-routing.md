# Android offline routing

## Download and automatic updates

Impostazioni → Routing offline lists Nord-Ovest, Nord-Est, Centro, and Sud e Isole from
the public Compass catalog. Names contain only the geographic area; archive dates remain in metadata. Choose
**Scarica e sottoscrivi** to download, verify, import and subscribe. **Aggiorna aree** checks
subscribed areas immediately. **Disattiva aggiornamenti** retains the installed area;
**Rimuovi** deletes it and its subscription. Manual ZIP import remains available.
**Aggiorna catalogo** rereads the public catalog and reports the check time, the publication date and
how many subscribed areas are outdated; it transfers no packages. Downloads and imports share one
indicator: a percentage bar while bytes are measurable, a spinner during the final verification.

Opening the app asynchronously checks the public catalog. Automatic transfers are limited
to subscribed areas on unmetered networks. The persisted job also checks from Monday at
06:00 Europe/Rome with an unmetered network and sufficient battery. If the publication is still old or the request fails, it retries after six hours.
Force-stopping the app suspends Android jobs until the app is reopened. These are flexible
OS-managed jobs, not exact-time alarms. The operator confirmed
device acceptance of package downloads on 26 December 2026.

Requested downloads and updates continue when the app is in the background, removed from recents or
killed by the system, up to and including the import ([ADR 0039](adr/0039-durable-offline-transfers.md)).
A notification shows progress and **Interrompi**, which stops the transfer but keeps the partial
files and the subscription: the next automatic check on an unmetered network resumes it. A lost
connection pauses the transfer. A force stop requires reopening the app. Manual ZIP import still
needs the settings page to stay open.

For manual initial downloads and updates totaling at least **100 MiB**, a mobile or metered non-Wi-Fi
connection requires confirmation showing the total size. On Wi-Fi no confirmation appears,
including metered Wi-Fi. Automatic updates remain restricted to unmetered networks. Moving
from Wi-Fi to mobile during an unapproved large transfer pauses it and asks for confirmation.
The displayed size is the full changed-package total (a resumed download may transfer less).

The client reads the schema 2 catalog `offline_packages/latest.json` and downloads each ZIP from
the catalog's `base_url` plus its file name. Any HTTPS host is accepted, so package storage can
move without a new APK; a `base_url` with credentials, query or fragment is rejected. Transfers
are anonymous HTTPS Range requests that follow HTTPS redirects only (never to HTTP) and keep
the Range header. GitHub redirects to a temporary signed URL, which is never stored: every
retry starts again from `base_url`. The client checks Content-Range, the ZIP signature, size
and SHA-256. The client keeps the old
subscription set until all new areas have been downloaded, verified and locally route-probed;
then it swaps the catalog once and removes obsolete graphs. Subscribed areas are updated
together to preserve cross-region routing. Storage must accommodate old graphs, downloaded
ZIPs and staged new graphs at the same time. Previously imported packages are not automatically
subscribed; select their geographic areas explicitly in the catalog. The former national subscription
becomes four regional subscriptions per profile. Its installed graph remains usable and can
be removed manually after the regional set is active.

### Catalog and device acceptance

The server publishes the catalog as ordinary JSON (schema 2) and the ZIPs as assets of the
`offline-packages` prerelease ([ADR 0038](adr/0038-offline-packages-release-assets.md)).
Download URLs are `base_url` followed by the file name; GitHub redirects them to temporary
signed URLs.

```bash
curl -fsS --max-time 30 https://raw.githubusercontent.com/sickmitch/compass/refs/heads/offline-assets/offline_packages/latest.json
curl -fsSL --proto '=https' --proto-redir '=https' --max-time 30 --range 0-3 \
  "https://github.com/sickmitch/compass/releases/download/offline-packages/$ZIP" | od -An -tx1
```

Android 0.38.0 and newer read this catalog. Android 0.37.0 and older read the frozen schema 1
catalog in `offline_assets/latest.json` and its LFS objects on `media.githubusercontent.com`;
the publisher no longer updates them.

Set `ZIP` to a filename from the manifest. Expect four areas in one graph family, with
lengths and hashes, and the ZIP signature `50 4b 03 04`. A catalog DNS error
affects downloads and updates. Installed areas still serve routes within their
coverage using coordinates, favorites or a map point.

1. On Wi-Fi open Options, select two neighboring areas and verify no mobile-data prompt;
   wait for import and calculate a route across their boundary in airplane mode.
2. With Wi-Fi disabled and mobile data enabled, request a large new area and then an update
   of an already subscribed area from a newer publication. Both must show size/confirmation.
   Cancel must prevent package transfer. Approve explicitly and verify download/import.
3. Interrupt a transfer or switch Wi-Fi to mobile without approval. The old installed areas
   remain usable; retry resumes the partial file and checks its full checksum.
4. Publish a newer complete set, then trigger the scheduled job on an authorized USB phone:
   `adb shell cmd jobscheduler run -f org.compass.cng 42063`. Use Wi-Fi for this diagnostic.
   All subscribed areas must move to the new family together; unsubscribe one and repeat:
   that area must remain untouched. Remove an area and verify it is no longer subscribed.
5. Restart the app/phone and verify subscriptions, installed areas and the persisted job:
   `adb shell dumpsys jobscheduler` (search for `org.compass.cng` / `42063`).

For troubleshooting, capture the catalog HTTP status, client error text and
`adb logcat -d -s CompassOfflineAssets CompassOfflineRouting AndroidRuntime`. Remove private
information before sharing logs. See [ADR 0038](adr/0038-offline-packages-release-assets.md).

## Offline street and locality search

Packages published after [ADR 0037](adr/0037-offline-street-search.md) carry `streets.tsv`:
named streets and localities (comuni, frazioni, quartieri) from the same OSM snapshot as the
graph. When the server is unreachable, the search screen stays available with the notice
*Ricerca offline: solo vie e località delle aree scaricate, nessun punto di interesse*.
Every query word must start a word of the street, an alias or the comune (`via roma treviso`,
`san bonifacio`); house numbers are ignored. A street resolves to its start, the end closest
to the comune centre. Along-route search and POIs still need the server. Packages without the
index (older publications or manual imports) keep working for routing only.

Android before 0.37.0 rejects packages with a street index: update the app before the server
publishes them. Installed areas remain usable meanwhile.

### Street search device checks

Passed: confirmed by the operator on 26 December 2026. Repeat after a change to the index or search.

1. Install 0.37.0, update the subscribed areas from a publication that includes the index,
   then enable airplane mode.
2. Open Destinazione: the offline notice appears. Search a known street with and without the
   comune (for example `via roma verona`) and a frazione; select a result and calculate the
   route. The destination label shows street and comune; the map point is the street end.
3. Search a POI category (`farmacia`): no result and no network request. Add-stop search along
   the route explains that it needs the server.
4. Re-enable the network: the next query uses online search again.

Return the app version, publication date, the queries, result counts and any mismatch between
the selected point and the expected street start.

## Debug logs on Android

Open **Impostazioni → Debug**, then select **Copia log** next to the current or a
previous session. Each app process creates a session. The last eight sessions
stay in private storage across app restarts, with up to 48 KiB per session.
The text contains timestamps, events, counts, durations and error categories.
Coordinates, search text, authentication and request bodies are excluded.

The client tries a covering individual area before assembling a compatible set.
A route attempt has a 150-second budget, including the wait for package access.
The native engine has a 120-second budget in a private worker process. Cancellation
stops that worker so a retry can start with a fresh engine. The client also uses the
bounded worker for the routing probes that verify package imports.

## Joint regional routing

Compatible regional packages are now used **together for one route**, including intermediate
stops and navigation recalculation. Android groups areas from the same complete graph build
and exposes their tiles to one native Valhalla actor. Installed schema-1 packages keep working
individually; to combine areas, import schema-2 regions exported from a common graph.
See [ADR 0026](adr/0026-composable-offline-map-regions.md) for the format and compatibility rules.

### Generate compatible packages

From the repository root, with Python 3.11+ (standard library only), no credentials required:

```bash
python3 docker_host/tools/split-offline-routing.py \
  --package custom_files/nord-est-offline.zip \
  --engine-version 3.9.0 \
  --regions docs/examples/offline-nord-est-regions.json \
  --output-dir offline-routing-build/nord-est-combined
```

This reuses the original Nord-Est graph without rebuilding or modifying it. Outputs are
`nord-est-ovest.zip` and `nord-est-est.zip`; import **both** in Impostazioni → Routing offline.
The example splits at longitude 11.5 so a Verona–Padova journey uses both areas.
Files with existing output names are never overwritten. For a repeat export choose another
output directory. Locally supplied `custom_files/*.zip` and generated builds are ignored by Git.

For other regions, define a JSON list with `id`, `label`, `bounds` (south/west/north/east) and
two local `probe` coordinates per area. The input must cover the union of all required areas.
A complete Valhalla 3.9.0 `valhalla_tiles.tar` can be supplied via `--tiles` instead of `--package`,
adding `--source-date YYYY-MM-DD`. Existing schema-1 ZIPs are checksum-verified before splitting.
A collection of independently built regional graphs cannot be passed as one input: build a
wider graph once and partition that exact build. The same engine version or source date alone
is not enough to establish compatibility. Never edit `graphFamily` manually.

The UI marks new packages as **Area combinabile** with a short set identifier (matching identifiers
indicate the same full build), and legacy packages as **Pacchetto indipendente**.
No fixed package-count cap is introduced. The importer verifies every tile and rejects conflicting
shared files. Removing a region invalidates the derived shared view without deleting other areas.
There must still be installed road coverage for the whole journey, including any necessary detour.

### Combined regions checks

Passed: the operator confirmed cross-region routes on a phone on 26 December 2026. Repeat after a
change to package composition or the native router.

```bash
adb push offline-routing-build/nord-est-combined/nord-est-ovest.zip /sdcard/Download/
adb push offline-routing-build/nord-est-combined/nord-est-est.zip /sdcard/Download/
```

1. Import both ZIPs in Options. Both must be listed as combinable and survive app restart.
   Keep the original ZIP outside the app, and remove the legacy Nord-Est installation **in the
   app** for this test so it cannot act as a full-area fallback.
2. In airplane mode with GPS enabled, select Verona (45.438, 10.992) and Padova (45.406, 11.877)
   using map points/favorites/coordinates. A single continuous route must be calculated with
   nominal ETA and maneuvers. Repeat in reverse and with an ordinary intermediate waypoint.
3. Start navigation and exercise offline recalculation as usual. Confirm it can still use
   both regions. Record latency and any route/geometry discontinuity; this is a device check.
4. Remove the eastern package: Verona–Padova must fail explicitly rather than fabricate a
   connection or retain the removed area through the derived view. A short Verona route must
   still work. Reimport the eastern package and verify cross-area routing recovers.
5. A package from another complete build must remain independent, never supply missing tiles
   to this set. Legacy schema-1 standalone routes must remain usable.

Return the import summaries, app version, route outcomes/durations for steps 2–4, and any
failure text. If import or routing fails, collect:

```bash
adb logcat -d -s CompassOfflineRouting:I CompassNavigation:I AndroidRuntime:E
adb shell dumpsys meminfo org.compass.cng
```

Android instrumentation exercises a native route over two linked private tile
directories with a synthetic graph. It does not replace the phone checks above for real
regional packages.

## Offline search availability

Place search is available when the backend is reachable or when at least one installed area
has a [street index](#offline-street-and-locality-search). If the backend is lost with an index
installed, search stays enabled for streets and localities, old suggestions are cleared and the
current query continues on the local index.

Only when the installed areas have no street index (or no area is installed) does losing the
network or server disable the search buttons for origin, destination and ordinary stops. In
that case an already open search disables its field, submit, result selection
and pagination; the microphone control is disposed and recording cancelled. A short message points
to favorites, current location and map selection, which remain available offline.

On backend loss the ViewModel always cancels pending debounce and HTTP work, clears old
suggestions and invalidates their revision; without an index it also rejects search and
resolution actions. The typed query and
existing route are retained. Local waypoint routing is not cancelled by this search guard.
Backend recovery re-enables search without automatically submitting the retained query.
A change in the default network or its validation triggers the readiness probe immediately.
The cloud icon next to Options disappears once the server responds. The probe also runs every
5 seconds while trying to reconnect and every 30 seconds while online and
visible. Each probe has a five-second deadline.

### Search availability checks

These checks cover the case without a street index: remove the areas that have one first, or use
an older package. With an index, follow the [street search checks](#street-search-device-checks).

1. Enable airplane mode: both endpoint **Ricerca** buttons and the ordinary-stop **Cerca**
   action must be disabled. Favorites, current GPS position and map selection stay usable.
2. Online, open search and type a query, then disable connectivity. The field/submit must
   become disabled, old suggestions disappear and any spinner stops. Repeat while the voice
   dialog is open: it must close and release the microphone.
3. Reconnect and wait for server readiness (up to the existing probe interval). Search must
   become usable again; submit the retained query to get fresh results. Also verify a normal
   offline route and ordinary stop using the already installed package.
4. Repeat with network available but Compass server unreachable: search must be disabled
   after readiness failure, without disabling local selection or routing.

Return the app version and behavior in those four checks. If a button stays enabled or the
UI gets stuck, return a screenshot and the following output (review private data first):

```bash
adb logcat -d -s CompassPlanner:I CompassApi:I CompassOfflineRouting:I AndroidRuntime:E
```

## Multiple packages

Compass can retain any number of independently imported ZIP packages, limited by available
storage rather than a hard-coded package count. The existing schema-1 ZIP format and Valhalla
3.9.0 compatibility checks stay unchanged; the 8 GiB per-archive safety limit still applies.
In Impostazioni → Routing offline, select one or several ZIPs, inspect installed labels/dates/sizes,
and remove individual packages with confirmation. Exact graph duplicates (SHA-256) do not
create another installed copy. Different graphs, including different versions of one area,
coexist until explicitly removed. Import validation still needs temporary space for one ZIP's
graph; imports are streamed sequentially, never all loaded in memory.

A private, atomically published `catalog.json` replaces the single `active.txt` pointer.
The existing package is migrated automatically without reimport. A failed/cancelled import
leaves previously published packages intact, including earlier successes in the same batch.
Restart removes only unpublished staging directories. An unreadable package does not disable
other areas and remains individually removable. The UI virtualizes the package list.

Routing automatically filters packages by **all** waypoint coordinates, tries the most recently
imported eligible graph first, and tries other overlapping packages on routing failure.
Import, removal and native calculation share the existing mutex/IO dispatcher, so removal
cannot delete an in-use graph. Native actors close between attempts; the runtime explicitly
disables the global tile cache. This follows the pinned engine's
[GraphReader/cache implementation](https://github.com/valhalla/valhalla/blob/a919bb6b64d61d12f79ea5466d5cf599a39714ad/src/baldr/graphreader.cc).

If no single graph family covers the entire journey, use online routing or a larger package. Bounding rectangles
are only a prefilter; the native graph determines whether a valid route actually exists.

### Catalog and imports checks

1. Open Impostazioni → Routing offline: the previously installed Nord-Est package must remain listed.
2. Select two different ZIP graphs together. Both must be listed after validation and app restart,
   alongside the old package. Importing the same ZIP again must not increase the count.
3. In airplane mode with GPS enabled, calculate within area A, then area B, then A again without
   restarting the process; verify the correct area is used each time. Test an ordinary waypoint too.
4. Import a bad ZIP alongside a valid one, then interrupt a later import by leaving the screen.
   Already verified packages must remain routable. Only completed imports survive restart.
5. Remove B with confirmation: A remains usable. Remove the last valid package: offline routing
   is no longer advertised as available, while existing cached guidance remains unaffected.
6. Try a route spanning disjoint packages: no artificial connection or fabricated route is returned.
   Try overlapping packages where only one has the full road path: a later candidate may succeed.

Return the app version, labels/count before and after restart, import summary and the A→B→A
area-switch results. If it fails, collect on the same computer (review private coordinates):

```bash
adb logcat -d -s CompassOfflineRouting:I CompassNavigation:I AndroidRuntime:E
adb shell dumpsys meminfo org.compass.cng
```

Device-level switching between real native graphs and UI acceptance remain operator checks;
unit tests use fixture graphs/fake native callbacks and do not establish those results.

## Initial planning

Ordinary car routes and waypoints work with compatible regional graph packages.
Versioned fuel inventories in newer packages include MIMIT CNG and LPG
stations, service modes, prices and observation times alongside the same graph.
The importer checks the inventory size and SHA-256 before switching packages.
Gasoline and diesel come in a separate file for each area, listed under `liquid_fuels` in the
catalog and shown in the settings
([ADR 0040](adr/0040-gasoline-and-diesel.md#offline-data)).
Older installed graphs handle ordinary stops. Compass prompts for an area
update when an offline fuel query needs a missing inventory.

With an updated package, Android can search nearby stations and calculate a
manual detour via the selected product. It bounds road-network candidate checks,
retains the product on the route and shows the age of cached prices. Opening
hours are not evaluated offline. Automatic refuelling plans, live price and
opening status, Google Places search, walking and cycling require the backend.
Endpoints and personal stops still work through favorites, coordinates, GPS or
map selection. Basemap availability is independent of the graph data.

### Initial planning checks

1. Online, calculate an ordinary car trip: existing routing behavior stays intact.
2. Reopen the app in airplane mode, GPS enabled. Choose endpoints from favorites or coordinates
   inside Nord-Est and calculate a **new** route. Expect preview, Italian maneuvers, nominal
   ETA and local-route status; start navigation without first calculating online.
3. Add two ordinary stops from favorites/map, reorder/delete one, calculate and start. Verify
   stop order, distance/time and unchanged destination; repeat with highways excluded.
4. With an updated area, search and select a manual CNG stop in airplane mode.
   Switch to GPL and repeat. Check the unit and observation timestamp for a dual-fuel station.
   With an older area, expect an update message and working ordinary routing.
5. In the trip planner, check the offline icon next to Settings. The map screens omit
   the icon. Restore access while the app stays visible and check that the icon disappears
   and automatic fuel planning returns after the first successful probe. New routes prefer the backend.
6. Test outside coverage and walking/cycling without a server: no invented route or silent
   mode change. Confirm existing offline off-route recalculation still behaves as before.

If a check fails, return the step, version, package label, visible message and logs (review
private coordinates before sharing):

```bash
adb logcat -d -s CompassOfflineRouting:I CompassPlanner:I CompassApi:I CompassNavigation:I AndroidRuntime:E
adb shell dumpsys meminfo org.compass.cng
```

Local unit/build tests do not establish FP4 latency, map rendering or multi-stop JNI behavior.
Those require the phone checks above before further expansion.

Offline rerouting retains remaining ordinary and CNG stops, highway exclusion, the route objective
(time, distance or consumption, as on the server), departure heading, voice maneuvers and dwell.
Completed stops are omitted; a route crossing an existing CNG plan's reserve is rejected.
Prices/opening snapshots remain cached. Recovery uses the existing navigation connectivity flow.
Runtime initialization regressions are covered by `tests/test_offline_routing_config.py` (optional
native Linux check with `pyvalhalla==3.9.0`) and `OfflineNativeInitializationTest` (Android
instrumentation, device required).

## Architecture and compatibility

- `OfflineRouter` returns existing `RoutePreview` legs. `CompassNavigationRouteRecalculator`
  reuses the existing waypoint/leg-to-navigation converters; planning wraps the HTTP repository.
  The API client's GET/POST transport cancels its OkHttp call when the coroutine is cancelled,
  including during response-body reads, so the fallback deadline also bounds network waiting.
- Pinned `io.github.rallista:valhalla-mobile:0.6.6` embeds Valhalla 3.9.0. Its upstream source
  pins Valhalla commit `a919bb6b64d61d12f79ea5466d5cf599a39714ad`. Kotlin calls the public
  `Valhalla(configPath).routeRaw()` interface. See
  [upstream release source](https://github.com/Rallista/valhalla-mobile/tree/0.6.6).
- Runtime config is derived from the upstream 3.9.0 config generator, restricted to local
  routing, 10 locations, 500 km straight-line service limit, 64 MiB graph cache and smaller
  label reservations. Those settings are not a bound on total native RSS or route latency.
  No tile URLs, dynamic speed data or arbitrary imported configuration are used.
- Backend stays on 3.8.3. Do **not** copy/relabel its tar as a 3.9.0 package. Build a separate
  graph for this engine. Package compatibility is pinned and a real native probe runs on
  the phone before activation; an engine upgrade requires revalidation.
- A serialized IO dispatcher/mutex protects import and native calls. Actors close after
  each request, including failure. Cancellation is checked while copying and before/after
  a native call; the current JNI API cannot interrupt an in-flight calculation. Its result
  is discarded on cancellation, and resources are released only once the native call ends.
  Initialization cost is currently paid per calculation; caching actors can be evaluated
  after measuring memory and latency. No native computation runs on the UI thread.
- Files are private, excluded from Android backup, hash-checked before activation and
  registered through an atomic catalog. A failed/cancelled import leaves the prior graphs.
  Startup reclaims incomplete imports left by process termination while preserving every registered package.
  SHA-256 detects corruption, not the publisher's authenticity: import only operator-built
  packages. Imported coverage bounds are a declared envelope, not a guarantee that every
  road/path exists; native failure keeps the current navigation route.
- Existing app/API authentication, networks, production datasets and refresh scheduler are
  untouched. NDK 29.0.14206865 is pinned for reproducible native symbol stripping during APK
  packaging; the dependency ships prebuilts, so no on-device build is performed.

## Build a separate package (operator)

Use the [Nord-Est extract](https://download.geofabrik.de/europe/italy/nord-est.html) for Veneto.

Run this standalone acceptance build on a separate test host with Docker access,
Python 3.12+ and several GiB of free space. On the serving host use the
[scheduled offline build](scheduled-updates.md#weekly-offline-packages) and its shared lock. They download open Geofabrik data and run a
separate build; they do not mount or alter `compass_valhalla_datasets`. Use the Nord-Est
extract (including Veneto) for the initial Verona tests. The digest is pinned to the 3.9.0
scripted image.

```bash
mkdir -p offline-routing-build/nord-est
docker run --rm --name compass-offline-nord-est-build \
  --mount "type=bind,source=$PWD/offline-routing-build/nord-est,target=/custom_files" \
  -e tile_urls=https://download.geofabrik.de/europe/italy/nord-est-latest.osm.pbf \
  -e serve_tiles=False -e build_tar=True -e build_elevation=False \
  -e build_admins=True -e build_time_zones=True -e server_threads=2 \
  ghcr.io/valhalla/valhalla-scripted:3.9.0@sha256:89daaf61547167893cf58c03defd43c6eba0071dc965988c16a629260f8ac683 \
  build_tiles &&
python3 tools/export-offline-routing.py \
  --tiles offline-routing-build/nord-est/valhalla_tiles.tar \
  --output offline-routing-build/nord-est-offline.zip \
  --engine-version 3.9.0 --label "Nord-Est" --source-date "$(date +%F)" \
  --bounds 43.72 9.19 47.11 13.94 \
  --probe 45.438 10.992 45.414 11.044
```

The envelope bounds the published Nord-Est polygon; it does not guarantee road coverage
throughout the rectangle. Both probe endpoints must be routable within the extract.
Build completion and file sizes
should be checked before export. The exporter refuses an existing output file: choose a
new filename for updates. `source-date` records the operator-supplied snapshot/build date;
it is not a live freshness guarantee. Allow local space for the source data, graph and archives.

Transfer `nord-est-offline.zip` to the phone's Downloads using your normal file-transfer
method. Install the versioned APK, open **Impostazioni → Routing offline → Importa ZIP**, select the ZIP and remain on this screen until verification finishes. Expect
`Pacchetto verificato` and the package label/date. Manual import requires no public dataset URL.

Package structure: `manifest.json` first, then `tiles.tar`; no other entries. Schema version
1 carries engineVersion, label, sourceDate, bytes, SHA-256, bounds, two probe points and OSM
attribution. No zip paths are extracted directly. Limits: 16 KiB manifest, 8 GiB tar, available
storage checked before import. The old and new copies coexist until verification completes.

## Rerouting regression checks on FP4 / Android 15

1. Before importing, verify ordinary online routing and cached navigation still behave as
   before. Offline rerouting is unavailable without a package.
2. Import the Nord-Est package. Native initialization and the local probe must succeed. A
   corrupt ZIP/wrong version must fail while retaining the previous valid package.
3. Start a short online car route within Veneto. Enable airplane mode while leaving GPS
   enabled. Safely deviate from the route (a passenger handles testing). Expect a new route,
   Italian maneuvers, nominal ETA and the local-routing status. No backend request should be
   necessary after connectivity is marked offline.
4. Repeat with highway exclusion and then an ordinary stop plus a CNG stop. Stop order and
   dwell must remain; refuelling is not silently dropped. When an existing autonomy plan
   cannot reach the retained stops with its reserve, keep the current route and report failure.
5. Restore connectivity. Verify the backend can replace the local route without resetting
   completed stops. Test loss of backend access with Wi-Fi/mobile still connected: fallback
   begins after failure or the eight-second cap (only with a local package).
6. Test outside coverage, cancel import, leave the options screen during import, and restart
   the app. No broken package may replace a working one; an unsuccessful reroute must keep
   the current route. The visible basemap may be incomplete if it was not cached.

Collect timings and memory separately; no FP4 performance claims are established by unit
or build tests. From a development machine with Android platform-tools and USB debugging:

```bash
adb logcat -d -s CompassOfflineRouting:I CompassNavigation:I
adb shell dumpsys meminfo org.compass.cng
```

Return import outcome, app version, package size, offline route result, native load/route
milliseconds, memory output and any crash report. Do not send credentials. Measure a short
urban trip and a longer regional trip, repeated reroutes and battery/thermal behavior.
Cancellation cannot preempt the native call in this release; investigate any unbounded
latency before widening the package coverage or enabling the feature for longer journeys.
