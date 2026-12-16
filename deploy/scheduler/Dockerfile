FROM docker:29.10.1-cli-alpine3.24@sha256:4e60c31615e83523afbb59773b25d055c0da9edcd5f80a4c6a6eebad49de1a25 AS cli
FROM docker/compose-bin:v5.8.1@sha256:37ba7d58d1177e10aa5a1bd0053aab6b8c4e09f20f24f5f27b5684bd430164cb AS compose
FROM ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391

COPY --from=cli /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
RUN sed -i -E 's@http://security\.ubuntu\.com@https://archive.ubuntu.com@g;s@http://((archive|ports)\.ubuntu\.com)@https://\1@g' \
        /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o APT::Update::Error-Mode=any -o Acquire::Retries=3 update \
    && DEBIAN_FRONTEND=noninteractive apt-get -y upgrade \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ca-certificates python3 tzdata \
    && rm -rf /var/lib/apt/lists/*

COPY --from=cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=compose /docker-compose /usr/local/lib/docker/cli-plugins/docker-compose
ARG COMPASS_BACKEND_VERSION
ARG COMPASS_BUILD_REVISION
LABEL org.opencontainers.image.title="Compass scheduler" \
      org.opencontainers.image.source="https://github.com/sickmitch/compass" \
      org.opencontainers.image.version="${COMPASS_BACKEND_VERSION}" \
      org.opencontainers.image.revision="${COMPASS_BUILD_REVISION}"
COPY src/compass/backend-version.env /opt/compass/backend-version.env
RUN test -n "$COMPASS_BACKEND_VERSION" \
    && grep -Fxq "COMPASS_BACKEND_VERSION=$COMPASS_BACKEND_VERSION" /opt/compass/backend-version.env
COPY scripts/scheduled-update.py scripts/watchdog.py scripts/watchdog_docker.py /opt/compass/
ENV PYTHONUNBUFFERED=1 \
    COMPASS_VERSION_FILE=/opt/compass/backend-version.env \
    COMPASS_REPOSITORY=/workspace \
    COMPASS_UPDATE_STATE=/state
ENTRYPOINT ["python3", "/opt/compass/scheduled-update.py"]
CMD ["serve"]
