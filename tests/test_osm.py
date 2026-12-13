from decimal import Decimal
from pathlib import Path

from compass.etl.osm import cng_feature_collection_sha256, parse_cng_features

FIXTURES = Path(__file__).parent / "fixtures"


def test_parse_osm_nodes_and_way_centers() -> None:
    result, observed_at = parse_cng_features((FIXTURES / "osm_cng.json").read_bytes())
    assert result.rows_seen == 3
    assert len(result.records) == 2
    assert result.records[0].osm_type == "node"
    assert result.records[0].tags["opening_hours"] == "Mo-Su 06:00-22:00"
    assert result.records[1].latitude == Decimal("44.4949")
    assert observed_at is not None
    assert observed_at.isoformat() == "2026-08-25T07:55:00+00:00"


def test_feature_collection_identity_is_order_independent() -> None:
    result, _ = parse_cng_features((FIXTURES / "osm_cng.json").read_bytes())

    assert cng_feature_collection_sha256(result.records) == cng_feature_collection_sha256(
        list(reversed(result.records))
    )
