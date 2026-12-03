import json
import logging
import re
from datetime import UTC, datetime


class JsonFormatter(logging.Formatter):
    def __init__(self, production=False):
        super().__init__()
        self.production = production

    def format(self, record: logging.LogRecord) -> str:
        payload = {
            "timestamp": datetime.now(UTC).isoformat(),
            "level": record.levelname,
            "logger": record.name,
            "message": self.safe_message(record.getMessage()),
        }
        if record.exc_info:
            payload["exception"] = (
                record.exc_info[0].__name__ if self.production
                else self.safe_message(self.formatException(record.exc_info))
            )
        return json.dumps(payload, ensure_ascii=False)

    @staticmethod
    def safe_message(message):
        # Never retain URL userinfo or query strings, including upstream error URLs.
        message = re.sub(r"(?i)(authorization\s*[=:]\s*)(?:Bearer|Basic)\s+[^\s,;]+",
                         r"\1[redacted]", message)
        message = re.sub(r"(https?://|postgresql[^: ]*://)[^/\s@]+@", r"\1[redacted]@", message)
        message = re.sub(r"(https?://[^\s?'\"]+)\?[^\s'\"]+", r"\1?[redacted]", message)
        return re.sub(r"(?i)(authorization|password|api[_-]?key|access_token|refresh_token)"
                      r"(\s*[=:]\s*)[^\s,;]+", r"\1\2[redacted]", message)


def configure_logging(level: str, *, production: bool = False) -> None:
    handler = logging.StreamHandler()
    handler.setFormatter(JsonFormatter(production=production))
    root = logging.getLogger()
    # Replace only Compass' own structured handler. Framework/test capture handlers
    # are independent integrations and must not be silently detached.
    root.handlers = [
        existing
        for existing in root.handlers
        if not isinstance(existing.formatter, JsonFormatter)
    ]
    root.addHandler(handler)
    root.setLevel(level.upper())
    # httpx includes the complete request URL in its INFO message. Some providers,
    # require credentials in the query string.
    # Keep transport diagnostics at WARNING so structured application logs can
    # never disclose those credentials.
    logging.getLogger("httpx").setLevel(logging.WARNING)
    logging.getLogger("httpcore").setLevel(logging.WARNING)
