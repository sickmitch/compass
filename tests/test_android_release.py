"""The legacy pointer must continue serving the reviewed migration binary."""

import hashlib
from pathlib import Path


def test_frozen_android_update_bridge():
    dist = Path("dist")
    name = dist.joinpath("last.txt").read_text().strip()
    assert name == "compass-0.28.67.apk"
    with dist.joinpath(name).open("rb") as apk:
        assert hashlib.file_digest(apk, "sha256").hexdigest() == (
            "75d10e8e6731894fe0fe3b765c5e990876bbd2398249c203fffeedd702e9cc0d"
        )
