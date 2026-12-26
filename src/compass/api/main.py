import logging
from contextlib import asynccontextmanager
from typing import Annotated, Literal

import httpx
from fastapi import Depends, FastAPI, Request, Response, status
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel
from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from compass import __version__
from compass.api.along_route_search import router as along_route_search_router
from compass.api.auth import (
    ApiAuthenticationError,
    ApiAuthorizationError,
    require_api_user,
)
from compass.api.auth import (
    router as auth_router,
)
from compass.api.contracts import ErrorResponse
from compass.api.enforcement import router as enforcement_router
from compass.api.offline_assets import router as offline_assets_router
from compass.api.predictive import router as predictive_router
from compass.api.ranking import router as ranking_router
from compass.api.routes import router as routes_router
from compass.api.search import router as search_router
from compass.api.stations import router as stations_router
from compass.api.system import router as system_router
from compass.config import Settings, get_api_settings, get_settings
from compass.db import get_session
from compass.freshness.service import load_data_freshness
from compass.logging import configure_logging
from compass.queries import run_query
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import RoutingProvider
from compass.runtime import draining
from compass.search.dependencies import close_destination_search_runtime
from compass.security.middleware import AdmissionMiddleware
from compass.security.oidc import OidcUnavailableError
from compass.shared_state import SharedStateUnavailable, shared_state_lifetime

configure_logging(get_settings().log_level, production=get_settings().environment == "production")
validation_logger = logging.getLogger("compass.api.validation")


@asynccontextmanager
async def lifespan(_app: FastAPI):
    connections = get_settings().valhalla_max_connections
    async with shared_state_lifetime(), httpx.AsyncClient(
        limits=httpx.Limits(max_connections=connections, max_keepalive_connections=connections)
    ) as client:
        _app.state.routing_http_client = client
        try:
            yield
        finally:
            await close_destination_search_runtime()
            del _app.state.routing_http_client


app = FastAPI(
    title="Compass CNG API",
    version=__version__,
    description="CNG-aware navigation API foundations for Italy.",
    lifespan=lifespan,
    docs_url=None if get_settings().environment == "production" else "/docs",
    redoc_url=None if get_settings().environment == "production" else "/redoc",
    openapi_url=None if get_settings().environment == "production" else "/openapi.json",
)
app.add_middleware(AdmissionMiddleware)
protected_api_dependencies = [Depends(require_api_user)]
protected_api_responses = {
    401: {
        "description": "Missing or invalid Compass API credentials.",
        "model": ErrorResponse,
    }
}
app.include_router(
    enforcement_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(auth_router)
app.include_router(
    offline_assets_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(
    routes_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(
    search_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(
    along_route_search_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(
    ranking_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(
    predictive_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(
    stations_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)
app.include_router(
    system_router,
    dependencies=protected_api_dependencies,
    responses=protected_api_responses,
)


@app.exception_handler(RequestValidationError)
async def request_validation_error(request: Request, error: RequestValidationError) -> JSONResponse:
    # Unknown JSON field names and concrete path parameters can themselves contain secrets.
    validation_logger.warning(
        "request validation failed route=%s count=%d",
        getattr(request.scope.get("route"), "path", "unknown"),
        len(error.errors()),
    )
    return JSONResponse(
        status_code=status.HTTP_422_UNPROCESSABLE_ENTITY,
        content={"code": "invalid_request", "message": "The request payload is invalid."},
    )


@app.exception_handler(ApiAuthenticationError)
async def api_authentication_error(
    _request: object, _error: ApiAuthenticationError
) -> JSONResponse:
    return JSONResponse(
        status_code=status.HTTP_401_UNAUTHORIZED,
        headers={
            "WWW-Authenticate": (
                "Bearer"
                if get_settings().auth_mode == "oidc"
                else 'Basic realm="Compass API", charset="UTF-8"'
            )
        },
        content={
            "code": "invalid_credentials",
            "message": "Valid Compass API credentials are required.",
        },
    )


@app.exception_handler(ApiAuthorizationError)
async def api_authorization_error(_request: Request, _error: ApiAuthorizationError) -> JSONResponse:
    return JSONResponse({"code": "forbidden", "message": "Insufficient privileges."}, 403)


@app.exception_handler(OidcUnavailableError)
async def oidc_unavailable(_request: Request, _error: OidcUnavailableError) -> JSONResponse:
    return JSONResponse(
        {"code": "identity_unavailable", "message": "Identity service unavailable."}, 503
    )


@app.exception_handler(SharedStateUnavailable)
async def shared_state_unavailable(
    _request: Request, _error: SharedStateUnavailable
) -> JSONResponse:
    return JSONResponse(
        {"code": "service_unavailable", "message": "Service is unavailable."}, 503
    )


class HealthResponse(BaseModel):
    status: Literal["ok", "not_ready"]
    service: str = "compass-api"
    version: str = __version__
    database: Literal["not_checked", "ready", "unavailable"]
    routing: Literal["not_checked", "ready", "unavailable"]
    data: Literal["not_checked", "ready", "degraded", "unavailable"]


@app.get("/health/live", response_model=HealthResponse, tags=["health"])
async def live(response: Response) -> HealthResponse:
    leaving = draining()
    if leaving:
        response.status_code = 503
    return HealthResponse(
        status="not_ready" if leaving else "ok",
        database="not_checked",
        routing="not_checked",
        data="not_checked",
    )


@app.get("/health/ready", response_model=HealthResponse, tags=["health"])
async def ready(
    response: Response,
    session: Annotated[Session, Depends(get_session)],
    routing_provider: Annotated[RoutingProvider, Depends(get_routing_provider)],
    settings: Annotated[Settings, Depends(get_api_settings)],
) -> HealthResponse:
    database_state: Literal["ready", "unavailable"] = "ready"
    try:
        await run_query(session, lambda active: active.execute(text("SELECT 1")).scalar_one())
    except SQLAlchemyError:
        database_state = "unavailable"

    routing_state: Literal["ready", "unavailable"] = (
        "ready" if await routing_provider.is_ready() else "unavailable"
    )
    data_state: Literal["ready", "degraded", "unavailable"] = "unavailable"
    if database_state == "ready":
        try:
            freshness = await run_query(
                session,
                load_data_freshness,
                mimit_threshold_seconds=settings.mimit_data_freshness_hours * 3600,
                osm_threshold_seconds=settings.osm_data_freshness_hours * 3600,
                reconciliation_threshold_seconds=(
                    settings.reconciliation_data_freshness_hours * 3600
                ),
            )
            data_state = freshness.overall_state
        except SQLAlchemyError:
            data_state = "unavailable"
    if (
        database_state == "unavailable"
        or routing_state == "unavailable"
        or data_state == "unavailable"
    ):
        response.status_code = status.HTTP_503_SERVICE_UNAVAILABLE
        return HealthResponse(
            status="not_ready",
            database=database_state,
            routing=routing_state,
            data=data_state,
        )
    return HealthResponse(
        status="ok",
        database="ready",
        routing="ready",
        data=data_state,
    )
