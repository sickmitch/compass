#!/bin/sh
set -eu

# Hold the lock across exec, including manual Compose jobs.
exec flock --no-fork /build-lock/slot "$@"
