"""Inside the API container: inspect current association results through the protected API."""
import base64
import json
import os
import sys
from collections import Counter

import httpx
from sqlalchemy import text

from compass.db import SessionLocal

headers = {}
if os.environ.get("AUTH_MODE") == "oidc":
    token = sys.stdin.readline().strip()
    if not token:
        raise SystemExit("Supply an account access token on stdin")
    headers["Authorization"] = "Bearer " + token
elif os.environ.get("API_AUTH_ENABLED", "false").lower() == "true":
    encoded = base64.b64encode(
        (os.environ["API_AUTH_USERNAME"] + ":" + os.environ["API_AUTH_PASSWORD"]).encode()
    ).decode()
    headers["Authorization"] = "Basic " + encoded
with SessionLocal() as session:
    counts = session.execute(text(
        "SELECT state,count(*) AS count FROM enforcement_associations GROUP BY state"
    )).mappings().all()
    geometry = session.execute(text("""
        SELECT count(*) AS active_relations,
               count(*) FILTER (WHERE NOT (raw ? 'road_ways')) AS missing_source_geometry
        FROM enforcement_controls WHERE active AND raw->>'type'='relation'
    """)).mappings().one()
    keys = session.execute(text("""
        SELECT a.source_key FROM enforcement_associations a
        JOIN enforcement_controls c USING (source_key) WHERE c.active
        ORDER BY CASE WHEN a.state='matched' THEN 0 ELSE 1 END,a.source_key LIMIT 3
    """)).scalars().all()
print("source_geometry", json.dumps(dict(geometry)))
print("stored_states", json.dumps([dict(row) for row in counts]))
for key in keys:
    response = httpx.get(
        "http://127.0.0.1:8000/api/v1/enforcement/association",
        params={"source_key": key}, headers=headers, timeout=15,
        follow_redirects=False, trust_env=False,
    )
    if response.is_success:
        result = response.json()
        evidence = result.pop("evidence", {})
        result["edge_count"] = len(evidence.get("edge_ids", []))
        result["length_meters"] = evidence.get("length_meters")
        print(response.status_code, json.dumps(result))
    else:
        message = "Unexpected redirect" if response.is_redirect else response.text
        print(response.status_code, message)

# Test the bounded client package around a known control, without another OSM download.
if keys:
    with SessionLocal() as session:
        center = session.execute(text("""
            SELECT ST_Y(location::geometry) AS latitude,ST_X(location::geometry) AS longitude
            FROM enforcement_controls WHERE source_key=:key AND active
        """), {"key": keys[0]}).mappings().one_or_none()
    if center:
        response = httpx.get(
            "http://127.0.0.1:8000/api/v1/enforcement/map-package",
            params={**dict(center), "radius_meters": 2000}, headers=headers, timeout=20,
            follow_redirects=False, trust_env=False,
        )
        if response.is_success:
            package = response.json()
            controls = package["controls"]
            print("map_package", response.status_code, json.dumps({
                "graph_identity": package["graph_identity"],
                "count": len(controls), "truncated": package["truncated"],
                "states": dict(Counter(c["association_state"] for c in controls)),
                "any_alert_eligible": any(c["alert_eligible"] for c in controls),
                "matched_sample": [{
                    "source_key": c["source_key"],
                    "physical_control_key": c["physical_control_key"],
                    "forward": c["directed_path"]["forward"],
                    "edge_ids": c["directed_path"]["edge_ids"][:5],
                    "length_meters": c["directed_path"]["length_meters"],
                } for c in controls if c["directed_path"] is not None][:5],
            }))
        else:
            print("map_package", response.status_code,
                  "Unexpected redirect" if response.is_redirect else response.text)
