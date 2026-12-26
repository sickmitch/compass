FROM alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e

RUN apk upgrade --no-cache && apk add --no-cache 'pgbouncer~1.26'
USER 10001:10001
ENTRYPOINT ["sh", "/etc/compass/pgbouncer/start.sh"]
# Finish the running transactions. SIGTERM would wait for the API to disconnect.
STOPSIGNAL SIGINT
