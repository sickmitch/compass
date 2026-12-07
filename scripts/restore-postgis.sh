#!/usr/bin/env bash
# Copy the running source cluster into a new, isolated named volume.
set -euo pipefail

source_id=$(docker compose ps -q db)
image=$(docker compose config --images db)
: "${source_id:?The Compose db service must be running}"
source_psql() {
    docker exec "$source_id" sh -ec 'exec psql -X -At -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"' sh "$@"
}
owner=$(source_psql -c 'SELECT rolname FROM pg_roles WHERE oid=10')
database=$(source_psql -c 'SELECT current_database()')
# pg_dumpall uses a quoted identifier when --quote-all-identifiers is enabled.
create_owner=$(source_psql -c "SELECT 'CREATE ROLE ' || chr(34) || replace(rolname, chr(34), repeat(chr(34),2)) || chr(34) || ';' FROM pg_roles WHERE oid=10")
[[ "$owner" != *$'\n'* ]] || { echo 'Multiline bootstrap role is unsupported' >&2; exit 1; }
project=$(docker inspect --format '{{ index .Config.Labels "com.docker.compose.project" }}' "$source_id")
volume=$(docker volume create --label "com.docker.compose.project=$project" --label com.docker.compose.volume=postgres_data)
echo "New restore volume: $volume"
# initdb runs with a temporary password. pg_dumpall restores the real role hashes.
export POSTGRES_PASSWORD
POSTGRES_PASSWORD=$(openssl rand -hex 32)
target=$(docker run -d --network none -e POSTGRES_PASSWORD -e "POSTGRES_USER=$owner" -e POSTGRES_DB=postgres \
    --mount "type=volume,source=$volume,target=/var/lib/postgresql/data" \
    --tmpfs /docker-entrypoint-initdb.d:ro "$image")
unset POSTGRES_PASSWORD
trap 'docker stop --time 120 "$target" >/dev/null && docker rm "$target" >/dev/null' EXIT
ready=false
for attempt in {1..120}; do
    if docker exec "$target" pg_isready -qh 127.0.0.1 -U "$owner" -d postgres; then ready=true; break; fi
    if [[ $(docker inspect -f '{{.State.Running}}' "$target") != true ]]; then break; fi
    sleep 1
done
if [[ $ready != true ]]; then docker logs --tail 20 "$target" >&2; exit 1; fi

# initdb already created precisely this role. Keep its ALTER ROLE (including
# its password) and copy everything after CREATE verbatim, including COPY data.
skip_existing_owner() {
    local line
    while IFS= read -r line; do
        if [[ $line == "$create_owner" ]]; then cat; return; fi
        if [[ $line == '-- Databases' ]]; then break; fi
        printf '%s\n' "$line"
    done
    echo 'Could not identify the bootstrap role in pg_dumpall output' >&2
    return 1
}
dest_psql() { docker exec -i "$target" psql -X -qAt -v ON_ERROR_STOP=1 -U "$owner" "$@"; }
docker exec "$source_id" pg_dumpall --quote-all-identifiers -U "$owner" |
    skip_existing_owner | dest_psql -d postgres >/dev/null

# Catch partial restores, changed role assignments and unexpected collation drift.
inventory="SELECT datname,pg_get_userbyid(datdba),datistemplate,datcollate,datctype
           FROM pg_database ORDER BY datname COLLATE \"C\""
counts="SELECT version_num,(SELECT count(*) FROM stations),(SELECT count(*) FROM station_prices)
        FROM alembic_version"
roles="SELECT rolname,rolsuper,rolcanlogin,rolinherit,rolreplication,rolbypassrls FROM pg_roles
       WHERE rolname !~ '^pg_' ORDER BY rolname COLLATE \"C\""
for query in "$inventory" "$counts" "$roles" 'SELECT extname FROM pg_extension ORDER BY extname COLLATE "C"'; do
    before=$(source_psql -c "$query")
    after=$(dest_psql -d "$database" -c "$query")
    if [[ $before != "$after" ]]; then
        echo 'Source/restore mismatch. Verify writers were paused and inspect the retained copy.' >&2
        exit 1
    fi
done
# Compare populated TIGER data tables without printing their contents.
tiger_counts=$(cat <<'SQL'
SELECT format('SELECT %L, count(*) FROM %I.%I', relname, 'tiger_data', relname)
FROM pg_class WHERE relnamespace = to_regnamespace('tiger_data') AND relkind IN ('r','p')
ORDER BY relname COLLATE "C"
\gexec
SQL
)
before=$(printf '%s\n' "$tiger_counts" | docker exec -i "$source_id" psql -X -qAt -v ON_ERROR_STOP=1 -U "$owner" -d "$database")
after=$(printf '%s\n' "$tiger_counts" | dest_psql -d "$database")
[[ $before == "$after" ]] || { echo 'TIGER data table counts differ' >&2; exit 1; }
drift=$(dest_psql -d "$database" -c 'SELECT datname FROM pg_database WHERE datallowconn AND datcollversion IS DISTINCT FROM pg_database_collation_actual_version(oid)')
[[ -z $drift ]] || { echo "Collation mismatch: $drift" >&2; exit 1; }
dest_psql -d "$database" -c 'SELECT extname, extversion FROM pg_extension ORDER BY extname'
dest_psql -d "$database" -c "$counts"
docker exec "$target" touch /var/lib/postgresql/data/.compass-noble-pg16
docker stop --time 120 "$target" >/dev/null
docker rm "$target" >/dev/null
trap - EXIT
echo "Restore verified. POSTGIS_DATA_VOLUME=$volume"
