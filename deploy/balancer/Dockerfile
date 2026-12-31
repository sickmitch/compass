FROM haproxy:3.4.10-alpine3.25@sha256:eb760ad68bff4bef110822057c299adf13919dcf21bcd4883e16516e8c7f9388

USER root
RUN apk upgrade --no-cache
USER 99:99
ENTRYPOINT ["sh", "/etc/compass/balancer/start.sh"]
# Finish the running requests. As the first process, HAProxy ignores SIGTERM.
STOPSIGNAL SIGUSR1
