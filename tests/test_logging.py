from __future__ import annotations

import logging

from compass.logging import configure_logging


def test_http_transport_info_logs_are_suppressed_to_protect_query_secrets() -> None:
    configure_logging("INFO")

    assert logging.getLogger("httpx").getEffectiveLevel() == logging.WARNING
    assert logging.getLogger("httpcore").getEffectiveLevel() == logging.WARNING


def test_production_formatter_drops_credentials_and_exception_text():
    import json

    from compass.logging import JsonFormatter

    sentinel = "private-test-marker"
    try:
        raise ValueError(sentinel)
    except ValueError:
        import sys

        record = logging.LogRecord(
            "compass", logging.WARNING, __file__, 1,
            "Authorization=Bearer %s url=https://host.invalid/?token=%s password=%s",
            (sentinel,) * 3, sys.exc_info(),
        )
    output = JsonFormatter(production=True).format(record)
    assert sentinel not in output
    assert json.loads(output)["exception"] == "ValueError"
