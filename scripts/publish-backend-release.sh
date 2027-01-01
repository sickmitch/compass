#!/usr/bin/env bash
# Invoked by the protected GitHub release job with the approved dispatch SHA.
set -euo pipefail

tag="backend/v$VERSION"
notes="$RUNNER_TEMP/compass-backend-notes.md"
python3 scripts/backend-release.py verify --version "$VERSION" > "$notes"
assert_main() {
    local status
    status=$(gh api "repos/$GITHUB_REPOSITORY/compare/$GITHUB_SHA...main" --jq .status)
    [[ "$status" == identical || "$status" == ahead ]]
}
assert_main
if result=$(gh api --silent "repos/$GITHUB_REPOSITORY/releases/tags/backend%2Fv$VERSION" 2>&1); then
    echo "$tag is already published." >&2
    exit 1
elif [[ "$result" != *"(HTTP 404)"* ]]; then
    printf '%s\n' "$result" >&2
    exit 1
fi

trap 'docker logout ghcr.io >/dev/null 2>&1 || true' EXIT
printf '%s\n' "$GH_TOKEN" | docker login ghcr.io -u "$GITHUB_ACTOR" --password-stdin

compose=(docker compose --env-file docker_host/.env.example --profile routing)
config=$("${compose[@]}" config --format json)
owner_api=$(gh api "repos/$GITHUB_REPOSITORY" --jq '
    (.owner.type | if . == "Organization" then "orgs" else "users" end) + "/" + .owner.login')

# GHCR may return access denied for a package that has never been created.
# Cross-check the corresponding Packages record before treating that as absence.
missing_tag() {
    local image=$1 message=$2 package result
    case "$message" in
        "no such manifest: $image"|*"manifest unknown"*) return 0 ;;
        *denied*|*unauthorized*)
            package=${image%:*}
            package=${package##*/}
            if result=$(gh api "$owner_api/packages/container/$package" 2>&1); then
                return 1
            fi
            [[ "$result" == *"(HTTP 404)"* ]]
            ;;
        *) return 1 ;;
    esac
}

services=(api scheduled-updates)
images=()
upload=()
for service in "${services[@]}"; do
    image=$(jq -er --arg service "$service" '.services[$service].image' <<< "$config")
    case "$service:$image" in
        "api:$COMPASS_API_IMAGE_REPOSITORY:$VERSION"|"scheduled-updates:$COMPASS_SCHEDULER_IMAGE_REPOSITORY:$VERSION") ;;
        *) echo "Unexpected release image for $service" >&2; exit 1 ;;
    esac
    images+=("$image")
    if output=$(docker manifest inspect "$image" 2>&1); then
        # A previous attempt may have pushed this image. Validate and scan it again.
        docker pull "$image"
    elif missing_tag "$image" "$output"; then
        "${compose[@]}" build --pull "$service"
        upload+=("$image")
    else
        printf '%s\n' "$output" >&2
        exit 1
    fi
    labels='{{index .Config.Labels "org.opencontainers.image.version"}} {{index .Config.Labels "org.opencontainers.image.revision"}}'
    test "$(docker image inspect --format "$labels" "$image")" = "$VERSION $GITHUB_SHA"
    .security-tools/grype "docker:$image" --fail-on high
done

assert_main
for image in "${upload[@]}"; do
    # Actions concurrency covers all managed publications. Fail if a tag appeared meanwhile.
    if output=$(docker manifest inspect "$image" 2>&1); then
        echo "Image tag already exists: $image" >&2
        exit 1
    elif ! missing_tag "$image" "$output"; then
        printf '%s\n' "$output" >&2
        exit 1
    fi
    docker push "$image"
done
assert_main

printf '\n### Images\n\n' >> "$notes"
for image in "${images[@]}"; do
    repository="${image%:*}"
    digest=$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$image" |
        awk -v prefix="$repository@" 'index($0, prefix)==1 {print; exit}')
    test -n "$digest"
    printf -- '- `%s` (`%s`)\n' "$image" "$digest" >> "$notes"
done

gh auth setup-git
if git show-ref --verify --quiet "refs/tags/$tag"; then
    test "$(git rev-parse "$tag^{}")" = "$GITHUB_SHA"
else
    git -c user.name='Compass release automation' \
        -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
        tag -a "$tag" -m "Compass backend $VERSION"
    git push origin "refs/tags/$tag"
fi
# Servers follow this branch, so update it only when the images are available.
bash scripts/publish-host-branch.sh
gh release create "$tag" --verify-tag --latest=false --title "Compass backend $VERSION" --notes-file "$notes"
