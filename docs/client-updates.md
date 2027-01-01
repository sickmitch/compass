# Android distribution and updates

Dromav uses [public stable GitHub Releases](https://github.com/sickmitch/compass/releases/latest). Version tags use `vX.Y.Z`. The release asset is `dromav-X.Y.Z.apk`. Version components are compared numerically. Each new APK must also increase Android’s versionCode.

The production app checks GitHub’s public `/repos/sickmitch/compass/releases/latest` endpoint when foregrounded. A dedicated HTTPS client sends no backend credentials. From 0.28.70, Dromav rechecks while foregrounded at 15-minute intervals and revalidates the cached response with an ETag. Options → Info → Verifica aggiornamenti requests an immediate check, subject to server backoff. A missing release, an unsupported tag or an already-installed version leaves navigation available. Failed checks back off. Rate-limited checks respect GitHub’s retry and reset delays with a one-day ceiling. The debug app skips update checks. For device diagnostics run `adb logcat -s DromavUpdate:I` and foreground the production app. The log records the trigger, throttle or backoff delay, HTTP status, ETag revalidation, installed and available version, or failure category.

The client requires a stable, published release with an uploaded asset at the expected repository URL, a SHA-256 digest and a declared size of at most 256 MiB. It verifies the streamed length, digest, signing identity, production package, version name, increasing code and non-debuggable manifest before handing the file to Android. The user can decline the prompt. Active navigation/PiP defers it. Android requests permission to install from this source and final installation consent.

## Move from Compass to Dromav

Up to 0.44.0 the app was called Compass and had the package `org.compass.cng`. Dromav has the package
`com.dromav.app`, so Android treats it as a different app ([ADR 0048](adr/0048-dromav-identity.md)):

- Compass does not offer Dromav as an update. It looks for an asset named `compass-X.Y.Z.apk` and finds none.
- Download Dromav from Releases and install it. Both apps can stay installed.
- Favorites, vehicle profiles, saved routes, preferences, offline areas and the session stay in Compass.
  Set them up again in Dromav, then uninstall Compass.

Before the first Dromav release:

1. Register the signing certificate for `com.dromav.app` in Android Developer Console. Dromav keeps the signing key of Compass.
2. In Keycloak add `com.dromav.app.oauth:/callback` to the redirect and post-logout URIs of the Android client.
   Keep `org.compass.cng.oauth:/callback` until nobody uses Compass.

## Legacy bridge

Keep `dist/last.txt` and `dist/compass-0.28.67.apk` together on main until the operator retires them. Compass versions
older than 0.28.67 download that file from main. It still installs, but it does not lead to Dromav.
Compare the bridge with its immutable tag using `git diff --exit-code v0.28.67 -- dist/`.

## Release verifier

Run the release verifier with Gradle metadata from the matching tag. It rejects a version
that differs from the checked-out source.

## Publish a stable release

Keep the repository and release assets public. Restrict version tags to release managers.
Restrict the `android-signing` and `android-release` environments to `v*` tags.

Increase versionName and versionCode together in `android/app/build.gradle.kts` and merge the
change into `main`. [`android-tag.yml`](../.github/workflows/android-tag.yml) then waits for the
Security Gates of that commit, creates the annotated tag and dispatches `android-release.yml`
on it with `source=build`, which compiles, signs, verifies and publishes the APK. A version that
is already tagged starts nothing. A version or versionCode that does not increase fails before
the tag exists. If a run stops before the dispatch, rerun it. If publication fails after the
dispatch, rerun the failed jobs of `android-release.yml`. To start the automation by hand, run
`gh workflow run android-tag.yml --ref main`.

### Publish by hand

Use this path only for external signing or when the automation is unavailable.
From the repository root use Git, authenticated GitHub CLI, JDK 17 and Android Build Tools
36.0.0 with ANDROID_HOME set. Set `tag` to the new annotated tag in vX.Y.Z format.

Run the Android unit tests, lint and release assembly on the release commit. For external signing push its tag before the version change reaches `main`, otherwise the automation tags and publishes it first. Choose one publication mode:

- **External signing.** Compile the unsigned production variant using the same API, OIDC, map settings and redirect as the installed app. Sign with the established release identity using Android Build Tools. Keep the keystore and passwords on the signing workstation. Set `tag` to the pushed tag, put the signed APK in the working directory under the canonical filename, then run:

  ```bash
  asset="dromav-${tag#v}.apk"
  bash scripts/verify-release-apk.sh "$tag" "$asset"
  gh release create "$tag" "$asset" --draft --verify-tag --title "Dromav ${tag#v}" --generate-notes
  gh workflow run android-release.yml --ref "$tag" -f source=external-draft
  ```

- **CI build and signing.** Set repository variables `COMPASS_API_BASE_URL` (HTTPS, trailing slash), `COMPASS_OIDC_ISSUER` and `COMPASS_OIDC_CLIENT_ID` to the production values. The optional secret `COMPASS_PLACES_UI_KIT_KEY` enables [Places UI Kit](android.md#places-ui-kit-key). The workflow uses the app’s default map styles. Deployments with custom Gradle settings must pass their existing values in the build job or use external signing. Restrict the `android-signing` environment to trusted release tags. Configure its secrets `KEYSTORE_B64`, `STORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` for the established signing key. Run `gh workflow run android-release.yml --ref "$tag" -f source=build`. Compilation, signing and publication run in separate jobs. Only the publisher can write release contents.

After publication verify the public release without credentials from the matching source tag.

```bash
set -eo pipefail
name="dromav-${tag#v}.apk"
dir=$(mktemp -d)
curl -fsS https://api.github.com/repos/sickmitch/compass/releases/latest |
  jq -er --arg tag "$tag" --arg name "$name" '
    select(.tag_name == $tag and (.draft | not) and (.prerelease | not)) |
    .assets[] | select(.name == $name) | .digest | capture("^sha256:(?<hash>[0-9a-f]{64})$").hash
  ' > "$dir/digest"
curl -fLsS --proto '=https' "https://github.com/sickmitch/compass/releases/download/$tag/$name" -o "$dir/$name"
printf '%s  %s\n' "$(cat "$dir/digest")" "$dir/$name" | sha256sum -c -
bash scripts/verify-release-apk.sh "$tag" "$dir/$name"
```

Keep stable tags and assets immutable. If a published APK needs correction, advance both versions and publish a corrected release. Android blocks downgrades over an installed app.

## Physical-device acceptance

1. Install the first Dromav release next to Compass. Sign in, save a favorite and a vehicle profile, and check that Compass
   still opens with its own data. Record the version with
   `adb shell dumpsys package com.dromav.app | grep -E 'versionCode=|versionName='`.
2. When a higher stable release is available, foreground Dromav outside navigation and allow its check interval to elapse.
   Decline once, then accept at the next prompt. Grant Android's per-source install permission if requested and confirm
   installation.
3. Reopen Dromav, verify the favorite, preferences and profile, then perform an authenticated search after access-token
   expiry with a still-valid refresh session. The update uses the same package and signing identity and preserves the
   existing private storage.
4. Verify that an interrupted download can be retried and that declining leaves navigation usable. Record versions, the
   observed prompts and any redacted error.
