ARG BASE_IMAGE=ghcr.io/valhalla/valhalla-scripted:3.8.3@sha256:24ef7955899dececb94e26c6dfb89d64fabfae875f980432694b0261eb6c251b
FROM golang:1.26.12@sha256:5f240956f965ebed294243ca174e775f8357e25d3a7bce8923d69c0909b08f7f AS git-lfs-builder
ARG GIT_LFS_VERSION=3.8.1
ARG GIT_LFS_SOURCE_SHA256=6ab3e7ffa03014f3ca574f06c1df835ccf9e8c079a3c5c1134b95bdff9c106c0

RUN curl -fsSL "https://codeload.github.com/git-lfs/git-lfs/tar.gz/refs/tags/v${GIT_LFS_VERSION}" -o /tmp/git-lfs.tar.gz \
    && printf '%s  %s\n' "$GIT_LFS_SOURCE_SHA256" /tmp/git-lfs.tar.gz | sha256sum -c - \
    && tar -xzf /tmp/git-lfs.tar.gz -C /tmp \
    && cd "/tmp/git-lfs-${GIT_LFS_VERSION}" \
    && go mod edit -require=golang.org/x/net@v0.64.0 -require=github.com/klauspost/compress@v1.20.2 \
    && go mod tidy \
    && go build -trimpath -ldflags="-s -w" -o /usr/local/bin/git-lfs ./git-lfs.go

FROM ${BASE_IMAGE}
ARG OFFLINE_LFS=false
COPY --from=git-lfs-builder /usr/local/bin/git-lfs /usr/local/bin/git-lfs
COPY --from=git-lfs-builder /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/

RUN find /etc/apt -type f \( -name '*.sources' -o -name '*.list' \) \
        -exec sed -i -E 's@http://security\.ubuntu\.com@https://archive.ubuntu.com@g;s@http://((archive|ports)\.ubuntu\.com)@https://\1@g' {} + \
    && apt-get -o APT::Update::Error-Mode=any -o Acquire::Retries=3 update \
    && DEBIAN_FRONTEND=noninteractive apt-get -y upgrade \
    && if [ "$OFFLINE_LFS" = true ]; then \
        apt-get install -y --no-install-recommends ca-certificates git \
        && git-lfs install --skip-repo; \
    fi \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libbrotli1)" ge '1.1.0-2ubuntu0.1' \
    && rm -rf /var/lib/apt/lists/*
