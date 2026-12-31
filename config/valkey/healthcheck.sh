#!/bin/sh
set -eu

test "$(VALKEYCLI_AUTH="$VALKEY_PASSWORD" valkey-cli -h 127.0.0.1 ping)" = PONG
