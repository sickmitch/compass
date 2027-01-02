# Android client

Dromav uses Kotlin, Jetpack Compose and MapLibre Native. The client owns interaction,
location filtering, route progress and guidance; the backend owns route costs and CNG
eligibility. Auto, pedestrian and bicycle modes use dedicated backend costing.

The navigation session supports foreground guidance, Picture in Picture, saved-route
recovery, ordinary and CNG stops, voice guidance and manual/off-route recalculation.
ETA uses nominal route duration plus remaining dwell. The ETA badge and whole-journey
progress ring are green. When the route is replaced (off-route, recovery or stop change) the
ring keeps the planned driving time already covered and rescales it against the new route's
driving time; off-route driving is not counted. Cached geometry permits guidance on an already loaded route.
An imported regional graph enables native Valhalla rerouting for active car navigation
when the backend is unavailable; see [offline routing](offline-routing.md) for initial car planning and compatible coverage. Routing graphs do not guarantee downloaded visual map coverage.

Automatic place search waits 800 ms after the last edit; explicit search remains immediate.
Without a reachable server, installed areas that ship a street index keep search available
for streets and localities only (no POIs, no house numbers); a street leads to its start.
See [offline street search](offline-routing.md#offline-street-and-locality-search).
The search microphone transcribes Italian locally with NVIDIA FastConformer INT8 and
Sherpa-ONNX. Tap once to listen and again to finish early. The transcript fills the field
and starts suggestions. The user selects the result, including exact local favorites.
Model download and removal, permissions, privacy information and licenses are in
**Impostazioni → Ricerca vocale**. The download is about 174 MB.

The handset microphone is used even with a Bluetooth headset. External places use the
existing online search, and explicit metano requests open CNG planning for an existing
driving route. See [voice acceptance and benchmark](voice.md) for timing checks,
normalization, offline limits and diagnostics.

Camera look-ahead reads only the required route points instead of copying the complete
geometry on each frame. See [performance validation](#device-validation-and-diagnostics)
for operator checks.

Theme options include automatic ambient-light selection with hysteresis and a two-second
stability delay. Devices without a light sensor fall back to the system theme; see the
[device checks](#device-validation-and-diagnostics).

Base follow includes parking saving. Arrival notices auto-dismiss after five seconds.
Maneuvers use at most three speed-dependent voice alerts; see the
[guidance checks](#device-validation-and-diagnostics).

Autovelox/Tutor inventory icons now share a bounded package repository and local last-area cache
between navigation and free follow. Verified directional approaches now show a distance/limit card
and one spoken warning per passage. Inventory points without road/direction proof remain map-only.
Tutor average-speed tracking is still pending; offline alerts are limited to a recently verified
in-memory corridor. See [the approach device checks](enforcement.md#device-checks).
Markers now use a stable 40 dp pastel-yellow camera and larger limit labels; verified approach
cards share that palette. See [visibility checks](enforcement.md#device-checks).

## Impostazioni

The gear icon opens a settings home grouped into **Aspetto e guida**, **Viaggio**, **Dati e
connessione** and **Sistema**. Each row shows its current value and opens a dedicated page; Back
returns to the home, then to the screen that opened the settings.

- **Tema** selects Sistema, Chiaro, Scuro or Automatico.
- **Percorso** selects what new car routes minimize (Durata, Distanza or Consumi), highways and spoken guidance. The preview of a direct trip has the same selector and recalculates at once. A route keeps its objective during recalculations. A backend before 0.16.0 supports only Durata: the app then says so. With highways enabled, Dromav asks for confirmation the first time a route uses them within each trip calculation. The final summary keeps that choice.
- **Ricerca vocale** manages the offline model, microphone permission and complete licenses.
- **Carburante**, **I miei veicoli** and **Luoghi preferiti** manage the fuel pair (gasoline or diesel, LPG or CNG), vehicle profiles and saved places.
- **Routing offline** manages area subscriptions, updates, ZIP import and removal.
- **Connessione al server** edits the backend connection or the Dromav account.
- **Info** shows client and backend versions, the server and its status. Use **Verifica aggiornamenti** in the release build to check GitHub Releases.
- **Debug** copies the per-session diagnostic logs.

## Screen layout and navigation

Every non-map screen shares one top bar (Back, title, offline indicator, settings) and the same
cards, list rows and bottom actions. Trip-planning screens that show the route keep the map on top
with a rounded sheet for details and actions. Active navigation and free follow keep their
full-screen map layout.

Trip creation (endpoints, search, favorites, map picking, stops, fuel planning and the final
summary) shows a three-step indicator and a close button that returns to the map, asking for
confirmation when a route is already calculated. Back moves one step at a time and never cycles:
from **Crea viaggio** it returns to the map, except when the endpoint editor was opened from an
existing trip, where it returns once to that trip.

## Build and local validation

Use JDK 17, Android SDK Platform 37, NDK 29.0.14206865 (native symbol stripping),
compatible AGP-selected Build-Tools and the pinned
Gradle wrapper. Set JAVA_HOME and ANDROID_SDK_ROOT to your local toolchains. From the
repository root:

```bash
cd android
./gradlew --no-daemon testDebugUnitTest
./gradlew --no-daemon lintDebug assembleDebug
```

Release assembly produces an unsigned APK under `app/build/outputs/apk/release/`. Publish the signed APK to GitHub Releases using the [Android distribution procedure](client-updates.md).

## Backend and map configuration

### Places UI Kit key

Without `COMPASS_PLACES_UI_KIT_KEY` the app shows search results as text. With it, Google's component shows them
([ADR 0047](adr/0047-places-ui-kit.md)). Update the server first: versions up to 0.17.0 reject these searches.

1. In the Google Cloud project that the server uses, enable **Places UI Kit**.
2. Create a new API key. Do not reuse the server key.
3. Under **Application restrictions** choose **Android apps** and add package `com.dromav.app` with the SHA-1 of the
   signing certificate. `apksigner verify --print-certs <published APK>` prints it. With Play App Signing, add also the
   certificate shown in Play Console.
4. Under **API restrictions** allow only **Places UI Kit**. Set a daily quota for that API. Cards are
   billed as Places UI Kit Pro, with 5,000 free cards a month.
5. Save the key as the repository secret `COMPASS_PLACES_UI_KIT_KEY`. The release workflow passes it to the build.
   Never commit it.

When the cards do not load, **Settings → Diagnostics → Copy log** has a `place_card_failed` line with Google's reason.
"This API key is not authorized to use this service" means that the key in the APK does not allow Places UI Kit, or that
the secret holds another key. To tell which key an APK contains without showing it, compare hashes of the key.

Anyone can extract this key from the APK; the restrictions and the quota protect it. Debug builds have the package
`com.dromav.app.debug` and another certificate, so they need their own key:
`-PCOMPASS_PLACES_UI_KIT_KEY=...`.

Set COMPASS_API_BASE_URL (final HTTPS API with trailing slash), COMPASS_OIDC_ISSUER and COMPASS_OIDC_CLIENT_ID when building the production release. The compiled client opens the system browser to sign in to Keycloak. See [production deployment](../SECURITY_DEPLOYMENT.md) for callback registration and device acceptance.

The app defaults to the bundled `asset://dromav-day.json` and `asset://dromav-night.json` styles.
They reference keyless OpenFreeMap/OpenMapTiles data and fonts. A deployment can replace either
complete style independently:

```bash
cd android
./gradlew --no-daemon \
-PCOMPASS_MAP_DAY_STYLE_URL=https://maps.example.test/day.json \
-PCOMPASS_MAP_NIGHT_STYLE_URL=https://maps.example.test/night.json \
assembleDebug
cd ..
```

For backwards compatibility, `COMPASS_MAP_STYLE_URL` still overrides both modes when neither
mode-specific property is present. Use it only when one external style deliberately serves both
themes. An operator self-hosting OpenFreeMap must ensure the custom style's tile, font and sprite
URLs also point at the intended host; Dromav treats the supplied document as authoritative.

MapLibre caches resources visited during normal use. Its size defaults to 100 MiB and can be changed
at build time (16–1,024 MiB):

```bash
cd android
./gradlew --no-daemon -PCOMPASS_MAP_AMBIENT_CACHE_MB=200 assembleDebug
cd ..
```

No token is committed. If a chosen style requires credentials, inject a protected style URL using
the operator's normal secret/configuration mechanism and do not add it to Git.

Use HTTPS for production. HTTP development exceptions belong only to debug builds.

## Device validation and diagnostics

Use [signed updates](client-updates.md). With platform-tools in PATH and an authorized
device, run from the repository root. Set ANDROID_SERIAL when several devices are attached.

```bash
bash scripts/android-diagnostics.sh release
adb logcat -d -t 300 -s DromavNavigation:I DromavPlanner:I DromavApi:I AndroidRuntime:E '*:S'
```

Use `debug` for the debug package. Review logs privately and return only sanitized
status codes, durations, version, scenario and error categories. Never share exact trips.
Test while stationary, by replay or with a passenger. The operator
confirmed phone acceptance of cross-region routes, offline street search, package downloads,
voice recognition, vehicle profiles, route-free startup, on-device rerouting and map smoothness
on 26 December 2026.

### Navigation motion

Routed navigation uses one [display pose](adr/0032-visual-navigation-motion.md)
for the puck and follow camera. GPS fixes are requested every 500 ms; many
devices deliver them at 1 Hz. Between fixes the pose
[dead-reckons continuously](adr/0036-continuous-dead-reckoning-puck.md) at the
measured speed, so the puck does not pause while it waits for the next fix. The
correction time is 900 ms, velocity response 300 ms, speed smoothing 600 ms,
heading smoothing 550 ms, and zoom and pitch smoothing 1.5 s. Dead reckoning
is capped at 3 s and 120 m. The nominal stationary deadband is 4.5 m and
adapts to horizontal accuracy. Network fixes are ignored while GNSS fixes are
arriving.

The JVM replay covers regular, irregular and 1 Hz fixes, stationary jitter, changes
in speed, turns, missing fixes and route replacement. A replay with a
200,000-vertex geometry took approximately 21 ms for about 19,000 motion
updates on the development machine. That measures the motion engine only.
The API 35 emulator verifies that MapLibre follows the predicted position,
projects the target at the existing anchor, and stops when the renderer is
hidden. The operator rated map smoothness on the Fairphone as excellent on
26 December 2026; no frame-time figures were recorded.

To check for regressions on a physical device, use a route with a stop, a turn and a
roundabout in both map themes. Check that the puck remains anchored in Follow
and North up, that pinch zoom survives the next fix, and that Overview, pan
and recenter work. Lose GPS briefly, resume and trigger a reroute. The puck
must stop predicting during GPS loss and follow the replacement geometry.
Use the debug route replay to compare frame times across builds on the same
device, map style and route.

```bash
adb shell dumpsys gfxinfo com.dromav.app.debug reset
# Run the debug replay and repeat the same gestures in each build.
adb shell dumpsys gfxinfo com.dromav.app.debug
```

### Routing and recovery

- Calculate an A → B route, an ordinary-waypoint route and a CNG itinerary.
- Verify preview/summary contain only distance and nominal duration plus relevant
  stop information. The driving ETA badge and expanded arrival value are green.
- Navigate for more than five minutes on-route: position and remaining duration
  update locally without periodic full-route queries. Test a manual reroute and
  an off-route event; remaining stops and destination must survive.
- Check walking/cycling mode, highway refusal and restore a saved navigation.

- Start in free follow without phantom stops. Test stationary noise, slow movement,
  GPS jumps, signal loss and recovery. Pan, change heading, recenter and return from overview.
- Check portrait, landscape, cutouts, large text, touch targets, day/night and PiP.
  Test screen off/on, background, active notification, process recovery and stop cleanup.
- Test wrong turns, missed turns, parallel roads and rejoining. Preserve ordered ordinary
  stops, reserve, vehicle, dwell and CNG eligibility across replacement, cancellation,
  skipping, manual completion, multiple stops, network loss and reconnection.
- Check destination and along-route POI selection with attribution and cancellation.
  Verify detour ordering, price tiers, closed-at-arrival policy and unreachable stops.
  Repeat with saved favorites, edited endpoints and restored profiles.

Type a place continuously, pause less than 800 ms, then continue: no automatic request
until the last edit has settled for 800 ms. Pressing Search should still be immediate.
Check rapid changes do not display results from an older query.

Compare normal routing and CNG plans including intermediate stops with the previous
release: distance, nominal ETA and candidate eligibility must remain consistent for the
same inputs/maps. Exercise long-route navigation, rotation, PiP and opening/closing menus:
puck/camera must remain smooth and route/arrival labels must update normally.

### Ambient light and guidance

1. Select Options → Tema → Automatica. Cover the light sensor for more than 2 seconds:
   expect dark theme. Expose it to a well-lit environment: expect light theme after 2 seconds.
2. Briefly cover/uncover it: expect no flicker. Check navigation map and ETA colors change
   with the theme. Repeat in visible PiP.
3. Select Chiaro/Scuro/Sistema: light changes must stop overriding that selection.
4. Restart the app: Automatica must still be selected. Background and reopen it: light
   detection must resume. On a device/emulator without a light sensor, expect system theme.

1. From base follow, save parking: expect a favorites confirmation and a single Parcheggio
   entry. Save again: cancel must preserve the old position, confirm must replace it.
2. Reach the destination: expect follow mode and the arrival notice disappearing after
   five seconds without a tap; test manual dismissal as well.
3. During a safe passenger-assisted test or replay, check there are at most three spoken
   alerts for one maneuver. At higher speed alerts begin farther away; close successive
   turns should skip obsolete levels rather than replay them. Check mute and stop notices.

Also verify [enforcement](enforcement.md#device-checks), [voice quality](voice.md),
[offline recovery](offline-routing.md) and [authentication](../SECURITY_DEPLOYMENT.md).

See [fuel and vehicle profiles](fuels-and-vehicles.md) for onboarding, vehicle settings,
trip-local range estimates and offline fuel search.
