#!/bin/sh
set -eu
if [ -s "$PGDATA/PG_VERSION" ] && [ ! -f "$PGDATA/.compass-noble-pg16" ]; then
    echo "Existing cluster uses an unverified runtime. Restore a logical backup into a separate volume." >&2
    exit 1
fi
exec docker-entrypoint.sh "$@"
