#!/usr/bin/env bash
# Run from the repository root with the candidate image already built.
set -euo pipefail
candidate=$(docker compose --env-file docker_host/.env.example config --images db)
export COMPOSE_FILE=tests/fixtures/postgis/compose.yaml
export COMPOSE_PROJECT_NAME="compass-restore-test-$$"
export DB_TEST_IMAGE=postgis/postgis:16-3.5@sha256:94146ac37bc61e2322f88016056c5920729cb8c64c8542ed590af8fc2abdac07
export POSTGRES_PASSWORD
POSTGRES_PASSWORD=$(openssl rand -hex 32)
docker compose up -d
trap 'docker compose down -v' EXIT
for i in {1..120}; do
    if docker compose exec -T db pg_isready -qh 127.0.0.1 -U compass -d compass; then break; fi
    sleep 1
done
psql_source() { docker compose exec -T db psql -X -qv ON_ERROR_STOP=1 -U compass -d compass; }
alembic upgrade head --sql | psql_source
psql_source <<'SQL'
CREATE ROLE restore_reader;
CREATE TABLE tiger_data.restore_fixture (p geometry(Point,4326));
INSERT INTO tiger_data.restore_fixture VALUES (ST_SetSRID(ST_Point(9,45),4326));
GRANT SELECT ON tiger_data.restore_fixture TO restore_reader;
SQL
export DB_TEST_IMAGE="$candidate"
output=$(bash docker_host/scripts/restore-postgis.sh)
echo "$output"
volume=$(sed -n 's/^Restore verified. POSTGIS_DATA_VOLUME=//p' <<< "$output")
[[ $volume =~ ^[0-9a-f]{64}$ ]]
target=$(docker run -d --network none --security-opt no-new-privileges:true \
    -v "$volume:/var/lib/postgresql/data" "$candidate")
trap 'docker rm -f "$target" >/dev/null; docker volume rm "$volume" >/dev/null; docker compose down -v' EXIT
for i in {1..30}; do
    if docker exec "$target" pg_isready -qh 127.0.0.1 -U compass -d compass; then break; fi
    sleep 1
done
result=$(docker exec "$target" psql -XAt -U compass -d compass -c \
    "SELECT ST_AsText(p),has_table_privilege('restore_reader','tiger_data.restore_fixture','SELECT') FROM tiger_data.restore_fixture")
[[ $result == 'POINT(9 45)|t' ]]
