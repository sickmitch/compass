from functools import lru_cache
from ipaddress import ip_network
from math import isclose
from typing import Literal
from urllib.parse import urlsplit
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from pydantic import Field, SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

from compass import __version__
from compass.navigation.domain import DEFAULT_CNG_REFUEL_DWELL_SECONDS


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore", hide_input_in_errors=True)

    database_url: str = "postgresql+psycopg://compass:compass-local-only@localhost:5432/compass"
    # Production connections of each API process. Admission has its own pool.
    # host:port of PgBouncer. Empty connects straight to database_url.
    database_pooler: str = Field(default="", pattern=r"^([A-Za-z0-9.-]+:[0-9]{1,5})?$")
    # compass.runtime replaces 0 with a share of the connections of the container.
    database_pool_size: int = Field(default=0, ge=0, le=1_000)
    database_pool_timeout_seconds: float = Field(default=3, gt=0, le=60)
    security_database_pool_size: int = Field(default=2, ge=1, le=100)
    environment: Literal["development", "production"] = "development"
    auth_mode: Literal["basic", "oidc"] = "basic"
    oidc_issuer: str = ""
    oidc_jwks_url: str = ""
    oidc_audience: str = Field(default="compass-api", min_length=1, max_length=200)
    oidc_client_id: str = Field(default="compass-android", min_length=1, max_length=200)
    oidc_required_scope: str = Field(default="compass:access", min_length=1, max_length=100)
    oidc_required_role: str = Field(default="compass-user", min_length=1, max_length=100)
    oidc_admin_role: str = Field(default="compass-admin", min_length=1, max_length=100)
    oidc_jwks_cache_seconds: int = Field(default=300, ge=30, le=3600)
    oidc_token_max_lifetime_seconds: int = Field(default=300, ge=30, le=900)
    oidc_clock_skew_seconds: int = Field(default=15, ge=0, le=60)
    security_limits_enabled: bool = False
    security_rate_per_minute: int = Field(default=180, ge=1, le=10000)
    security_ip_per_minute: int = Field(default=300, ge=1, le=10000)
    # 0 allows GLOBAL_PER_MINUTE requests for each live API process.
    security_global_per_minute: int = Field(default=0, ge=0, le=10_000_000)
    security_routing_per_minute: int = Field(default=30, ge=1, le=1000)
    security_search_per_minute: int = Field(default=30, ge=1, le=1000)
    security_google_daily_budget: int = Field(default=10000, ge=1, le=1000000)
    # 0 follows the live API processes: each one adds security_concurrency_per_process.
    security_concurrency: int = Field(default=0, ge=0, le=10_000)
    security_concurrency_per_process: int = Field(default=8, ge=1, le=1_000)
    # How long, and for how many requests of a process, a busy server makes callers wait.
    security_queue_seconds: float = Field(default=5, ge=0, le=60)
    security_queue_length: int = Field(default=64, ge=0, le=10_000)
    shared_state_url: SecretStr = SecretStr("")
    shared_state_connections: int = Field(default=64, ge=1, le=10_000)
    security_user_concurrency: int = Field(default=2, ge=1, le=1_000)
    security_request_timeout_seconds: int = Field(default=90, ge=1, le=300)
    security_max_body_bytes: int = Field(default=2097152, ge=1024, le=8388608)
    security_allowed_hosts: str = "localhost,127.0.0.1,testserver"
    security_cors_origins: str = ""
    security_trusted_proxies: str = ""
    security_balancer_host: str = Field(default="", pattern=r"^[A-Za-z0-9.-]*$")
    security_identity_key: SecretStr = SecretStr("")
    security_download_timeout_seconds: int = Field(default=3600, ge=60, le=86400)
    security_download_concurrency: int = Field(default=0, ge=0, le=10_000)
    log_level: str = "INFO"
    offline_assets_path: str = "/offline_assets"
    api_auth_enabled: bool = False
    api_auth_username: str = ""
    api_auth_password: SecretStr = SecretStr("")
    http_timeout_seconds: float = Field(default=180, gt=0)
    http_user_agent: str = f"compass-cng/{__version__}"
    mimit_stations_url: str = (
        "https://www.mimit.gov.it/images/exportCSV/anagrafica_impianti_attivi.csv"
    )
    mimit_prices_url: str = "https://www.mimit.gov.it/images/exportCSV/prezzo_alle_8.csv"
    mimit_max_download_bytes: int = Field(default=50 * 1024 * 1024, gt=0)
    osm_cache_path: str = "/osm-cache"
    offline_fuels_export: bool = False
    osm_pbf_max_download_bytes: int = Field(default=5 * 1024**3, gt=0)
    valhalla_url: str = "http://valhalla:8002"
    valhalla_connect_timeout_seconds: float = Field(default=5, gt=0)
    valhalla_read_timeout_seconds: float = Field(default=90, gt=0)
    # Upper bound for each API process; requests beyond it wait for a free connection.
    valhalla_max_connections: int = Field(default=100, ge=1, le=10_000)
    # Matrices that one plan asks for at the same time; 1 asks for them one by one.
    valhalla_matrix_concurrency: int = Field(default=24, ge=1, le=1_000)
    valhalla_route_language: str = Field(default="it-IT", pattern=r"^[A-Za-z]{2}(-[A-Za-z]{2})?$")
    # Smaller batches let the router use more threads; much smaller ones repeat too much work.
    valhalla_matrix_batch_size: int = Field(default=20, gt=0, le=100)
    valhalla_speed_limits_enabled: bool = True
    destination_search_providers: str = "none"
    google_places_enabled: bool = False
    tomtom_search_enabled: bool = False
    destination_search_fallback_enabled: bool = False
    destination_search_min_chars: int = Field(default=3, ge=1, le=20)
    destination_search_region: str = Field(default="it", pattern=r"^[a-z]{2}$")
    destination_search_included_regions: str = Field(
        default="it", pattern=r"^[a-z]{2}(,[a-z]{2})*$"
    )
    destination_search_bias_radius_meters: float = Field(default=25_000, ge=1, le=50_000)
    destination_search_timeout_seconds: float = Field(default=10, gt=0, le=60)
    destination_search_session_ttl_seconds: int = Field(default=900, ge=60, le=3_600)
    destination_search_max_concurrency: int = Field(default=8, ge=1, le=64)
    destination_search_rate_limit_per_minute: int = Field(default=60, ge=1, le=1_000)
    google_places_text_search_enabled: bool = False
    destination_along_route_enabled: bool = False
    destination_along_route_page_size: int = Field(default=10, ge=1, le=20)
    destination_along_route_max_geometry_points: int = Field(default=50_000, ge=2, le=200_000)
    destination_along_route_max_encoded_chars: int = Field(default=100_000, ge=100, le=1_000_000)
    destination_along_route_candidate_limit: int = Field(default=10, ge=1, le=20)
    destination_along_route_evaluation_timeout_seconds: float = Field(default=20, gt=0, le=120)
    destination_along_route_recovery_calls: int = Field(default=2, ge=0, le=4)
    destination_along_route_minimum_results: int = Field(default=3, ge=1, le=10)
    google_places_contract_regime: Literal["unverified", "eea", "non_eea"] = "unverified"
    geocoding_provider: Literal["none", "nominatim", "nominatim_google"] = "nominatim"
    nominatim_url: str = "https://nominatim.openstreetmap.org"
    google_places_url: str = "https://places.googleapis.com/v1"
    google_places_api_key: SecretStr = SecretStr("")
    google_places_region_code: str = Field(default="IT", pattern=r"^[A-Z]{2}$")
    google_places_corroboration_radius_meters: float = Field(default=75, gt=0, le=500)
    geocoding_timeout_seconds: float = Field(default=15, gt=0)
    geocoding_country_codes: str = Field(default="it", pattern=r"^[a-z]{2}(,[a-z]{2})*$")
    geocoding_result_limit: int = Field(default=8, ge=1, le=20)
    cng_refuel_dwell_seconds: int = Field(
        default=DEFAULT_CNG_REFUEL_DWELL_SECONDS,
        ge=0,
        le=24 * 60 * 60,
    )
    cng_corridor_range_fraction: float = Field(default=0.20, gt=0, le=1)
    cng_corridor_minimum_radius_km: float = Field(default=5, gt=0)
    cng_corridor_maximum_radius_km: float = Field(default=50, gt=0)
    cng_corridor_candidate_limit: int = Field(default=200, gt=0, le=1000)
    # Gasoline and diesel are sold almost everywhere: a narrow corridor holds enough stations.
    liquid_corridor_maximum_radius_km: float = Field(default=15, gt=0)
    # Bounds the multi-stop search of every fuel.
    itinerary_search_label_limit: int = Field(default=20_000, gt=0, le=1_000_000)
    liquid_itinerary_matrix_call_limit: int = Field(default=160, gt=0, le=500)
    # Two fuels double the stations of a trip, so their joint search has its own allowance.
    mixed_itinerary_matrix_call_limit: int = Field(default=240, gt=0, le=500)
    route_geometry_max_points: int = Field(default=200_000, ge=2)
    opening_hours_timezone: str = "Europe/Rome"
    cng_ranking_detour_weight: float = Field(default=0.50, ge=0, le=1)
    cng_ranking_opening_weight: float = Field(default=0.25, ge=0, le=1)
    cng_ranking_price_weight: float = Field(default=0.15, ge=0, le=1)
    cng_ranking_price_freshness_weight: float = Field(default=0.10, ge=0, le=1)
    cng_ranking_unknown_opening_score: float = Field(default=0.25, ge=0, le=1)
    cng_ranking_closed_score_multiplier: float = Field(default=0.25, ge=0, le=1)
    cng_price_freshness_hours: float = Field(default=168, gt=0)
    mimit_data_freshness_hours: float = Field(default=48, gt=0)
    osm_data_freshness_hours: float = Field(default=168, gt=0)
    reconciliation_data_freshness_hours: float = Field(default=48, gt=0)
    reconciliation_max_distance_meters: float = Field(default=250, gt=0)
    reconciliation_auto_match_distance_meters: float = Field(default=50, gt=0)
    reconciliation_named_match_distance_meters: float = Field(default=150, gt=0)
    reconciliation_name_similarity_threshold: float = Field(default=0.75, ge=0, le=1)
    reconciliation_ambiguity_score_margin: float = Field(default=0.08, ge=0, le=1)

    @field_validator("valhalla_url")
    @classmethod
    def validate_valhalla_url(cls, value: str) -> str:
        normalized = value.rstrip("/")
        parsed = urlsplit(normalized)
        if parsed.scheme not in {"http", "https"}:
            raise ValueError("valhalla_url must use http or https")
        if not parsed.hostname:
            raise ValueError("valhalla_url must include a host")
        return normalized

    @field_validator("api_auth_username")
    @classmethod
    def normalize_api_auth_username(cls, value: str) -> str:
        return value.strip()

    @field_validator("nominatim_url")
    @classmethod
    def validate_nominatim_url(cls, value: str) -> str:
        normalized = value.rstrip("/")
        parsed = urlsplit(normalized)
        if parsed.scheme not in {"http", "https"} or not parsed.hostname:
            raise ValueError("nominatim_url must use http or https and include a host")
        return normalized

    @field_validator("google_places_url")
    @classmethod
    def validate_google_places_url(cls, value: str) -> str:
        normalized = value.rstrip("/")
        parsed = urlsplit(normalized)
        if parsed.scheme != "https" or not parsed.hostname:
            raise ValueError("google_places_url must use https and include a host")
        return normalized

    @field_validator("opening_hours_timezone")
    @classmethod
    def validate_opening_hours_timezone(cls, value: str) -> str:
        try:
            ZoneInfo(value)
        except ZoneInfoNotFoundError as error:
            raise ValueError("opening_hours_timezone must be a valid IANA timezone") from error
        return value

    @model_validator(mode="after")
    def validate_reconciliation_distances(self) -> "Settings":
        if not (
            self.reconciliation_auto_match_distance_meters
            <= self.reconciliation_named_match_distance_meters
            <= self.reconciliation_max_distance_meters
        ):
            raise ValueError(
                "reconciliation distances must satisfy auto-match <= named-match <= maximum"
            )
        return self

    @model_validator(mode="after")
    def validate_corridor_radii(self) -> "Settings":
        if self.cng_corridor_minimum_radius_km > self.cng_corridor_maximum_radius_km:
            raise ValueError("cng corridor minimum radius must not exceed its maximum radius")
        return self

    @model_validator(mode="after")
    def validate_ranking_weights(self) -> "Settings":
        total = (
            self.cng_ranking_detour_weight
            + self.cng_ranking_opening_weight
            + self.cng_ranking_price_weight
            + self.cng_ranking_price_freshness_weight
        )
        if not isclose(total, 1.0, abs_tol=1e-9):
            raise ValueError("CNG ranking weights must sum to one")
        return self

    @model_validator(mode="after")
    def validate_api_authentication(self) -> "Settings":
        if (
            self.api_auth_enabled
            and self.auth_mode == "basic"
            and (
                not self.api_auth_username.strip() or not self.api_auth_password.get_secret_value()
            )
        ):
            raise ValueError(
                "api_auth_username and api_auth_password are required when API auth is enabled"
            )
        if self.api_auth_enabled and self.auth_mode == "basic":
            password = self.api_auth_password.get_secret_value()
            if (
                ":" in self.api_auth_username
                or not self.api_auth_username.isascii()
                or any(
                    ord(character) < 32 or ord(character) > 126
                    for character in self.api_auth_username
                )
                or not password.isascii()
                or any(ord(character) < 32 or ord(character) > 126 for character in password)
            ):
                raise ValueError(
                    "API auth credentials must use printable ASCII and username cannot contain ':'"
                )
        return self

    @model_validator(mode="after")
    def validate_public_security(self) -> "Settings":
        if self.auth_mode == "oidc":
            if not self.api_auth_enabled:
                raise ValueError("OIDC requires api_auth_enabled")
            issuer, jwks = urlsplit(self.oidc_issuer), urlsplit(self.oidc_jwks_url)
            for endpoint in (issuer, jwks):
                if (
                    endpoint.scheme != "https"
                    or not endpoint.hostname
                    or endpoint.username
                    or endpoint.password
                    or endpoint.query
                    or endpoint.fragment
                ):
                    raise ValueError("OIDC issuer and JWKS must be configured HTTPS URLs")
            if (issuer.hostname, issuer.port) != (jwks.hostname, jwks.port):
                raise ValueError("OIDC JWKS must share the trusted issuer origin")
        if self.security_limits_enabled and len(self.security_identity_key.get_secret_value()) < 32:
            raise ValueError(
                "Security limits require a security_identity_key of at least 32 characters"
            )
        shared_state = urlsplit(self.shared_state_url.get_secret_value())
        if self.security_limits_enabled and not shared_state.hostname:
            raise ValueError("Security limits require shared_state_url")
        if shared_state.hostname and shared_state.scheme not in {"valkey", "valkeys"}:
            raise ValueError("shared_state_url must use valkey:// or valkeys://")
        for entry in filter(None, self.security_trusted_proxies.split(",")):
            try:
                network = ip_network(entry.strip(), strict=False)
                if network.prefixlen == 0:
                    raise ValueError
            except ValueError:
                raise ValueError("Trusted proxies must be explicit IPs or bounded CIDRs") from None
        if self.environment == "production":
            if not self.api_auth_enabled or self.auth_mode != "oidc":
                raise ValueError("Production requires enabled OIDC authentication")
            if self.oidc_admin_role == self.oidc_required_role:
                raise ValueError("Production requires a separate administrative role")
            if not self.security_limits_enabled:
                raise ValueError("Production requires shared security limits")
            if len(shared_state.password or "") < 24:
                raise ValueError("Production requires a shared_state_url with a long password")
            from sqlalchemy.engine import make_url

            try:
                database = make_url(self.database_url)
                password = database.password or ""
                valid_database = (
                    database.drivername.startswith("postgresql")
                    and database.host
                    and database.username
                    and database.username != "postgres"
                    and len(password) >= 24
                    and not any(
                        word in password.lower()
                        for word in ("replace", "example", "placeholder", "local-only", "changeme")
                    )
                )
            except Exception:
                valid_database = False
            if not valid_database:
                raise ValueError(
                    "Production requires explicit PostgreSQL credentials and runtime user"
                )
            hosts = [host.strip() for host in self.security_allowed_hosts.split(",")]
            if not hosts or any(not host or "*" in host or "/" in host for host in hosts):
                raise ValueError("Production requires explicit allowed hosts without wildcards")
            for origin in filter(None, self.security_cors_origins.split(",")):
                parsed = urlsplit(origin.strip())
                if (
                    parsed.scheme != "https"
                    or not parsed.hostname
                    or parsed.username
                    or parsed.password
                    or parsed.query
                    or parsed.fragment
                    or parsed.path not in ("", "/")
                    or "*" in origin
                ):
                    raise ValueError("Production CORS origins must be explicit HTTPS origins")
            if (self.google_places_enabled or self.geocoding_provider == "nominatim_google") and (
                self.google_places_url.rstrip("/") != "https://places.googleapis.com/v1"
                or any(
                    word in self.google_places_api_key.get_secret_value().lower()
                    for word in ("replace", "placeholder", "example", "test-key")
                )
            ):
                raise ValueError(
                    "Production Google Places requires official endpoint and a real key"
                )
        return self

    @model_validator(mode="after")
    def validate_google_places_configuration(self) -> "Settings":
        active_destination_providers = tuple(
            item.strip()
            for item in self.destination_search_providers.split(",")
            if item.strip() and item.strip() != "none"
        )
        if active_destination_providers not in {(), ("google_places_new",)}:
            raise ValueError(
                "destination_search_providers must be none or google_places_new during testing"
            )
        if self.google_places_enabled != (active_destination_providers == ("google_places_new",)):
            raise ValueError(
                "google_places_enabled must match the google_places_new provider registry"
            )
        if active_destination_providers and self.geocoding_provider != "none":
            raise ValueError(
                "geocoding_provider must be none while Google-only destination search is active"
            )
        if self.tomtom_search_enabled or self.destination_search_fallback_enabled:
            raise ValueError("TomTom destination search and fallback must remain disabled")
        if self.destination_along_route_enabled != self.google_places_text_search_enabled:
            raise ValueError(
                "destination_along_route_enabled and google_places_text_search_enabled "
                "must be enabled or disabled together"
            )
        if self.destination_along_route_enabled and not self.google_places_enabled:
            raise ValueError("Search Along Route requires Google destination search")
        if self.google_places_enabled and self.google_places_contract_regime != "eea":
            raise ValueError(
                "google_places_contract_regime must be eea after billing-account verification; "
                "non_eea integration requires a separate terms review before enabling"
            )
        if (
            self.google_places_enabled or self.geocoding_provider == "nominatim_google"
        ) and not self.google_places_api_key.get_secret_value():
            raise ValueError(
                "google_places_api_key is required when Google destination search is enabled"
            )
        return self


@lru_cache
def get_settings() -> Settings:
    return Settings()


async def get_api_settings() -> Settings:
    """Resolve cached settings without scheduling a trivial thread-pool dependency."""
    return get_settings()
