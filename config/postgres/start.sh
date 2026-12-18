#!/bin/sh
set -eu

if [ "$#" -eq 0 ]; then
    set -- postgres -c config_file=/etc/compass/postgres/postgresql.conf -c 'listen_addresses=*'
    # Existing deployments may still set these explicit overrides in .env.
    for setting in shared_buffers effective_cache_size work_mem maintenance_work_mem \
        autovacuum_work_mem max_worker_processes max_parallel_workers \
        max_parallel_workers_per_gather max_parallel_maintenance_workers; do
        variable="POSTGRES_$(printf '%s' "$setting" | tr '[:lower:]' '[:upper:]')"
        value="$(printenv "$variable" || true)"
        if [ -n "$value" ]; then
            set -- "$@" -c "$setting=$value"
        fi
    done
fi

# Retain the image's verified-cluster check and PostgreSQL initialization.
exec /usr/local/bin/compass-postgres "$@"
