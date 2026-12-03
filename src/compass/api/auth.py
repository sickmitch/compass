import secrets
from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.security import (
    HTTPAuthorizationCredentials,
    HTTPBasic,
    HTTPBasicCredentials,
    HTTPBearer,
)
from pydantic import BaseModel

from compass.api.contracts import ErrorResponse
from compass.config import Settings, get_api_settings
from compass.security.oidc import InvalidAccessToken, get_oidc_verifier


class ApiAuthenticationError(Exception):
    """Raised when a protected Compass endpoint receives invalid credentials."""


class ApiAuthorizationError(Exception):
    """Authenticated identity is not entitled to this operation."""


class AuthenticatedApiUser(BaseModel):
    auth_enabled: bool
    username: str | None
    roles: frozenset[str] = frozenset()


class AuthenticationCheckResponse(BaseModel):
    authenticated: bool = True
    auth_enabled: bool


class OptionalHTTPBasic(HTTPBasic):
    async def __call__(self, request: Request) -> HTTPBasicCredentials | None:
        try:
            return await super().__call__(request)
        except HTTPException:
            return None


basic_auth = OptionalHTTPBasic(auto_error=False, realm="Compass API")


bearer_auth = HTTPBearer(auto_error=False)


async def authenticate_request(request: Request, settings: Settings) -> AuthenticatedApiUser:
    if not settings.api_auth_enabled:
        if settings.environment == "production":
            raise ApiAuthenticationError
        return AuthenticatedApiUser(auth_enabled=False, username=None)
    if settings.auth_mode == "oidc":
        authorization = request.headers.get("authorization", "")
        scheme, _, token = authorization.partition(" ")
        if scheme.lower() != "bearer" or not token or " " in token:
            raise ApiAuthenticationError
        try:
            identity = await get_oidc_verifier(settings).verify(token)
        except InvalidAccessToken:
            raise ApiAuthenticationError from None
        if (
            settings.oidc_required_scope not in identity.scopes
            or settings.oidc_required_role not in identity.roles
        ):
            raise ApiAuthorizationError
        return AuthenticatedApiUser(
            auth_enabled=True, username=identity.subject, roles=identity.roles
        )
    if settings.environment == "production":
        raise ApiAuthenticationError
    credentials = await basic_auth(request)
    expected_username = settings.api_auth_username.encode("utf-8")
    expected_password = settings.api_auth_password.get_secret_value().encode("utf-8")
    supplied_username = credentials.username.encode("utf-8") if credentials else b""
    supplied_password = credentials.password.encode("utf-8") if credentials else b""
    username_matches = secrets.compare_digest(supplied_username, expected_username)
    password_matches = secrets.compare_digest(supplied_password, expected_password)
    if not (username_matches and password_matches):
        raise ApiAuthenticationError
    return AuthenticatedApiUser(auth_enabled=True, username=settings.api_auth_username)


async def require_api_user(
    request: Request,
    settings: Annotated[Settings, Depends(get_api_settings)],
    _credentials: Annotated[HTTPBasicCredentials | None, Depends(basic_auth)],
    _bearer: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer_auth)],
) -> AuthenticatedApiUser:
    user = getattr(request.state, "authenticated_user", None)
    if user is None:
        user = await authenticate_request(request, settings)
        request.state.authenticated_user = user
    return user


async def require_admin_user(
    user: Annotated[AuthenticatedApiUser, Depends(require_api_user)],
    settings: Annotated[Settings, Depends(get_api_settings)],
) -> AuthenticatedApiUser:
    if settings.auth_mode == "oidc" and settings.oidc_admin_role not in user.roles:
        raise ApiAuthorizationError
    return user


router = APIRouter(prefix="/api/v1/auth", tags=["authentication"])


@router.get(
    "/check",
    response_model=AuthenticationCheckResponse,
    responses={401: {"model": ErrorResponse, "description": "Invalid API credentials."}},
)
async def check_authentication(
    user: Annotated[AuthenticatedApiUser, Depends(require_api_user)],
) -> AuthenticationCheckResponse:
    return AuthenticationCheckResponse(
        auth_enabled=user.auth_enabled,
    )
