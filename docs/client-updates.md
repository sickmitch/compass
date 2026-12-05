# Android distribution and automatic updates

The client checks the published version in
`https://raw.githubusercontent.com/sickmitch/compass/refs/heads/main/dist/last.txt`.
The file contains one APK filename, for example `compass-0.28.46.apk`.
A newer version prompts for consent; the accepted download comes from
`https://github.com/sickmitch/compass/raw/refs/heads/main/dist/<filename>`.

Foreground checks are throttled; prompts are deferred during navigation/Picture in
Picture. Downloading uses a separate HTTP client without backend credentials, bounded
size/timeouts and private temporary storage. Package identity, increasing version and
signing certificate are checked before handing the APK to Android's installer.
Installation requires Android's per-app unknown-source permission and user confirmation;
it is not silent. Interrupted downloads can be retried after reopening the app.

## Publishing

1. Increase Android versionName/versionCode for a new release.
2. Assemble the release with the final API and OIDC properties. Sign using the established release identity and verify with Android Build Tools `apksigner verify --print-certs`. An unsigned APK requires signing before distribution.
3. For an externally signed build, copy the verified release APK to the versioned filename in `dist` and update `last.txt` only after verification. For a Gradle-signed release, invoke `:app:publishReleaseCompassApk` explicitly. Debug assembly never publishes an update.
4. Publish the APK and pointer together to the main branch; if publication is separate,
   make the APK available before updating the pointer.

The first production OIDC release is 0.28.65. The old 0.28.64 artifact used the debug application ID and its update pointer was retired. Publish the release pointer when the production-signed APK is available. Android installs this release alongside the debug app with separate private data.

## Device acceptance

With an older compatible signed version installed, verify that a newer published APK
prompts once, refusal preserves the current app, acceptance downloads and opens the
Android installer, and saved profiles remain after installation. Verify navigation does
not get interrupted by the prompt. Return version, observed steps and any error message;
never return passwords or signing material. Build success alone does not validate this
end-to-end flow. Historical release evidence remains in Git and the historical gates.
