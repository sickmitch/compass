FROM docker:29.10.1-cli-alpine3.24@sha256:4e60c31615e83523afbb59773b25d055c0da9edcd5f80a4c6a6eebad49de1a25 AS trust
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
RUN apt-get -o APT::Update::Error-Mode=any update \
    && apt-get install -y --no-install-recommends python3-venv \
    && python3 -m venv /opt/compass

COPY pyproject.toml README.md LICENSE ./
COPY src ./src
RUN python -m pip install --no-cache-dir . \
    && python -m pip check \
    && python -m pip uninstall -y pip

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
