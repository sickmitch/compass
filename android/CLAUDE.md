# CLAUDE.md (Android: `android/`)

Android-specific rules for Compass. The root `CLAUDE.md` (scope, authorization, delivery lifecycle, repository hygiene, definition of done) still applies. Rules below load only when working under `android/`.

## Package map (`android/app/src/main/java/org/compass/cng/`)

- `navigation/` navigation engine and session state (largest logic area; engine logic lives here, not in Compose).
- `ui/` Compose screens, ViewModels and map components (`ui/route/`, `ui/map/`).
- `domain/`, `data/` domain models, repositories and the API client (`data/api/CompassApiClient.kt`).
- `offline/` offline routing packages, subscription updates and the offline street/locality search index.
- `enforcement/` enforcement inventory and warning eligibility.
- `auth/` OIDC/PKCE and encrypted session storage.
- `update/` signed-APK update client.
- `voice/` offline on-device speech input.
- `diagnostics/`, `di/` diagnostics and dependency wiring.

Tests mirror this layout under `src/test/` (JVM) and `src/androidTest/` (instrumented). Verify a package's role in its source before relying on this map; update the map when packages change.

## Large files: read by range

These files are very large. Locate symbols with `rg -n`, then read only the relevant line ranges. Do not read them whole.

- `ui/route/RoutePlannerViewModel.kt` and `RoutePlannerViewModelTest.kt`
- `data/api/CompassApiClient.kt`
- `ui/route/ActiveNavigationScreen.kt`
- `data/repository/HttpRoutingRepository.kt`
- `navigation/NavigationEngine.kt`

Prefer adding new behavior in a focused new class or file over growing these further, unless the task is about them.

## Android and navigation

- Maintain a single authoritative navigation/session state. Put navigation logic in existing engine/domain abstractions, not Compose callbacks; reuse ViewModels, repositories and UI components.
- Preserve route/stop lifecycle, user profiles, favorites, parking, saved routes, CNG constraints and remaining waypoints during recalculation, process recreation and compatible app upgrades. Do not downgrade rerouting to plain A-to-B and silently discard CNG planning.
- Filter GPS noise, use reliable route matching, stable follow-camera transitions and debounced off-route detection. Do not invent maneuver, lane or road-direction evidence. Keep map presentation legible, day/night behavior consistent, controls accessible and guidance usable while driving.
- Maintain offline boundaries: visual map cache is not a routing graph; compatible installed Valhalla packages support only their actual geographic coverage and supported costing. Preserve safe subscription updates, atomic activation and failure recovery. Do not claim offline search or fresh CNG planning when the required data/provider is unavailable.
- Enforcement inventory is not warning eligibility. Preserve current association/graph identity, direction and competing-road checks, explicit uncertainty and passage deduplication. Never issue directional alerts from proximity alone.
- Offline speech input remains on-device; reuse existing search and favorite flows, pinned model integrity and explicit user confirmation. Do not upload audio or silently substitute a cloud speech service.
- Never send widget placement or colors as backend policy: Android owns presentation and device state. Never embed provider credentials in the app, except the restricted Places UI Kit key of [ADR 0047](../docs/adr/0047-places-ui-kit.md), which comes from the build and never from Git.

## APK signing, updates and release

- Treat Android APKs as signed release artifacts, not source. GitHub Releases is the approved distribution target; until migration and operator acceptance, retain the legacy `dist/` bridge required by installed clients. Never break their update path during repository cleanup.
- Preserve production application ID and established signing identity, increasing versionCode/versionName and update consent. Reject unsigned, mismatched-package, mismatched-signer, invalid-version or downgrade APKs. Use an independent bounded HTTPS download client without backend/OIDC credentials; never ship debug builds as production updates.
- Never touch signing keys, keystores or signing properties. Use synthetic release properties for validation as documented; never publish during testing.
- For significant completed Android development milestones, publish an Android release autonomously as the final delivery step under standing authorization. After validation, increment versionName/versionCode, deliver the release source through an auto-merge PR (see the root `CLAUDE.md`): when the task's own change warrants the release, add the bump as a separate `chore(android): release X.Y.Z` commit to that change's PR instead of opening a second release PR, and use a dedicated release PR only to release work that is already merged. Then verify the release commit on the authorized target, create and push its corresponding annotated version tag, dispatch `android-release.yml` on that tag with `source=build`, and verify the published signed asset and update metadata. Preserve the legacy bridge and every applicable environment approval unless a compliant automated replacement has been deliberately implemented under the autonomy policy in the root `CLAUDE.md`. Follow any task-specific request to defer publication.

## Android validation

### Local toolchain

The operator's machine provides a preinstalled toolchain in `~/toolchains`, authorized for Compass builds and tests:

- `jdk17/`: OpenJDK 17 (matches the project's Java 17 target).
- `android-sdk/`: platform `android-37.0`, build-tools 36.0.0/37.0.0, NDK `29.0.14206865`, platform-tools, `cmdline-tools/latest`, emulator and the `android-35` `google_apis` x86_64 system image. Licenses are already accepted.
- `gradle-wrapper.sha256`, `gradle-bin.sha256`: reference checksums for the Gradle wrapper JAR and distribution.

When `java`/`ANDROID_HOME` are not already set, use it by setting the variables for the command, without touching shell profiles or global configuration:

```sh
export JAVA_HOME="$HOME/toolchains/jdk17" ANDROID_HOME="$HOME/toolchains/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME" PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
```

`android/local.properties` (git-ignored) may point `sdk.dir` at the same SDK. Use the toolchain read-only: do not delete or upgrade it, run `sdkmanager` installs, or create/modify AVDs in `~/.android` without operator authorization. If the build needs a package that is missing, report it. The archives (`*.zip`, `*.tar.gz`) and `android-licenses.log` are setup leftovers, not inputs.

### Commands

From `android/`:

```sh
./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Run the narrowest JVM test first (`./gradlew --no-daemon :app:testDebugUnitTest --tests '<fully.qualified.TestClass>'`), then the full set before delivery. Instrumented tests (`androidTest`) need a device or emulator: report them as skipped when unavailable instead of claiming they passed. External services must be mockable; routine unit tests must not require public network access.
