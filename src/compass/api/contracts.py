import logging

from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from compass.routing.domain import (
    NoRouteError,
    RoutingError,
    RoutingProviderError,
    RoutingUnavailableError,
)

logger = logging.getLogger(__name__)


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)


class ErrorResponse(StrictModel):
    code: str
    message: str


def error_response(status_code: int, code: str, message: str) -> JSONResponse:
    return JSONResponse(
        status_code=status_code,
        content=ErrorResponse(code=code, message=message).model_dump(),
    )


DEFAULT_NO_ROUTE_MESSAGE = "No route was found between the locations."


def routing_error_response(
    error: RoutingError, no_route_message: str = DEFAULT_NO_ROUTE_MESSAGE
) -> JSONResponse:
    """Map a routing provider failure to its stable machine-readable API error."""
    if isinstance(error, NoRouteError):
        return error_response(422, "route_not_found", no_route_message)
    # The answer hides the reason. These messages name it and hold no position.
    if isinstance(error, RoutingUnavailableError | RoutingProviderError):
        logger.warning("routing failed: %s: %s", type(error).__name__, error)
    if isinstance(error, RoutingUnavailableError):
        return error_response(503, "routing_unavailable", "The routing service is unavailable.")
    if isinstance(error, RoutingProviderError):
        return error_response(
            502,
            "routing_provider_error",
            "The routing service returned an invalid response.",
        )
    raise error


def database_unavailable_response() -> JSONResponse:
    return error_response(503, "database_unavailable", "The station database is unavailable.")
