-- Run with psql after migrations in a dedicated Compass database, with operator approval.
-- The three logins must already exist; this script never handles passwords or changes owners.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA public TO compass_runtime, compass_etl;
GRANT SELECT ON stations, station_current_prices, station_prices, station_osm_links,
    osm_cng_features, enforcement_controls, enforcement_associations,
    ingestion_runs, reconciliation_runs TO compass_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON security_budgets, security_leases TO compass_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON raw_source_snapshots, ingestion_runs,
    raw_mimit_stations, raw_mimit_cng_prices, raw_osm_cng_features, stations,
    osm_cng_features, station_prices, station_current_prices, reconciliation_runs,
    reconciliation_results, reconciliation_candidates, station_osm_links,
    enforcement_imports, enforcement_controls, enforcement_associations TO compass_etl;
GRANT SELECT ON station_match_overrides TO compass_etl;
-- Only sequences owned by columns on application tables writable by the ETL role.
SELECT format('GRANT USAGE ON SEQUENCE %s TO compass_etl', seq.oid::regclass)
FROM pg_class seq
JOIN pg_depend dep ON dep.objid = seq.oid AND dep.classid = 'pg_class'::regclass
    AND dep.refclassid = 'pg_class'::regclass AND dep.deptype IN ('a', 'i')
JOIN pg_class tab ON dep.refobjid = tab.oid
WHERE seq.relkind = 'S' AND tab.relnamespace = 'public'::regnamespace
    AND has_table_privilege('compass_etl', tab.oid, 'INSERT')
\gexec
COMMIT;
