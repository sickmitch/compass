#!/bin/sh
set -eu

export PGPASSWORD="$POSTGRES_PASSWORD" PGCONNECT_TIMEOUT=3
exec psql -X -w -qAt -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
    -v ON_ERROR_STOP=1 -c 'SELECT 1' >/dev/null
