from contextlib import nullcontext
from types import SimpleNamespace

import pytest

from compass.etl import cli


@pytest.fixture
def exports(monkeypatch, tmp_path):
    settings = SimpleNamespace(offline_fuels_export=True, osm_cache_path=str(tmp_path))
    monkeypatch.setattr(cli, "get_settings", lambda: settings)
    monkeypatch.setattr(cli, "SessionLocal", lambda: nullcontext(object()))
    monkeypatch.setattr(cli, "normalize_and_reconcile", lambda session: {})
    monkeypatch.setattr(cli, "export_offline_fuels", lambda session, directory: 3)
    return monkeypatch


def test_missing_gasoline_and_diesel_do_not_fail_the_gas_refresh(exports):
    def incomplete(session, directory):
        raise ValueError("incomplete")

    exports.setattr(cli, "export_offline_liquid_fuels", incomplete)
    assert cli._normalize(None) == {"offline_fuel_stations": 3}


def test_both_inventories_are_exported(exports):
    exports.setattr(cli, "export_offline_liquid_fuels", lambda session, directory: 5)
    assert cli._normalize(None) == {"offline_fuel_stations": 3, "offline_liquid_stations": 5}
