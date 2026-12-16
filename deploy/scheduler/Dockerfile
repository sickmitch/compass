FROM docker:29.10.2-cli-alpine3.25@sha256:cc8dfc3346c62e18fef4a763004e6a4a09edbe23c2796b5a531bc416fea27439 AS cli
# Build the published Compose version with the fixed Go toolchain and networking module.
FROM golang:1.27.5@sha256:69a66737734b5ce5a8fd0d5f4a6f2cfa052d4c5771d9617947b0603680551deb AS compose
ADD --checksum=sha256:5ed75d95a0aface6495a2aefc0a46c1fb56d0889abdf0840dc02c372a2ae7430 \
    https://codeload.github.com/docker/compose/tar.gz/refs/tags/v5.8.1 /tmp/compose.tar.gz
RUN tar -xzf /tmp/compose.tar.gz -C /tmp \
    && cd /tmp/compose-5.8.1 \
    && go mod edit -require=golang.org/x/net@v0.64.0 \
    && CGO_ENABLED=0 GOTOOLCHAIN=local go build -mod=mod -trimpath -tags e2e \
        -ldflags '-s -w -X github.com/docker/compose/v5/internal.Version=v5.8.1' \
        -o /docker-compose ./cmd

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
COPY --from=compose /tmp/compose-5.8.1/LICENSE /usr/share/doc/compass-docker-compose/LICENSE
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
