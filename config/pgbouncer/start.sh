#!/bin/bash
set -eu

# Take the address and the login from the runtime DSN, so that no other secret is needed.
# postgresql+psycopg://user:password@host:port/database?sslmode=...
decode() { printf '%b' "$(printf '%s' "$1" | sed 's/\\/\\\\/g; s/%\([0-9A-Fa-f][0-9A-Fa-f]\)/\\x\1/g')"; }
quote() { printf '%s' "$1" | sed "s/$2/$2$2/g"; }

rest=${DATABASE_URL:?}
rest=${rest#*://}
query=
case $rest in *\?*) query=${rest#*\?}; rest=${rest%%\?*} ;; esac
login=${rest%@*}
address=${rest##*@}
database=$(decode "${address#*/}")
address=${address%%/*}
port=5432
case $address in *:*) port=${address##*:}; address=${address%:*} ;; esac
user=$(decode "${login%%:*}")
password=$(decode "${login#*:}")
tls=prefer
case "&$query" in *"&sslmode="*) tls=${query##*sslmode=}; tls=${tls%%&*} ;; esac
case "$user$password$database$address$port$tls" in *"
"*) echo "Invalid character in the database DSN" >&2; exit 1 ;; esac

# Reads may go to replicas. Without any, they use the primary.
read_hosts=${DATABASE_READ_HOSTS:-$address}
connections=${DATABASE_POOLER_CONNECTIONS:-60}
writes=$((connections / 6 + 1))
# The limits that the API sets on its direct connections.
settings="connect_query='SET statement_timeout = 15000; SET lock_timeout = 3000'"
case $database in "" | *[!A-Za-z0-9_-]*) echo "Unsupported database name" >&2; exit 1 ;; esac

umask 077
directory=$(mktemp -d /tmp/pgbouncer.XXXXXX)
printf '"%s" "%s"\n' "$(quote "$user" '"')" "$(quote "$password" '"')" > "$directory/users"
cat > "$directory/pgbouncer.ini" <<EOF
[databases]
$database = host=$address port=$port dbname=$database pool_size=$writes $settings
${database}_read = host=$read_hosts port=$port dbname=$database pool_size=$((connections - writes)) $settings
[pgbouncer]
listen_addr = *
listen_port = ${PGBOUNCER_PORT:-6432}
unix_socket_dir =
auth_type = scram-sha-256
auth_file = $directory/users
pool_mode = transaction
max_client_conn = ${DATABASE_POOLER_CLIENTS:-5000}
query_wait_timeout = 10
server_tls_sslmode = $tls
log_connections = 0
log_disconnections = 0
EOF
unset DATABASE_URL
exec pgbouncer "$directory/pgbouncer.ini"
