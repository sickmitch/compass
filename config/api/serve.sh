#!/bin/sh
set -eu

# The admission state and search sessions live in one process.
exec uvicorn compass.api.main:app \
    --host 0.0.0.0 --port 8000 --workers 1 \
    --no-proxy-headers --no-access-log --no-server-header \
    --limit-concurrency "${API_LIMIT_CONCURRENCY:-128}" --timeout-keep-alive 5
