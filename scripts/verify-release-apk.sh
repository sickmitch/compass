#!/usr/bin/env bash
# Run from the repository root at the source revision of the release.
set -euo pipefail
tag=${1:?expected vX.Y.Z or vX.Y.Z.N}
apk=${2:?expected signed APK}
version=$(sed -n 's/^ *versionName = "\([^"]*\)"/\1/p' android/app/build.gradle.kts)
code=$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' android/app/build.gradle.kts)
[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(\.[1-9][0-9]*)?$ && $tag == "v$version" && $code =~ ^[1-9][0-9]*$ ]]
[[ -s $apk && $(stat -c %s "$apk") -le 268435456 ]]
sdk="${ANDROID_HOME:?}/build-tools/36.0.0"
metadata=$("$sdk/aapt" dump badging "$apk")
[[ ${metadata%%$'\n'*} == "package: name='org.compass.cng' versionCode='$code' versionName='$version' "* ]]
if grep -q '^application-debuggable' <<<"$metadata"; then exit 1; fi
certs=$("$sdk/apksigner" verify --verbose --print-certs "$apk")
signers=$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' <<<"$certs")
[[ $signers == 9952ef1af8e533cefb55846cf8d6fa639436ebee39552710c49de9ff5f4f9e72 ]]
sha256sum "$apk"
