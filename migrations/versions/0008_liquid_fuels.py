"""Admit gasoline and diesel next to the gas products of each physical station."""

import sqlalchemy as sa
from alembic import op

revision = "0008"
down_revision = "0007"
branch_labels = None
depends_on = None

GAS_FUEL_UNIT = "(fuel_type = 'cng' AND unit = 'kg') OR (fuel_type = 'lpg' AND unit = 'l')"
FUEL_UNIT = (
    "(fuel_type = 'cng' AND unit = 'kg') "
    "OR (fuel_type IN ('lpg', 'gasoline', 'diesel') AND unit = 'l')"
)


def _replace_checks(mask: str, unit: str, fuels: str) -> None:
    checks = [(table, f"ck_{table}_fuel_mask", mask) for table in ("stations", "osm_cng_features")]
    checks += [
        (table, f"ck_{table}_fuel_unit", unit)
        for table in ("raw_mimit_cng_prices", "station_prices")
    ]
    checks.append(("station_current_prices", "ck_station_current_prices_fuel_type", fuels))
    for table, name, condition in checks:
        op.drop_constraint(name, table, type_="check")
        op.create_check_constraint(name, table, condition)


def upgrade() -> None:
    _replace_checks(
        "fuel_mask BETWEEN 1 AND 15", FUEL_UNIT,
        "fuel_type IN ('cng', 'lpg', 'gasoline', 'diesel')",
    )


def downgrade() -> None:
    # The previous ETL gives CNG to any station or feature it cannot classify. Stop it from
    # normalizing runs that carry liquid fuels: it re-imports the source under its own digest.
    # Releasing the run digest lets a later upgrade import the same source again.
    op.execute(
        "UPDATE ingestion_runs SET status = 'superseded', "
        "snapshot_sha256 = 'superseded-' || id WHERE status = 'completed' AND id IN "
        "(SELECT ingestion_run_id FROM raw_mimit_cng_prices "
        "WHERE fuel_type IN ('gasoline', 'diesel'))"
    )
    op.execute(sa.text(
        "UPDATE ingestion_runs SET status = 'superseded', "
        "snapshot_sha256 = 'superseded-' || id WHERE status = 'completed' "
        "AND source_name = 'osm_cng' "
        "AND metrics ->> 'content_identity_version' = 'osm-cng-pbf-v3'"
    ))
    # Without this index each deleted raw price scans the whole price history.
    op.create_index(
        "ix_downgrade_0008_raw_price", "station_prices", ["current_raw_mimit_price_id"]
    )
    # The exact source files stay in raw_source_snapshots.
    for table in ("station_current_prices", "station_prices", "raw_mimit_cng_prices"):
        op.execute(f"DELETE FROM {table} WHERE fuel_type IN ('gasoline', 'diesel')")
    op.drop_index("ix_downgrade_0008_raw_price", table_name="station_prices")
    for table in ("stations", "osm_cng_features"):
        op.execute(f"UPDATE {table} SET is_active = false, fuel_mask = 1 WHERE fuel_mask & 3 = 0")
        op.execute(f"UPDATE {table} SET fuel_mask = fuel_mask & 3 WHERE fuel_mask > 3")
    _replace_checks("fuel_mask BETWEEN 1 AND 3", GAS_FUEL_UNIT, "fuel_type IN ('cng', 'lpg')")
