#!/usr/bin/env python3
"""Apply Compass-required settings to an existing Valhalla runtime config."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

# Valhalla's default auto matrix limit (400 km) rejects every detour matrix of a
# longer trip, because Compass always costs origin -> destination in the same call.
# 2,000 km covers any pair of locations in Italy with margin.
MIN_AUTO_MATRIX_DISTANCE_METERS = 2_000_000.0


def _auto_limits(service_limits: dict) -> dict:
    auto_limits = service_limits.setdefault("auto", {})
    if not isinstance(auto_limits, dict):
        raise ValueError("Valhalla service_limits.auto must be a JSON object")
    return auto_limits


def auto_matrix_limit_ok(service_limits: dict) -> bool:
    value = _auto_limits(service_limits).get("max_matrix_distance")
    return (
        isinstance(value, int | float)
        and not isinstance(value, bool)
        and value >= MIN_AUTO_MATRIX_DISTANCE_METERS
    )


def raise_auto_matrix_limit(config: dict) -> bool:
    """Raise a missing or lower auto matrix limit in place; keep a higher one."""
    service_limits = config.setdefault("service_limits", {})
    if not isinstance(service_limits, dict):
        raise ValueError("Valhalla service_limits must be a JSON object")
    if auto_matrix_limit_ok(service_limits):
        return False
    _auto_limits(service_limits)["max_matrix_distance"] = MIN_AUTO_MATRIX_DISTANCE_METERS
    return True


def enable_hard_exclusions(config_path: Path) -> bool:
    """Apply hard exclusions and the auto matrix limit; return whether the file changed."""
    if not config_path.is_file():
        raise FileNotFoundError(
            f"Valhalla config not found at {config_path}; build the routing tiles first"
        )
    config = json.loads(config_path.read_text(encoding="utf-8"))
    service_limits = config.setdefault("service_limits", {})
    if not isinstance(service_limits, dict):
        raise ValueError("Valhalla service_limits must be a JSON object")
    # Existing installations can retain a retired external-speed archive in their
    # persistent config. Detach it without touching the routing graph or its files.
    mjolnir = config.get("mjolnir", {})
    if not isinstance(mjolnir, dict):
        raise ValueError("Valhalla mjolnir must be a JSON object")
    removed_archive = "traffic_extract" in mjolnir
    mjolnir.pop("traffic_extract", None)
    if (
        service_limits.get("allow_hard_exclusions") is True
        and auto_matrix_limit_ok(service_limits)
        and not removed_archive
    ):
        return False
    service_limits["allow_hard_exclusions"] = True
    raise_auto_matrix_limit(config)
    temporary_path = config_path.with_suffix(f"{config_path.suffix}.tmp")
    temporary_path.write_text(
        json.dumps(config, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    temporary_path.replace(config_path)
    return True


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", type=Path, default=Path("/custom_files/valhalla.json"))
    args = parser.parse_args()
    changed = enable_hard_exclusions(args.config)
    message = (
        "Valhalla nominal routing configuration applied"
        if changed
        else "Valhalla nominal routing configuration already applied"
    )
    print(message)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
