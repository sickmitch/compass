ARG BASE_IMAGE=ghcr.io/valhalla/valhalla-scripted:3.8.3@sha256:24ef7955899dececb94e26c6dfb89d64fabfae875f980432694b0261eb6c251b
FROM ${BASE_IMAGE}
ARG OFFLINE_LFS=false

RUN apt-get -o APT::Update::Error-Mode=any update \
    && DEBIAN_FRONTEND=noninteractive apt-get -y upgrade \
    && if [ "$OFFLINE_LFS" = true ]; then \
        apt-get install -y --no-install-recommends git git-lfs; \
    fi \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libbrotli1)" ge '1.1.0-2ubuntu0.1' \
    && rm -rf /var/lib/apt/lists/*
