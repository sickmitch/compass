#!/usr/bin/env bash
# Wait for Security Gates on the exact main commit selected for a backend or Android release.
set -euo pipefail

workflow="repos/${GITHUB_REPOSITORY:?}/actions/workflows/security.yml/runs"
sha=${GITHUB_SHA:?}

for ((attempt = 0; attempt < 150; attempt++)); do
    run=$(gh api --method GET "$workflow" -f branch=main -f head_sha="$sha" -F per_page=100 |
        jq -c --arg sha "$sha" --arg repository "$GITHUB_REPOSITORY" '
            [.workflow_runs[] | select(
                .head_sha == $sha and .head_branch == "main" and
                .head_repository.full_name == $repository and
                (.event == "push" or .event == "workflow_dispatch")
            )] | max_by(.run_number)')
    if [[ $(jq -r '.status' <<< "$run") == completed ]]; then
        url=$(jq -er '.html_url' <<< "$run")
        conclusion=$(jq -er '.conclusion' <<< "$run")
        if [[ $conclusion != success ]]; then
            echo "Security Gates for $sha ended with $conclusion. Inspect or rerun $url." >&2
            exit 1
        fi
        if ! jq -e '(.updated_at | fromdateiso8601) >= (now - 86400)' <<< "$run" >/dev/null; then
            echo "Security Gates for $sha are older than 24 hours or have an invalid timestamp. Rerun $url." >&2
            exit 1
        fi
        echo "Reusing Security Gates for $sha from $url"
        exit 0
    fi
    if (( attempt == 0 )); then
        echo "Waiting for Security Gates on main at $sha."
    fi
    sleep 20
done

echo "Timed out waiting for successful Security Gates on main at $sha." >&2
exit 1
