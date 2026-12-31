#!/bin/sh
set -eu
if [ "$POSTGRES_DB" != template_postgis ]; then
    psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres \
        -c 'CREATE DATABASE template_postgis IS_TEMPLATE true'
fi
for db in template_postgis "$POSTGRES_DB"; do
    psql -X --set=ON_ERROR_STOP=1 --username="$POSTGRES_USER" --dbname="$db" <<'SQL'
CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS fuzzystrmatch;
CREATE EXTENSION IF NOT EXISTS postgis_topology;
CREATE EXTENSION IF NOT EXISTS postgis_tiger_geocoder;
SQL
done
touch "$PGDATA/.compass-noble-pg16"
