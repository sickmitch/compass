ARG BASE_IMAGE=ghcr.io/valhalla/valhalla-scripted:3.8.3@sha256:24ef7955899dececb94e26c6dfb89d64fabfae875f980432694b0261eb6c251b
FROM ${BASE_IMAGE}
ARG OFFLINE_LFS=false
ARG GIT_LFS_VERSION=3.8.1
ARG GIT_LFS_SHA256=e72cf723a4a660438862282e8aecf3885fc8123e88bfcad534cf6b941a354b75

RUN apt-get -o APT::Update::Error-Mode=any update \
    && DEBIAN_FRONTEND=noninteractive apt-get -y upgrade \
    && if [ "$OFFLINE_LFS" = true ]; then \
        apt-get install -y --no-install-recommends ca-certificates curl git \
        && curl -fsSL "https://github.com/git-lfs/git-lfs/releases/download/v${GIT_LFS_VERSION}/git-lfs-linux-amd64-v${GIT_LFS_VERSION}.tar.gz" -o /tmp/git-lfs.tar.gz \
        && printf '%s  %s\n' "$GIT_LFS_SHA256" /tmp/git-lfs.tar.gz | sha256sum -c - \
        && tar -xzf /tmp/git-lfs.tar.gz -C /tmp \
        && install -m 0755 "/tmp/git-lfs-${GIT_LFS_VERSION}/git-lfs" /usr/local/bin/git-lfs \
        && rm -rf /tmp/git-lfs.tar.gz "/tmp/git-lfs-${GIT_LFS_VERSION}"; \
    fi \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libbrotli1)" ge '1.1.0-2ubuntu0.1' \
    && rm -rf /var/lib/apt/lists/*
