"""Check the API liveness endpoint without requiring a database connection."""

from contextlib import closing
from http.client import HTTPConnection

with closing(HTTPConnection("127.0.0.1", 8000, timeout=2)) as connection:
    connection.request("GET", "/health/live")
    with connection.getresponse() as response:
        if not 200 <= response.status < 300:
            raise SystemExit(1)
