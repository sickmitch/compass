# Android distribution and updates

Compass uses [public stable GitHub Releases](https://github.com/sickmitch/compass/releases/latest). Version tags use `vX.Y.Z`. The release asset is `compass-X.Y.Z.apk`. Version components are compared numerically. Each new APK must also increase Android’s versionCode.

The production app checks GitHub’s public `/repos/sickmitch/compass/releases/latest` endpoint when foregrounded. A dedicated HTTPS client sends no backend credentials. From 0.28.70, Compass rechecks while foregrounded at 15-minute intervals and revalidates the cached response with an ETag. Options → Info → Verifica aggiornamenti requests an immediate check, subject to server backoff. A missing release, an unsupported tag or an already-installed version leaves navigation available. Failed checks back off. Rate-limited checks respect GitHub’s retry and reset delays with a one-day ceiling. The debug app skips update checks. For device diagnostics run `adb logcat -s CompassUpdate:I` and foreground the production app. The log records the trigger, throttle or backoff delay, HTTP status, ETag revalidation, installed and available version, or failure category.

The client requires a stable, published release with an uploaded asset at the expected repository URL, a SHA-256 digest and a declared size of at most 256 MiB. It verifies the streamed length, digest, signing identity, production package, version name, increasing code and non-debuggable manifest before handing the file to Android. The user can decline the prompt. Active navigation/PiP defers it. Android requests permission to install from this source and final installation consent.

## Legacy bridge

Ship `dist/last.txt` and `dist/compass-0.28.67.apk` in the same commit on main. The old updater downloads that file from main. Version 0.28.67 (code 113) then checks Releases. Keep both files in place until the operator explicitly retires the bridge following device acceptance. Future versions belong in Releases. For the first release all publication modes require the same bytes as the bridge.

## Publish the first release

1. Merge the reviewed migration including the bridge onto the default branch. Configure a protected GitHub environment named `android-release` with release-manager approval and deployment restricted to trusted version tags. Restrict creation and modification of those tags to release managers. Enable GitHub Actions and allow the publication job repository contents write access. The repository and Releases must be public.
2. On a workstation with Git, authenticated GitHub CLI, JDK 17 and Android SDK Build Tools 36.0.0, from the repository root at that exact commit, verify and tag it:

   ```bash
   bash scripts/verify-release-apk.sh v0.28.67 dist/compass-0.28.67.apk
   git tag -a v0.28.67 -m 'Compass Android 0.28.67'
   git push origin refs/tags/v0.28.67
   gh workflow run android-release.yml --ref v0.28.67 -f source=bridge
   gh run list --workflow android-release.yml --limit 3
   ```

   Set `ANDROID_HOME` to the SDK root. Select the matching run, review the target commit and approve its environment. This mode needs only the public APK. The workflow verifies the certificate and manifest, creates a draft, compares GitHub’s uploaded asset digest and explicitly promotes it to latest. A failed upload or verification can leave a draft. Inspect its contents before continuing using `external-draft`.
3. Verify anonymously after publication:

   ```bash
   tag=v0.28.67
   name=compass-0.28.67.apk
   curl -fsS https://api.github.com/repos/sickmitch/compass/releases/latest |
     jq -e --arg tag "$tag" --arg name "$name" '.tag_name==$tag and (.draft|not) and (.prerelease|not) and any(.assets[]; .name==$name and (.digest|startswith("sha256:")))'
   curl -fLsS "https://github.com/sickmitch/compass/releases/download/$tag/$name" -o "/tmp/$name"
   cmp "/tmp/$name" "dist/$name"
   ```

## Subsequent releases

Increase versionName and versionCode together in `android/app/build.gradle.kts`, run the Android unit tests, lint and release assembly, merge and tag the reviewed source. Choose one publication mode:

- **External signing.** Compile the unsigned production variant using the same API, OIDC, map settings and redirect as the installed app. Sign with the established release identity using Android Build Tools. Keep the keystore and passwords on the signing workstation. Set `tag` to the pushed tag, put the signed APK in the working directory under the canonical filename, then run:

  ```bash
  asset="compass-${tag#v}.apk"
  bash scripts/verify-release-apk.sh "$tag" "$asset"
  gh release create "$tag" "$asset" --draft --verify-tag --title "Compass ${tag#v}" --generate-notes
  gh workflow run android-release.yml --ref "$tag" -f source=external-draft
  ```

- **CI build and signing.** Set repository variables `COMPASS_API_BASE_URL` (HTTPS, trailing slash), `COMPASS_OIDC_ISSUER` and `COMPASS_OIDC_CLIENT_ID` to the production values. The workflow uses the app’s default map styles. Deployments with custom Gradle settings must pass their existing values in the build job or use external signing. Restrict the `android-signing` environment to trusted release tags and reviewers. Configure its secrets `KEYSTORE_B64`, `STORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` for the established signing key. Run `gh workflow run android-release.yml --ref "$tag" -f source=build`. Compilation, signing and publication run in separate jobs. Only the publisher can write release contents.

Keep stable tags and assets immutable. If a published APK needs correction, advance both versions and publish a corrected release. Android blocks downgrades over an installed app.

## Physical-device acceptance

1. Start with a production-signed 0.28.66 installation, an active Keycloak session, a saved favorite and a known profile. Record package versions with `adb shell dumpsys package org.compass.cng | grep -E 'versionCode=|versionName='`. Leave app data intact throughout.
2. Once the bridge has reached main, foreground the old app outside navigation and allow its check interval to elapse. Decline once, then accept at the next prompt. Grant Android’s per-source install permission if requested and confirm installation. Expect 0.28.67 / 113. For a separate package-compatibility check use `adb install -r dist/compass-0.28.67.apk`; this bypasses the update flow.
3. Reopen Compass, verify the favorite, preferences and profile, then perform an authenticated search after access-token expiry with a still-valid refresh session. The update uses the same package and signing identity and preserves the existing private storage. No database or Keycloak migration is required.
4. With v0.28.67 latest, expect no further prompt. After a higher signed stable version is actually published, repeat the in-app check after the check interval (six hours on 0.28.67–69). Confirm the new version and retained state. Verify an interrupted download can be retried and that declining leaves navigation usable. Record versions, the observed prompts and any redacted error.
