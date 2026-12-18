"""Track the fuels available at each existing physical station."""

import sqlalchemy as sa
from alembic import op

revision = "0007"
down_revision = "0006"
branch_labels = None
depends_on = None

PRICE_FUEL_UNIT = "(fuel_type = 'cng' AND unit = 'kg') OR (fuel_type = 'lpg' AND unit = 'l')"


def upgrade() -> None:
    for table in ("stations", "osm_cng_features"):
        op.add_column(
            table, sa.Column("fuel_mask", sa.Integer(), server_default="1", nullable=False)
        )
        op.create_check_constraint(f"ck_{table}_fuel_mask", table, "fuel_mask BETWEEN 1 AND 3")
    for table in ("raw_mimit_cng_prices", "station_prices"):
        op.create_check_constraint(f"ck_{table}_fuel_unit", table, PRICE_FUEL_UNIT)
    op.create_check_constraint(
        "ck_station_current_prices_fuel_type",
        "station_current_prices",
        "fuel_type IN ('cng', 'lpg')"
    )


def downgrade() -> None:
    # Old deployments select every active station as CNG.
    op.execute("UPDATE stations SET is_active = false WHERE (fuel_mask & 1) = 0")
    op.execute("UPDATE osm_cng_features SET is_active = false WHERE (fuel_mask & 1) = 0")
    op.drop_constraint(
        "ck_station_current_prices_fuel_type", "station_current_prices", type_="check"
    )
    for table in ("raw_mimit_cng_prices", "station_prices"):
        op.drop_constraint(f"ck_{table}_fuel_unit", table, type_="check")
    for table in ("stations", "osm_cng_features"):
        op.drop_constraint(f"ck_{table}_fuel_mask", table, type_="check")
        op.drop_column(table, "fuel_mask")
