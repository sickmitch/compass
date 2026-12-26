import logging
from datetime import datetime
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Query, Request, Response
from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from compass.api.contracts import StrictModel, error_response
from compass.config import get_settings
from compass.db import get_session
from compass.enforcement.approach import ApproachResult, check_approach
from compass.enforcement.identity import physical_control_key
from compass.enforcement.packages import ControlPackage, read_package
from compass.enforcement.road_context import (
    RoadContext,
    RoadContextRequest,
    RoadContextUnavailable,
    match_context,
)
from compass.queries import run_query

router = APIRouter(prefix="/api/v1/enforcement", tags=["enforcement"])


class Control(StrictModel):
    source_key: str
    physical_control_key: str | None = None
    kind: Literal["fixed", "average_speed"]
    latitude: float
    longitude: float
    direction_degrees: float | None
    speed_limit_kph: float | None
    fetched_at: datetime
    association_state: Literal["unmatched"] = "unmatched"
    # Inventory is not yet a directed-road match and must not trigger driving alerts.
    alert_eligible: Literal[False] = False


class Inventory(StrictModel):
    controls: list[Control]
    truncated: bool
    attribution: str = "© OpenStreetMap contributors — ODbL 1.0"


@router.get("", response_model=Inventory)
def inventory(
    latitude: Annotated[float, Query(ge=-90, le=90)],
    longitude: Annotated[float, Query(ge=-180, le=180)],
    session: Annotated[Session, Depends(get_session)],
    radius_meters: Annotated[int, Query(ge=100, le=10_000)] = 2_000,
):
    try:
        rows = session.execute(text("""
            SELECT source_key,kind,ST_Y(location::geometry) AS latitude,
                   ST_X(location::geometry) AS longitude,direction_degrees,
                   speed_limit_kph,fetched_at,raw
            FROM enforcement_controls
            WHERE active AND ST_DWithin(location,
                ST_SetSRID(ST_MakePoint(:lon,:lat),4326)::geography,:radius)
            ORDER BY ST_Distance(location,
                ST_SetSRID(ST_MakePoint(:lon,:lat),4326)::geography),source_key
            LIMIT 501
        """), {"lat": latitude, "lon": longitude, "radius": radius_meters}).mappings().all()
    except SQLAlchemyError:
        return error_response(503, "enforcement_unavailable", "Enforcement inventory unavailable.")
    controls = [
        Control(**{key: value for key, value in row.items() if key != "raw"},
                physical_control_key=physical_control_key(
                    row["source_key"], row["kind"], row["raw"],
                ))
        for row in rows[:500]
    ]
    return Inventory(controls=controls, truncated=len(rows) > 500)


@router.post("/road-context", response_model=RoadContext)
async def road_context(body: RoadContextRequest, request: Request, response: Response):
    response.headers["Cache-Control"] = "no-store"
    try:
        return await match_context(body, request.app.state.routing_http_client, get_settings())
    except RoadContextUnavailable:
        return error_response(503, "road_context_unavailable", "Road context unavailable.")


class AssociationResponse(StrictModel):
    source_key: str
    graph_identity: str
    state: str
    reason: str
    evidence: dict
    alert_eligible: Literal[False] = False


@router.get("/association", response_model=AssociationResponse)
async def association_evidence(
    source_key: Annotated[str, Query(pattern=r"^osm:(node|relation):[0-9]{1,20}$")],
    request: Request,
    response: Response,
    session: Annotated[Session, Depends(get_session)],
):
    import httpx

    from compass.enforcement.association import graph_identity

    response.headers["Cache-Control"] = "no-store"
    try:
        identity = await graph_identity(request.app.state.routing_http_client, get_settings())
        row = await run_query(session, lambda active: active.execute(text("""
            SELECT c.raw,c.import_id AS current_import_id,a.import_id,a.graph_identity,
                   a.state,a.reason,a.evidence
            FROM enforcement_controls c
            LEFT JOIN enforcement_associations a ON a.source_key=c.source_key
            WHERE c.source_key=:key AND c.active
        """), {"key": source_key}).mappings().one_or_none())
    except (SQLAlchemyError, httpx.HTTPError, ValueError, TypeError, AttributeError):
        return error_response(503, "association_unavailable", "Association evidence unavailable.")
    if row is None:
        return error_response(404, "enforcement_not_found", "Enforcement control not found.")
    state, reason, evidence = "unmatched", "not_processed", {}
    if row.get("raw", {}).get("type") == "relation" and "road_ways" not in row["raw"]:
        state, reason = "missing_source_geometry", "enriched_import_required"
    elif row["graph_identity"] is not None:
        if row["graph_identity"] != identity or row["import_id"] != row["current_import_id"]:
            state, reason = "stale", "graph_or_source_changed"
        else:
            state, reason, evidence = row["state"], row["reason"], row["evidence"]
    return AssociationResponse(source_key=source_key, graph_identity=identity,
                               state=state, reason=reason, evidence=evidence)


@router.get("/map-package", response_model=ControlPackage)
async def map_package(
    latitude: Annotated[float, Query(ge=-90, le=90)],
    longitude: Annotated[float, Query(ge=-180, le=180)],
    request: Request,
    response: Response,
    session: Annotated[Session, Depends(get_session)],
    radius_meters: Annotated[int, Query(ge=100, le=10_000)] = 2_000,
):
    import httpx

    from compass.enforcement.association import graph_identity

    response.headers["Cache-Control"] = "private, max-age=0, must-revalidate"
    settings = get_settings()
    client = request.app.state.routing_http_client
    try:
        identity = await graph_identity(client, settings)
        result = await run_query(
            session, read_package, identity, latitude, longitude, radius_meters,
        )
        if identity != await graph_identity(client, settings):
            return error_response(503, "enforcement_graph_changed", "Road graph changed; retry.")
        return result
    except (SQLAlchemyError, httpx.HTTPError, ValueError, TypeError, KeyError, AttributeError):
        return error_response(
            503, "enforcement_package_unavailable", "Control package unavailable.",
        )


@router.post("/approach", response_model=ApproachResult)
async def enforcement_approach(
    body: RoadContextRequest,
    request: Request,
    response: Response,
    session: Annotated[Session, Depends(get_session)],
):
    import httpx

    response.headers["Cache-Control"] = "no-store"
    try:
        result = await check_approach(body, request.app.state.routing_http_client,
                                      get_settings(), session)
        logging.getLogger("compass.enforcement.approach").info(
            "approach state=%s reason=%s", result.state, result.reason,
        )
        return result
    except (RoadContextUnavailable, SQLAlchemyError, httpx.HTTPError,
            ValueError, TypeError, KeyError, AttributeError):
        return error_response(
            503, "enforcement_approach_unavailable", "Approach check unavailable.",
        )
