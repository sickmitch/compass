#!/usr/bin/env bash
# Publish docker_host of the current commit as the root of the docker-host branch, which servers clone.
# Each release adds one commit on top of the previous one, so that `git pull` always fast-forwards.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

branch=docker-host
version=$(sed -n 's/^COMPASS_BACKEND_VERSION=//p' docker_host/backend-version.env)
tree=$(git rev-parse HEAD:docker_host)
parent=()
if git ls-remote --exit-code origin "refs/heads/$branch" >/dev/null; then
    git fetch --quiet origin "refs/heads/$branch"
    previous=$(git rev-parse FETCH_HEAD)
    if [[ $(git rev-parse "$previous^{tree}") == "$tree" ]]; then
        echo "$branch already holds these files."
        exit 0
    fi
    parent=(-p "$previous")
else
    # 2 means that the branch does not exist. Anything else is a connection failure.
    test "$?" -eq 2
fi
commit=$(git -c user.name='Compass release automation' \
    -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
    commit-tree "$tree" "${parent[@]}" -m "Compass backend $version" -m "Source: $(git rev-parse HEAD)")
git push origin "$commit:refs/heads/$branch"
