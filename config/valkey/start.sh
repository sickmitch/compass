#!/bin/sh
set -eu

# Keep the password out of the process arguments. /tmp is a private in-memory mount.
umask 077
{
    cat /etc/compass/valkey/valkey.conf
    printf 'maxmemory %s\n' "${VALKEY_MAXMEMORY:-192mb}"
    printf 'requirepass "%s"\n' "${VALKEY_PASSWORD:?}"
} > /tmp/valkey.conf
unset VALKEY_PASSWORD
exec valkey-server /tmp/valkey.conf
