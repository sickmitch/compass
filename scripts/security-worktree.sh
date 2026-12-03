#!/usr/bin/env bash
# Scan release inputs including pending additions without reading ignored deployment secrets.
set -eu -o pipefail
cd "$(git rev-parse --show-toplevel)"
scan_dir=$(mktemp -d)
trap 'rm -rf -- "$scan_dir"' EXIT
git ls-files -z --cached --others --exclude-standard |
while IFS= read -r -d '' tracked; do
    if [[ -f "$tracked" && ! -L "$tracked" ]]; then
        mkdir -p -- "$scan_dir/$(dirname -- "$tracked")"
        cp --reflink=auto -- "$tracked" "$scan_dir/$tracked"
    fi
done
.security-tools/gitleaks dir "$scan_dir" --redact=100 --no-banner --exit-code=1 "$@"
