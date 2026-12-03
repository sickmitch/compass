"""Shared budgets and concurrency leases; only ephemeral admission metadata."""
from alembic import op

revision = "0006"
down_revision = "0005"
branch_labels = None
depends_on = None


def upgrade():
    op.execute("""CREATE TABLE security_budgets (
        key varchar(128) NOT NULL, bucket bigint NOT NULL,
        used bigint NOT NULL CHECK (used >= 0), expires_at bigint NOT NULL,
        PRIMARY KEY (key, bucket))""")
    op.execute("CREATE INDEX ix_security_budgets_expiry ON security_budgets(expires_at)")
    op.execute("""CREATE TABLE security_leases (
        key varchar(128) NOT NULL, token varchar(36) NOT NULL,
        expires_at bigint NOT NULL, PRIMARY KEY (key, token))""")
    op.execute("CREATE INDEX ix_security_leases_expiry ON security_leases(expires_at)")


def downgrade():
    op.drop_table("security_leases")
    op.drop_table("security_budgets")
