FROM docker:29.10.2-cli-alpine3.25@sha256:cc8dfc3346c62e18fef4a763004e6a4a09edbe23c2796b5a531bc416fea27439 AS trust
FROM ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391 AS base

COPY --from=trust /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
RUN sed -i -E 's@http://security\.ubuntu\.com@https://archive.ubuntu.com@g;s@http://((archive|ports)\.ubuntu\.com)@https://\1@g' \
        /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o APT::Update::Error-Mode=any -o Acquire::Retries=3 update \
    && DEBIAN_FRONTEND=noninteractive apt-get -y upgrade \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        ca-certificates libstdc++6 python3 \
    && rm -rf /var/lib/apt/lists/*

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PATH="/opt/compass/bin:${PATH}"

WORKDIR /app

FROM base AS build
# Bootstrap pip outside the venv so the runtime stays pip-free.
ADD --checksum=sha256:f3b60b20ffaadd4415ed7957212a38ac63fa4c5fa375bd0f4a797777940fad13 \
    https://files.pythonhosted.org/packages/07/25/ee8c38ae72d66b844ce8eb9711ba905dba21ca1a8a0c960057c41cd23337/pip-26.3-py3-none-any.whl \
    /tmp/pip-bootstrap.whl
RUN python3 -m venv --without-pip /opt/compass \
    && python3 -m zipfile -e /tmp/pip-bootstrap.whl /tmp/pip-bootstrap

COPY pyproject.toml README.md LICENSE ./
COPY src ./src
RUN export PYTHONPATH=/tmp/pip-bootstrap \
    && python -m pip install --no-cache-dir . \
    && python -m pip check

FROM base AS runtime
ARG COMPASS_BACKEND_VERSION
ARG COMPASS_BUILD_REVISION
LABEL org.opencontainers.image.title="Compass API" \
      org.opencontainers.image.source="https://github.com/sickmitch/compass" \
      org.opencontainers.image.version="${COMPASS_BACKEND_VERSION}" \
      org.opencontainers.image.revision="${COMPASS_BUILD_REVISION}"
RUN groupadd --system --gid 10001 compass \
    && useradd --system --uid 10001 --gid compass --home-dir /nonexistent compass \
    && install -d -o compass -g compass /osm-cache
COPY --from=build /opt/compass /opt/compass
RUN test -n "$COMPASS_BACKEND_VERSION" \
    && test "$(python -c 'from compass import __version__; print(__version__)')" = "$COMPASS_BACKEND_VERSION"
COPY alembic.ini ./
COPY migrations ./migrations

USER compass
CMD ["uvicorn", "compass.api.main:app", "--host", "0.0.0.0", "--port", "8000"]
