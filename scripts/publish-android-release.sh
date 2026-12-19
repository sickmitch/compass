#!/usr/bin/env bash
set -euo pipefail
tag=${GITHUB_REF_NAME:?}
[[ $GITHUB_REF == "refs/tags/$tag" && $tag =~ ^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(\.[1-9][0-9]*)?$ ]]
[[ $(git rev-parse "$tag^{commit}") == "$(git rev-parse HEAD)" ]]
asset="compass-${tag#v}.apk"
# Require public visibility. Use the workflow token for release metadata so
# shared runner IPs do not depend on the anonymous API quota.
api="repos/$GITHUB_REPOSITORY"
gh api "$api" | jq -e '.private == false and .visibility == "public"' >/dev/null
latest_json=$(mktemp)
trap 'rm -f "$latest_json"' EXIT
if failure=$(gh api "$api/releases/latest" 2>&1 >"$latest_json"); then
  latest=$(jq -er .tag_name "$latest_json")
  if [[ $latest =~ ^v[0-9]+\.[0-9]+\.[0-9]+(\.[0-9]+)?$ ]]; then
    [[ $tag != "$latest" && $(printf '%s\n' "$tag" "$latest" | sort -V | tail -1) == "$tag" ]]
    old_code=$(git show "$latest:android/app/build.gradle.kts" | sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p')
    new_code=$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' android/app/build.gradle.kts)
    [[ $old_code =~ ^[0-9]+$ && $new_code -gt $old_code ]]
  fi
elif [[ "$failure" != *"(HTTP 404)"* ]]; then
  printf '%s\n' "$failure" >&2
  exit 1
fi
case "$SOURCE" in
  bridge) [[ $(cat dist/last.txt) == "$asset" ]]; cp "dist/$asset" "$asset" ;;
  build) mv signed.apk "$asset" ;;
  external-draft)
    gh release view "$tag" --json isDraft,isPrerelease | jq -e '.isDraft and (.isPrerelease|not)' >/dev/null
    gh release download "$tag" --pattern "$asset"
    ;;
  *) exit 1 ;;
esac
bash scripts/verify-release-apk.sh "$tag" "$asset"
bridge=$(cat dist/last.txt)
if [[ $asset == "$bridge" ]]; then
  cmp "$asset" "dist/$bridge"
else
  bridge_version=${bridge#compass-}
  bridge_version=${bridge_version%.apk}
  [[ $(printf '%s\n' "${tag#v}" "$bridge_version" | sort -V | tail -1) == "${tag#v}" ]]
  # The transition APK uses versionCode 113.
  code=$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' android/app/build.gradle.kts)
  [[ $code -gt 113 ]]
fi
if [[ $SOURCE != external-draft ]]; then
  gh release create "$tag" "$asset" --draft --verify-tag --title "Compass ${tag#v}" --generate-notes
fi
digest="sha256:$(sha256sum "$asset" | cut -d' ' -f1)"
release_id=$(gh release view "$tag" --json databaseId --jq '.databaseId')
gh api "repos/$GITHUB_REPOSITORY/releases/$release_id" | jq -e --arg tag "$tag" --arg name "$asset" --arg digest "$digest" \
  '.tag_name == $tag and .draft and (.prerelease|not) and (.assets|length == 1) and .assets[0].name == $name and .assets[0].digest == $digest' >/dev/null
gh release edit "$tag" --draft=false --latest
