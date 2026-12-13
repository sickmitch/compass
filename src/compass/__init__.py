"""Compass CNG backend."""

from pathlib import Path

__version__ = (
    Path(__file__).with_name("backend-version.env")
    .read_text(encoding="utf-8").strip().removeprefix("COMPASS_BACKEND_VERSION=")
)
