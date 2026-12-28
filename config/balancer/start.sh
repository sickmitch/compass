#!/bin/sh
set -eu

# Usage: start.sh api|valhalla|gateway
# Node lists are host:port entries separated by spaces or commas.
# VALHALLA_NODE_CALLS: calls that each router runs at once; auto or nothing sets no limit.
# VALHALLA_WORKERS: routers of other hosts, each with its own limit, as host:port*calls.
role=${1:?}
port=${BALANCER_PORT:-}
config=$(mktemp /tmp/balancer.XXXXXX)

check_node() {
    case $1 in
        *[!A-Za-z0-9._:-]* | :* | *: | *:*:*) echo "Invalid node: $1" >&2; exit 1 ;;
        *:*) ;;
        *) echo "Missing port in node: $1" >&2; exit 1 ;;
    esac
}

servers() { # nodes, calls at once for each node
    number=0
    for node in $(printf '%s' "$1" | tr ',' ' '); do
        check_node "$node"
        number=$((number + 1))
        echo "    server node$number $node${2:+ maxconn $2}"
    done
    [ "$number" -gt 0 ] || { echo "No nodes configured for $role" >&2; exit 1; }
}

workers() { # routers of other hosts
    number=0
    set -f
    for worker in $(printf '%s' "$1" | tr ',' ' '); do
        node=${worker%\**}
        check_node "$node"
        case $worker in *\**) limit=${worker##*\*} ;; *) limit= ;; esac
        case $limit in
            '' | *[!0-9]* | 0*) echo "Write the worker as host:port*calls: $worker" >&2; exit 1 ;;
        esac
        number=$((number + 1))
        # A stopped node fails so fast that it would attract every waiting call: drop it at once. Its
        # gateway may still accept the connection, so look at the answers too.
        echo "    server worker$number $node maxconn $limit observe layer7 error-limit 1 on-error mark-down"
    done
}

routers() { # backend name
    cat <<EOF
backend $1
    # With limits, leastconn sometimes queues a call although a node is free. Taking turns does not.
    balance $([ -n "$calls" ] && echo roundrobin || echo leastconn)
    # Routing calls only read, so another node can answer one that a stopping node dropped.
    retry-on conn-failure empty-response
    # A plan asks for many matrices at once and tells how long ago it began. They wait here, not in the
    # router, so that short calls pass first and the oldest plan ends as early as possible.
    http-request set-priority-class int(1) if { req.hdr(x-compass-plan-age) -m found }
    http-request set-priority-offset req.hdr(x-compass-plan-age),neg if { req.hdr(x-compass-plan-age) -m found }
    # As long as the API waits for a whole plan.
    timeout queue 90s
    # The check waits behind the running calculations.
    timeout check 60s
    option httpchk
    http-check send meth GET uri /status ver HTTP/1.1 hdr Host 127.0.0.1
    http-check expect status 200
EOF
    servers "${VALHALLA_NODES:?}" "$calls"
}

api_nodes() { # backend name, nodes
    cat <<EOF
backend $1
    balance leastconn
    # Requests may have effects, so repeat only those that never reached a node.
    retry-on conn-failure
    option httpchk
    http-check send meth GET uri /health/live ver HTTP/1.1 hdr Host 127.0.0.1
    http-check expect status 200
EOF
    servers "$2"
}

forward() { # name, port, target: raw TCP for the private link between hosts
    cat <<EOF
listen $1
    mode tcp
    no log
    no option http-server-close
    timeout client 1h
    timeout server 1h
    bind :$2
    server target $3
EOF
}

{
    echo "global"
    echo "    log stdout format raw local0 notice"
    echo "    maxconn ${BALANCER_CONNECTIONS:-10000}"
    echo "    hard-stop-after 8s"
    # Retrying a routing call needs the whole request in one buffer.
    echo "    tune.bufsize 65536"
    # HAProxy counts the CPUs of the host. Follow the quota of the container instead.
    if read -r quota period 2>/dev/null < /sys/fs/cgroup/cpu.max && [ "$quota" != max ]; then
        echo "    nbthread $(((quota + period - 1) / period))"
    fi
    cat "$(dirname "$0")/base.cfg"
    case $role in
        api)
            cat <<EOF
frontend api
    no log
    bind :${port:-8000}
    # One header, with the direct peer last. The API decides which addresses it trusts.
    http-request set-header X-Forwarded-For "%[req.fhdr(x-forwarded-for)], %[src]" if { req.fhdr(x-forwarded-for) -m found }
    http-request set-header X-Forwarded-For "%[src]" unless { req.fhdr(x-forwarded-for) -m found }
    use_backend package-nodes if { path_beg /api/v1/offline-routing/ }
    default_backend api-nodes
EOF
            api_nodes api-nodes "${API_NODES:?}"
            # Offline packages are files of the main host.
            api_nodes package-nodes "${API_PACKAGE_NODES:-$API_NODES}"
            ;;
        valhalla)
            calls=${VALHALLA_NODE_CALLS:-auto}
            case $calls in
                auto) calls= ;;
                *[!0-9.]* | .* | *.*.*) echo "Invalid VALHALLA_NODE_CALLS: $calls" >&2; exit 1 ;;
                # Part of a CPU adds a worker, as in valhalla-datasets.py.
                *.*[1-9]*) calls=$((${calls%.*} + 1)) ;;
                *) calls=${calls%.*} ;;
            esac
            [ "$calls" != 0 ] || { echo "VALHALLA_NODE_CALLS must be positive" >&2; exit 1; }
            cat <<EOF
frontend valhalla
    no log
    bind :${port:-8002}
    option http-buffer-request
    default_backend valhalla-nodes
EOF
            if [ -n "${VALHALLA_WORKERS:-}" ]; then
                # Two maps must not answer the same plan. graph-share compares them.
                cat <<EOF
    use_backend valhalla-local if { nbsrv(same-graph) eq 0 }
backend same-graph
    timeout check 30s
    option httpchk
    http-check send meth GET uri /workers ver HTTP/1.1 hdr Host graph-share
    http-check expect status 200
    server graph ${GRAPH_SHARE:-graph-share:8003} inter 1s fall 1
EOF
                routers valhalla-local
            fi
            routers valhalla-nodes
            workers "${VALHALLA_WORKERS:-}"
            ;;
        gateway)
            forward valkey 6379 valkey:6379
            forward pgbouncer 6432 pgbouncer:6432
            forward api 8001 api:8000
            forward valhalla 8002 valhalla:8002
            forward graph-share 8003 graph-share:8003
            ;;
        *) echo "Unknown role: $role" >&2; exit 1 ;;
    esac
} > "$config"
exec haproxy -db -f "$config"
