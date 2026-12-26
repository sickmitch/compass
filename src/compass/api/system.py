from dataclasses import asdict
from datetime import datetime
from typing import Annotated, Literal

from fastapi import APIRouter, Depends
from fastapi.responses import JSONResponse
from pydantic import Field
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from compass import __version__
from compass.api.contracts import ErrorResponse, StrictModel, error_response
from compass.config import Settings, get_api_settings
from compass.db import get_session
from compass.freshness.service import load_data_freshness
from compass.queries import run_query

API_VERSION = "v1"
router = APIRouter(prefix=f"/api/{API_VERSION}", tags=["operations"])


class VersionResponse(StrictModel):
    backend_version: str
    api_version: str


@router.get("/system/version", response_model=VersionResponse)
async def backend_version() -> VersionResponse:
    return VersionResponse(backend_version=__version__, api_version=API_VERSION)


class DataSourceFreshnessResponse(StrictModel):
    source_name: str
    state: Literal["fresh", "stale", "future_observation", "missing"]
    source_observed_at: datetime | None
    completed_at: datetime | None
    age_seconds: float | None = Field(default=None)
    freshness_threshold_seconds: float = Field(gt=0)


class DataFreshnessResponse(StrictModel):
    evaluated_at: datetime
    overall_state: Literal["ready", "degraded", "unavailable"]
    sources: list[DataSourceFreshnessResponse] = Field(min_length=3, max_length=3)


@router.get(
    "/data-freshness",
    response_model=DataFreshnessResponse,
    responses={503: {"model": ErrorResponse, "description": "Freshness data unavailable."}},
)
async def data_freshness(
    session: Annotated[Session, Depends(get_session)],
    settings: Annotated[Settings, Depends(get_api_settings)],
) -> DataFreshnessResponse | JSONResponse:
    try:
        report = await run_query(
            session,
            load_data_freshness,
            mimit_threshold_seconds=settings.mimit_data_freshness_hours * 3600,
            osm_threshold_seconds=settings.osm_data_freshness_hours * 3600,
            reconciliation_threshold_seconds=(settings.reconciliation_data_freshness_hours * 3600),
        )
    except SQLAlchemyError:
        return error_response(
            503,
            "data_freshness_unavailable",
            "Data freshness could not be evaluated.",
        )
    return DataFreshnessResponse(
        evaluated_at=report.evaluated_at,
        overall_state=report.overall_state,
        sources=[
            DataSourceFreshnessResponse.model_validate(asdict(item))
            for item in (report.mimit, report.osm, report.reconciliation)
        ],
    )
