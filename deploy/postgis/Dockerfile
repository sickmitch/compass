FROM docker:29.10.2-cli-alpine3.25@sha256:cc8dfc3346c62e18fef4a763004e6a4a09edbe23c2796b5a531bc416fea27439 AS trust
FROM postgres:16-bookworm@sha256:cd0e9518bda5f2ea667ff84d22795d089720c883f288e215d97ce57437e8ef37 AS upstream
FROM ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391

COPY --from=upstream /usr/local/share/keyrings/postgres.gpg.asc /usr/local/share/keyrings/postgres.gpg.asc
COPY --from=upstream /usr/local/bin/docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh
COPY --from=trust /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/

RUN set -eu; export DEBIAN_FRONTEND=noninteractive; \
    sed -i -E 's@http://security\.ubuntu\.com@https://archive.ubuntu.com@g;s@http://((archive|ports)\.ubuntu\.com)@https://\1@g' \
        /etc/apt/sources.list.d/ubuntu.sources; \
    apt-get -o APT::Update::Error-Mode=any -o Acquire::Retries=3 update; apt-get -y upgrade; \
    apt-get install -y --no-install-recommends ca-certificates locales; \
    echo 'en_US.UTF-8 UTF-8' > /etc/locale.gen; locale-gen; \
    echo 'deb [signed-by=/usr/local/share/keyrings/postgres.gpg.asc] https://apt.postgresql.org/pub/repos/apt noble-pgdg main' > /etc/apt/sources.list.d/pgdg.list; \
    apt-get -o APT::Update::Error-Mode=any update; \
    apt-get install -y --no-install-recommends postgresql-common; \
    echo 'create_main_cluster = false' >> /etc/postgresql-common/createcluster.conf; \
    apt-get install -y --no-install-recommends postgresql-16 \
        postgresql-16-postgis-3=3.7.0+dfsg-2.pgdg24.04+1 \
        postgresql-16-postgis-tiger-geocoder=2025.2-2.pgdg24.04+1; \
    rm -rf /var/lib/apt/lists/*; \
    install -d -o postgres -g postgres -m 0700 /var/lib/postgresql/data; \
    install -d -o postgres -g postgres -m 3775 /var/run/postgresql

ENV LANG=en_US.utf8 PG_MAJOR=16 PGDATA=/var/lib/postgresql/data PATH=/usr/lib/postgresql/16/bin:${PATH}
COPY start.sh /usr/local/bin/compass-postgres
COPY init.sh /docker-entrypoint-initdb.d/10-compass.sh
USER postgres
ENTRYPOINT ["/usr/local/bin/compass-postgres"]
CMD ["postgres", "-c", "listen_addresses=*"]
STOPSIGNAL SIGINT
