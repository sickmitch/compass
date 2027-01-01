#!/usr/bin/env bash
# Tag the Android version checked in on main and dispatch its signed publication.
# Run from the repository root on a full checkout of the main commit in GITHUB_SHA.
set -euo pipefail
sha=${GITHUB_SHA:?}
repository=${GITHUB_REPOSITORY:?}
gradle=android/app/build.gradle.kts
[[ ${GITHUB_REF:?} == refs/heads/main && $(git rev-parse HEAD) == "$sha" ]]

version_code() { sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p'; }
fail() { echo "$1" >&2; exit 1; }

version=$(sed -n 's/^ *versionName = "\([^"]*\)"/\1/p' "$gradle")
code=$(version_code < "$gradle")
[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ && $code =~ ^[1-9][0-9]*$ ]] ||
    fail "Invalid Android version $version ($code)."
tag="v$version"

git fetch --quiet --tags origin
if git show-ref --verify --quiet "refs/tags/$tag"; then
    # Most runs end here: the build file changed without a new version.
    if [[ $(git rev-parse "$tag^{commit}") != "$sha" ]]; then
        echo "::notice::$tag already exists on another commit. Nothing to release."
        exit 0
    fi
    # A rerun on the tagged commit resumes a release that was never dispatched.
    runs=$(gh api --method GET "repos/$repository/actions/workflows/android-release.yml/runs" \
        -f branch="$tag" --jq .total_count)
    if [[ $runs != 0 ]]; then
        echo "::notice::The publication of $tag was already dispatched."
        exit 0
    fi
else
    # Tags are immutable: reject a version that publication would refuse before creating one.
    latest=$(git tag --list 'v[0-9]*' --sort=version:refname |
        sed -nE '/^v[0-9]+\.[0-9]+\.[0-9]+$/p' | tail -n 1)
    if [[ -n $latest ]]; then
        [[ $(printf '%s\n' "$tag" "$latest" | sort -V | tail -n 1) == "$tag" ]] ||
            fail "$tag is older than $latest."
        latest_code=$(git show "$latest:$gradle" | version_code)
        [[ $latest_code =~ ^[0-9]+$ && $code -gt $latest_code ]] ||
            fail "versionCode $code must be greater than $latest_code of $latest."
    fi
    bash scripts/require-backend-security-gates.sh
    git -c user.name='Dromav release automation' \
        -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
        tag -a "$tag" -m "Dromav $version" "$sha"
    git push origin "refs/tags/$tag"
fi
# GITHUB_TOKEN tag pushes start no workflow, but it may dispatch one. Running on the tag
# satisfies the v* rule of the signing and publication environments.
gh workflow run android-release.yml --repo "$repository" --ref "$tag" -f source=build
echo "::notice::Dispatched the signed publication of $tag."
