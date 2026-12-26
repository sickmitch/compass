from dataclasses import asdict
from datetime import datetime
from typing import Annotated, Literal

from fastapi import APIRouter, Depends
from fastapi.responses import JSONResponse
from pydantic import Field, model_validator
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from compass.api.contracts import (
    ErrorResponse,
    StrictModel,
    database_unavailable_response,
    routing_error_response,
)
from compass.api.ranking import (
    CurrentCngPriceResponse,
    OpeningHoursEvaluationResponse,
    RankedCandidateResponse,
    RankedCandidatesApiRequest,
    RankingMetricsResponse,
    RankingPolicyResponse,
    _ranked_candidate_response,
    _ranking_policy,
    _ranking_policy_response,
)
from compass.api.routes import (
    BaseRouteResponse,
    CoordinateRequest,
    CorridorPolicyResponse,
    NetworkCostBasisResponse,
    NetworkEvaluationMetricsResponse,
    SpatialPruningMetricsResponse,
    _base_route_response,
    corridor_policy_for,
    to_route_request,
)
from compass.candidates.domain import CorridorCandidateRequest
from compass.candidates.geometry import waypoint_route_as_base_route
from compass.config import Settings, get_api_settings
from compass.db import get_session
from compass.detours.domain import NetworkCostBasis, NetworkDetourPolicy, NetworkDetourRequest
from compass.fuels import GAS_FUELS, FuelType
from compass.predictive.domain import (
    GasolineFallback,
    PredictiveCandidatesRequest,
    PredictiveItinerary,
    PredictiveItineraryStop,
    PredictiveRankedCandidate,
)
from compass.predictive.itinerary_search import ItinerarySearchLimits
from compass.predictive.mixed_domain import MixedFuelPlan, MixedFuelStop, ReserveFuel
from compass.predictive.mixed_fuel import MixedFuelPolicy
from compass.predictive.service import evaluate_predictive_cng_candidates
from compass.ranking.domain import RankedCandidatesRequest
from compass.routing.dependencies import get_routing_provider
from compass.routing.domain import (
    Coordinate,
    RoutingError,
    RoutingProvider,
    with_waypoints,
)

router = APIRouter(prefix="/api/v1", tags=["predictive-refuelling"])


class MixedFuelApiRequest(StrictModel):
    """The liquid fuel that a CNG or LPG vehicle burns after its gas."""

    fuel_type: Literal[FuelType.GASOLINE, FuelType.DIESEL]
    estimated_remaining_range_km: float = Field(
        ge=0,
        le=2000,
        description=(
            "Driver-estimated range left in the reserve fuel tank at the request origin. Zero is "
            "valid. A value within the reserve counts as no usable range."
        ),
    )
    reserve_range_km: float = Field(
        ge=0, lt=2000, description="Range that must remain in the reserve fuel tank.",
    )
    full_range_km: float | None = Field(
        default=None,
        gt=0,
        le=2000,
        description=(
            "Range of a full reserve fuel tank. Without it no reserve fuel stop is proposed."
        ),
    )
    refuel_intermediate_stop_indexes: list[int] = Field(
        default_factory=list,
        max_length=8,
        description=(
            "Zero-based intermediate_stops where the driver fills the reserve fuel tank. Requires "
            "full_range_km. These stops also add refuelling time to later arrivals. Do not list a "
            "stop for a fuel that this vehicle does not use."
        ),
    )

    @model_validator(mode="after")
    def validate_reserve_fuel(self) -> "MixedFuelApiRequest":
        if self.full_range_km is not None:
            if self.reserve_range_km >= self.full_range_km:
                raise ValueError("mixed_fuel reserve must be lower than full_range_km")
            if self.estimated_remaining_range_km > self.full_range_km:
                raise ValueError("mixed_fuel remaining range must not exceed full_range_km")
        elif self.refuel_intermediate_stop_indexes:
            raise ValueError("refuel_intermediate_stop_indexes requires full_range_km")
        indexes = self.refuel_intermediate_stop_indexes
        if len(set(indexes)) != len(indexes) or any(index < 0 for index in indexes):
            raise ValueError("refuel_intermediate_stop_indexes must be distinct and not negative")
        return self


class PredictiveCandidatesApiRequest(RankedCandidatesApiRequest):
    effective_cng_range_km: float = Field(
        gt=0,
        le=2000,
        description="Full usable range of the requested fuel. It also controls corridor width.",
    )
    estimated_remaining_cng_range_km: float = Field(
        ge=0,
        le=2000,
        description=(
            "Caller-estimated range of the requested fuel at the request origin. It must exceed "
            "the reserve; with mixed_fuel it may also equal it, when no usable gas is left."
        ),
    )
    reserve_cng_range_km: float = Field(
        ge=0,
        lt=2000,
        description="Safety range that must remain on arrival at a suggested station.",
    )
    estimated_remaining_gasoline_range_km: float | None = Field(
        default=None,
        gt=0,
        le=2000,
        description=(
            "Caller-estimated gasoline range remaining at the request origin. "
            "Supplying it enables an explicit direct-route fallback only when no complete "
            "CNG itinerary exists."
        ),
    )
    reserve_gasoline_range_km: float | None = Field(
        default=None,
        ge=0,
        lt=2000,
        description="Gasoline safety range that must remain at the destination.",
    )
    mixed_fuel: MixedFuelApiRequest | None = Field(
        default=None,
        description=(
            "Reserve fuel of a CNG or LPG vehicle. If gas alone cannot complete the trip, the "
            "response may propose a trip that uses gas first and then this fuel. It replaces the "
            "gasoline fallback fields."
        ),
    )
    excluded_mimit_station_ids: list[str] = Field(
        default_factory=list,
        max_length=32,
        description=(
            "Official MIMIT station IDs that must not be considered for this replacement plan."
        ),
    )

    @model_validator(mode="after")
    def validate_predictive_ranges(self) -> "PredictiveCandidatesApiRequest":
        if self.estimated_remaining_cng_range_km > self.effective_cng_range_km:
            raise ValueError("estimated remaining range must not exceed effective vehicle range")
        if self.reserve_cng_range_km > self.estimated_remaining_cng_range_km or (
            self.mixed_fuel is None
            and self.reserve_cng_range_km == self.estimated_remaining_cng_range_km
        ):
            raise ValueError("reserve range must be lower than estimated remaining range")
        if self.mixed_fuel is not None:
            if self.reserve_cng_range_km >= self.effective_cng_range_km:
                raise ValueError("reserve range must be lower than effective vehicle range")
            if self.fuel_type not in GAS_FUELS:
                raise ValueError("mixed_fuel applies only to cng and lpg")
            if (
                self.estimated_remaining_gasoline_range_km is not None
                or self.reserve_gasoline_range_km is not None
            ):
                raise ValueError("mixed_fuel replaces the gasoline fallback fields")
            if any(
                index >= len(self.intermediate_stops)
                for index in self.mixed_fuel.refuel_intermediate_stop_indexes
            ):
                raise ValueError("refuel_intermediate_stop_indexes must refer to existing stops")
        if (
            self.fuel_type not in GAS_FUELS
            and self.estimated_remaining_gasoline_range_km is not None
        ):
            raise ValueError("gasoline fallback applies only to cng and lpg")
        if (self.estimated_remaining_gasoline_range_km is None) != (
            self.reserve_gasoline_range_km is None
        ):
            raise ValueError("gasoline remaining range and reserve must be supplied together")
        if (
            self.estimated_remaining_gasoline_range_km is not None
            and self.reserve_gasoline_range_km is not None
            and self.reserve_gasoline_range_km >= self.estimated_remaining_gasoline_range_km
        ):
            raise ValueError("gasoline reserve must be lower than estimated remaining range")
        if len(set(self.excluded_mimit_station_ids)) != len(self.excluded_mimit_station_ids):
            raise ValueError("excluded_mimit_station_ids must not contain duplicates")
        if any(
            not station_id.isascii() or not station_id.isdigit() or len(station_id) > 32
            for station_id in self.excluded_mimit_station_ids
        ):
            raise ValueError("excluded_mimit_station_ids must contain official numeric IDs")
        return self


class PredictiveRangeBasisResponse(StrictModel):
    effective_cng_range_km: float = Field(gt=0)
    estimated_remaining_cng_range_km: float = Field(ge=0)
    reserve_cng_range_km: float = Field(ge=0)
    usable_range_before_reserve_km: float = Field(ge=0)
    remaining_route_distance_km: float = Field(ge=0)
    range_shortfall_to_destination_km: float = Field(ge=0)
    destination_reachable_with_reserve: bool
    remaining_route_origin: Literal["request_origin"]
    consumption_model: Literal["caller_estimated_remaining_range"]


class PredictiveReachabilityMetricsResponse(StrictModel):
    detour_eligible_candidate_count: int = Field(ge=0)
    reachable_before_reserve_count: int = Field(ge=0)
    excluded_unreachable_before_reserve_count: int = Field(ge=0)
    ranked_reachable_candidate_count: int = Field(ge=0)
    furthest_reachable_route_fraction: float | None = Field(default=None, ge=0, le=1)
    evaluation_skipped_destination_reachable: bool
    pairwise_matrix_calls: int = Field(ge=0)
    pairwise_matrix_fallback_splits: int = Field(ge=0)
    pairwise_matrix_location_failures: int = Field(ge=0)
    itinerary_search_labels: int = Field(ge=0)


class PredictiveRankedCandidateResponse(StrictModel):
    candidate: RankedCandidateResponse
    estimated_remaining_range_at_arrival_km: float = Field(ge=0)
    reserve_margin_at_arrival_km: float = Field(ge=0)


class PredictiveItineraryStopResponse(StrictModel):
    sequence: int = Field(gt=0)
    station_id: int = Field(gt=0)
    mimit_station_id: str
    name: str | None
    municipality: str | None
    province: str | None
    location: CoordinateRequest
    arrival_at: datetime
    leg_distance_meters: float = Field(ge=0)
    leg_duration_seconds: float = Field(ge=0)
    available_range_at_departure_km: float = Field(gt=0)
    estimated_remaining_range_at_arrival_km: float = Field(ge=0)
    reserve_margin_at_arrival_km: float = Field(ge=0)
    opening: OpeningHoursEvaluationResponse
    phone: str | None
    brand: str | None
    operator: str | None
    osm_match_confidence: float | None = Field(default=None, ge=0, le=1)
    price: CurrentCngPriceResponse | None
    dwell_time_seconds: int = Field(ge=0)
    insertion_leg_index: int = Field(
        default=0,
        ge=0,
        description=(
            "Zero-based leg of the mandatory user-waypoint itinerary where this CNG stop "
            "must be inserted."
        ),
    )


class PredictiveDestinationLegResponse(StrictModel):
    distance_meters: float = Field(ge=0)
    duration_seconds: float = Field(ge=0)
    available_range_at_departure_km: float = Field(gt=0)
    estimated_remaining_range_at_arrival_km: float = Field(ge=0)
    reserve_margin_at_arrival_km: float = Field(ge=0)
    destination_eta: datetime


class PredictiveItineraryResponse(StrictModel):
    stops: list[PredictiveItineraryStopResponse] = Field(min_length=1)
    destination_leg: PredictiveDestinationLegResponse
    total_distance_meters: float = Field(ge=0)
    total_duration_seconds: float = Field(ge=0)
    total_refueling_dwell_seconds: float = Field(ge=0)
    total_trip_duration_seconds: float = Field(ge=0)
    refuel_assumption: Literal["full_effective_range_after_each_stop"]
    distance_model: Literal["road_network"]


class GasolineFallbackResponse(StrictModel):
    estimated_remaining_gasoline_range_km: float = Field(gt=0)
    reserve_gasoline_range_km: float = Field(ge=0)
    usable_gasoline_range_km: float = Field(gt=0)
    cng_range_used_before_switch_km: float = Field(ge=0)
    required_gasoline_range_km: float = Field(ge=0)
    gasoline_margin_at_destination_km: float = Field(ge=0)
    strategy: Literal["direct_after_cng_reserve"]


class PredictiveCandidatesResponse(StrictModel):
    stage: Literal["predictive_ranking"] = "predictive_ranking"
    suggestion_state: Literal[
        "not_needed",
        "suggested",
        "gasoline_fallback",
        "no_reachable_station",
        "no_eligible_station",
        "no_complete_itinerary",
        "search_incomplete",
    ] = Field(
        description=(
            "search_incomplete occurs only for gasoline and diesel: no plan was found, but the "
            "search was bounded and cannot exclude one."
        ),
    )
    departure_at: datetime
    maximum_detour_minutes: float = Field(ge=0)
    excluded_mimit_station_ids: list[str]
    base_route: BaseRouteResponse
    corridor: CorridorPolicyResponse
    spatial_pruning: SpatialPruningMetricsResponse
    cost_basis: NetworkCostBasisResponse
    network_evaluation: NetworkEvaluationMetricsResponse
    range_basis: PredictiveRangeBasisResponse
    reachability_evaluation: PredictiveReachabilityMetricsResponse
    ranking_policy: RankingPolicyResponse
    ranking_evaluation: RankingMetricsResponse
    candidates: list[PredictiveRankedCandidateResponse]
    itinerary: PredictiveItineraryResponse | None
    gasoline_fallback: GasolineFallbackResponse | None


class MixedFuelLegResponse(StrictModel):
    """Travel since the previous proposed stop. Ranges include each tank's reserve.

    A leg can cross mandatory waypoints. If the driver fills the reserve fuel tank at one of them,
    its range at arrival can exceed its range at departure.
    """

    distance_meters: float = Field(ge=0)
    duration_seconds: float = Field(ge=0)
    reserve_fuel_distance_meters: float = Field(
        ge=0, description="Part of the leg driven on the reserve fuel, after the gas.",
    )
    primary_range_at_departure_km: float = Field(ge=0)
    primary_range_at_arrival_km: float = Field(ge=0)
    reserve_fuel_range_at_departure_km: float = Field(ge=0)
    reserve_fuel_range_at_arrival_km: float = Field(ge=0)


class MixedFuelStopResponse(StrictModel):
    sequence: int = Field(gt=0)
    fuel_type: FuelType
    station_id: int = Field(gt=0)
    mimit_station_id: str
    name: str | None
    municipality: str | None
    province: str | None
    location: CoordinateRequest
    arrival_at: datetime
    leg: MixedFuelLegResponse
    opening: OpeningHoursEvaluationResponse
    phone: str | None
    brand: str | None
    operator: str | None
    osm_match_confidence: float | None = Field(default=None, ge=0, le=1)
    price: CurrentCngPriceResponse | None
    dwell_time_seconds: int = Field(ge=0)
    insertion_leg_index: int = Field(
        ge=0,
        description="Zero-based leg of the intermediate_stops itinerary that holds this stop.",
    )


class MixedFuelPlanResponse(StrictModel):
    """A proposal that the driver accepts or refuses, checked leg by leg on the routed trip.

    Two consecutive stops with the same station buy both fuels there.
    """

    reserve_fuel_type: FuelType
    stops: list[MixedFuelStopResponse] = Field(
        description="Empty when the residual reserve fuel alone completes the trip.",
    )
    destination_leg: MixedFuelLegResponse
    destination_eta: datetime
    reserve_fuel_stop_count: int = Field(ge=0)
    reserve_fuel_distance_meters: float = Field(ge=0)
    total_distance_meters: float = Field(ge=0)
    total_duration_seconds: float = Field(ge=0)
    total_refueling_dwell_seconds: float = Field(
        ge=0,
        description="Includes the listed intermediate stops where the driver refuels.",
    )
    total_trip_duration_seconds: float = Field(ge=0)
    refuel_assumption: Literal["full_range_after_each_stop"] = "full_range_after_each_stop"
    consumption_order: Literal["primary_then_reserve"] = "primary_then_reserve"
    distance_model: Literal["road_network"] = "road_network"


class MixedFuelCandidatesResponse(PredictiveCandidatesResponse):
    """Returned only when the request contains mixed_fuel."""

    suggestion_state: Literal[
        "not_needed",
        "suggested",
        "mixed_fuel",
        "no_reachable_station",
        "no_eligible_station",
        "no_complete_itinerary",
        "search_incomplete",
    ] = Field(
        description=(
            "mixed_fuel means that gas alone is not enough and mixed_fuel_plan holds a proposal. "
            "The other failures cover both fuels. search_incomplete means that no plan was found, "
            "but the search was bounded and cannot exclude one."
        ),
    )
    mixed_fuel_plan: MixedFuelPlanResponse | None


@router.post(
    "/cng/predictive-candidates",
    response_model=PredictiveCandidatesResponse | MixedFuelCandidatesResponse,
    responses={
        422: {"model": ErrorResponse, "description": "Invalid range request or no route."},
        502: {"model": ErrorResponse, "description": "Invalid routing provider response."},
        503: {"model": ErrorResponse, "description": "Database or routing unavailable."},
    },
)
async def predictive_candidates(
    request: PredictiveCandidatesApiRequest,
    session: Annotated[Session, Depends(get_session)],
    provider: Annotated[RoutingProvider, Depends(get_routing_provider)],
    settings: Annotated[Settings, Depends(get_api_settings)],
) -> PredictiveCandidatesResponse | MixedFuelCandidatesResponse | JSONResponse:
    route_request = to_route_request(request, settings)
    predictive_request = PredictiveCandidatesRequest(
        ranked_request=RankedCandidatesRequest(
            network_request=NetworkDetourRequest(
                corridor_request=CorridorCandidateRequest(
                    route=route_request,
                    effective_cng_range_km=request.effective_cng_range_km,
                    fuel_type=request.fuel_type,
                    excluded_mimit_station_ids=tuple(request.excluded_mimit_station_ids),
                    first_leg_range_km=(
                        request.estimated_remaining_cng_range_km - request.reserve_cng_range_km
                    ),
                ),
                maximum_detour_seconds=request.maximum_detour_minutes * 60,
                departure_at=request.departure_at,
            ),
            include_closed=request.include_closed,
        ),
        estimated_remaining_cng_range_km=request.estimated_remaining_cng_range_km,
        reserve_cng_range_km=request.reserve_cng_range_km,
        estimated_remaining_gasoline_range_km=(request.estimated_remaining_gasoline_range_km),
        reserve_gasoline_range_km=request.reserve_gasoline_range_km,
        reserve_fuel=(
            ReserveFuel(
                fuel_type=request.mixed_fuel.fuel_type,
                estimated_remaining_range_km=request.mixed_fuel.estimated_remaining_range_km,
                reserve_range_km=request.mixed_fuel.reserve_range_km,
                full_range_km=request.mixed_fuel.full_range_km,
                refuel_waypoint_indexes=tuple(
                    request.mixed_fuel.refuel_intermediate_stop_indexes
                ),
            )
            if request.mixed_fuel is not None
            else None
        ),
    )
    corridor_policy = corridor_policy_for(settings, request.fuel_type)
    ranking_policy = _ranking_policy(
        settings,
        # LPG responses have always declared the CNG price policy here; keep them unchanged.
        FuelType.CNG if request.fuel_type in GAS_FUELS else request.fuel_type,
    )
    try:
        base_route = None
        waypoint_route = None
        mandatory_waypoints: tuple[Coordinate, ...] = ()
        if request.intermediate_stops:
            mandatory_waypoints = tuple(
                Coordinate(stop.latitude, stop.longitude)
                for stop in request.intermediate_stops
            )
            waypoint_route = await provider.route_with_waypoints(
                with_waypoints(route_request, mandatory_waypoints)
            )
            base_route = waypoint_route_as_base_route(
                waypoint_route,
                max_points=settings.route_geometry_max_points,
            )
        result = await evaluate_predictive_cng_candidates(
            session,
            provider,
            predictive_request,
            corridor_policy=corridor_policy,
            detour_policy=NetworkDetourPolicy(
                matrix_batch_size=settings.valhalla_matrix_batch_size
            ),
            ranking_policy=ranking_policy,
            max_route_geometry_points=settings.route_geometry_max_points,
            cost_basis=NetworkCostBasis(),
            dwell_seconds_per_refueling_stop=settings.cng_refuel_dwell_seconds,
            base_route=base_route,
            waypoint_route=waypoint_route,
            mandatory_waypoints=mandatory_waypoints,
            search_limits=ItinerarySearchLimits(
                labels=settings.itinerary_search_label_limit,
                matrix_calls=settings.liquid_itinerary_matrix_call_limit,
            ),
            mixed_fuel_policy=(
                MixedFuelPolicy(
                    corridor=corridor_policy_for(settings, request.mixed_fuel.fuel_type),
                    ranking=_ranking_policy(settings, request.mixed_fuel.fuel_type),
                    label_limit=settings.itinerary_search_label_limit,
                    matrix_call_limit=settings.mixed_itinerary_matrix_call_limit,
                )
                if request.mixed_fuel is not None
                else None
            ),
        )
    except RoutingError as error:
        return routing_error_response(error)
    except SQLAlchemyError:
        return database_unavailable_response()

    ranking = result.ranking_result
    network = ranking.network_result
    spatial = network.spatial_result
    fields = dict(
        suggestion_state=result.suggestion_state,
        departure_at=network.departure_at,
        maximum_detour_minutes=network.maximum_detour_seconds / 60,
        excluded_mimit_station_ids=request.excluded_mimit_station_ids,
        base_route=_base_route_response(
            spatial.base_route,
            departure_at=network.departure_at,
        ),
        corridor=CorridorPolicyResponse.model_validate(asdict(spatial.corridor)),
        spatial_pruning=SpatialPruningMetricsResponse.model_validate(asdict(spatial.metrics)),
        cost_basis=NetworkCostBasisResponse.model_validate(asdict(network.cost_basis)),
        network_evaluation=NetworkEvaluationMetricsResponse.model_validate(
            asdict(result.ranking_result.network_result.metrics)
        ),
        range_basis=PredictiveRangeBasisResponse.model_validate(asdict(result.range_basis)),
        reachability_evaluation=PredictiveReachabilityMetricsResponse.model_validate(
            asdict(result.reachability)
        ),
        ranking_policy=_ranking_policy_response(ranking.policy, ranking.include_closed),
        ranking_evaluation=RankingMetricsResponse.model_validate(asdict(ranking.metrics)),
        candidates=[_predictive_candidate_response(candidate) for candidate in result.candidates],
        itinerary=(
            _predictive_itinerary_response(result.itinerary)
            if result.itinerary is not None
            else None
        ),
        gasoline_fallback=(
            _gasoline_fallback_response(result.gasoline_fallback)
            if result.gasoline_fallback is not None
            else None
        ),
    )
    if request.mixed_fuel is None:
        # Released clients reject unknown fields, so the mixed-fuel ones stay out.
        return PredictiveCandidatesResponse(**fields)
    return MixedFuelCandidatesResponse(
        **fields,
        mixed_fuel_plan=(
            _mixed_fuel_plan_response(result.mixed_fuel_plan)
            if result.mixed_fuel_plan is not None
            else None
        ),
    )


def _mixed_fuel_plan_response(plan: MixedFuelPlan) -> MixedFuelPlanResponse:
    return MixedFuelPlanResponse(
        reserve_fuel_type=plan.reserve_fuel_type,
        stops=[
            MixedFuelStopResponse.model_validate({
                **_stop_fields(stop),
                "fuel_type": stop.fuel_type,
                "leg": asdict(stop.leg),
            })
            for stop in plan.stops
        ],
        destination_leg=MixedFuelLegResponse.model_validate(asdict(plan.destination_leg)),
        destination_eta=plan.destination_eta,
        reserve_fuel_stop_count=plan.reserve_fuel_stop_count,
        reserve_fuel_distance_meters=plan.reserve_fuel_distance_meters,
        total_distance_meters=plan.total_distance_meters,
        total_duration_seconds=plan.total_duration_seconds,
        total_refueling_dwell_seconds=plan.total_refueling_dwell_seconds,
        total_trip_duration_seconds=(
            plan.total_duration_seconds + plan.total_refueling_dwell_seconds
        ),
    )


def _gasoline_fallback_response(
    fallback: GasolineFallback,
) -> GasolineFallbackResponse:
    return GasolineFallbackResponse.model_validate(asdict(fallback))


def _predictive_candidate_response(
    candidate: PredictiveRankedCandidate,
) -> PredictiveRankedCandidateResponse:
    return PredictiveRankedCandidateResponse.model_validate(
        {
            "candidate": _ranked_candidate_response(candidate.ranked),
            "estimated_remaining_range_at_arrival_km": (
                candidate.estimated_remaining_range_at_arrival_km
            ),
            "reserve_margin_at_arrival_km": candidate.reserve_margin_at_arrival_km,
        }
    )


def _predictive_itinerary_response(
    itinerary: PredictiveItinerary,
) -> PredictiveItineraryResponse:
    return PredictiveItineraryResponse(
        stops=[_predictive_itinerary_stop_response(stop) for stop in itinerary.stops],
        destination_leg=PredictiveDestinationLegResponse.model_validate(
            asdict(itinerary.destination_leg)
        ),
        total_distance_meters=itinerary.total_distance_meters,
        total_duration_seconds=itinerary.total_duration_seconds,
        total_refueling_dwell_seconds=itinerary.total_refueling_dwell_seconds,
        total_trip_duration_seconds=itinerary.total_trip_duration_seconds,
        refuel_assumption=itinerary.refuel_assumption,
        distance_model=itinerary.distance_model,
    )


def _predictive_itinerary_stop_response(
    stop: PredictiveItineraryStop,
) -> PredictiveItineraryStopResponse:
    return PredictiveItineraryStopResponse.model_validate(
        {
            **_stop_fields(stop),
            "leg_distance_meters": stop.leg_distance_meters,
            "leg_duration_seconds": stop.leg_duration_seconds,
            "available_range_at_departure_km": stop.available_range_at_departure_km,
            "estimated_remaining_range_at_arrival_km": (
                stop.estimated_remaining_range_at_arrival_km
            ),
            "reserve_margin_at_arrival_km": stop.reserve_margin_at_arrival_km,
        }
    )


def _stop_fields(stop: PredictiveItineraryStop | MixedFuelStop) -> dict:
    price = stop.price
    return {
        "sequence": stop.sequence,
        "station_id": stop.station.station_id,
        "mimit_station_id": stop.station.mimit_station_id,
        "name": stop.station.name,
        "municipality": stop.station.municipality,
        "province": stop.station.province,
        "location": {
            "latitude": stop.station.latitude,
            "longitude": stop.station.longitude,
        },
        "arrival_at": stop.arrival_at,
        "opening": asdict(stop.opening),
        "phone": stop.phone,
        "brand": stop.brand,
        "operator": stop.operator,
        "osm_match_confidence": stop.osm_match_confidence,
        "price": (
            {**asdict(price), "unit_price": float(price.unit_price)}
            if price is not None
            else None
        ),
        "dwell_time_seconds": stop.dwell_time_seconds,
        "insertion_leg_index": stop.insertion_leg_index,
    }
