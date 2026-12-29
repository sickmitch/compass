package org.compass.cng.navigation

import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.GasolineFallback
import org.compass.cng.domain.model.Maneuver
import org.compass.cng.domain.model.NavigationTiming
import org.compass.cng.domain.model.OpeningAtEta
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteSpeedLimit
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.model.RouteWithIntermediateStop
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.model.RouteObjective
import java.time.Instant

enum class NavigationPhase {
    IDLE,
    ROUTE_PREVIEW,
    NAVIGATING,
    APPROACHING_MANEUVER,
    APPROACHING_FUEL_STOP,
    AT_FUEL_STOP,
    AT_INTERMEDIATE_STOP,
    REROUTING,
    GPS_LOST,
    ARRIVED,
}

data class NavigationFuelStop(
    val sequence: Int,
    val mimitStationId: String,
    val name: String?,
    val municipality: String?,
    val province: String?,
    val location: Coordinate,
    val expectedArrivalAt: java.time.OffsetDateTime?,
    val dwellTimeSeconds: Int,
    val opening: OpeningAtEta? = null,
    val phone: String? = null,
    val brand: String? = null,
    val operator: String? = null,
    val price: CngPrice? = null,
    /** Fuel bought here; null means the route fuel. */
    val fuelType: FuelType? = null,
    /** The driver placed this stop: replanning must keep it. */
    val chosenByDriver: Boolean = false,
)

data class NavigationIntermediateStop(
    val sequence: Int,
    val location: Coordinate,
    val mapLabel: String = "Tappa intermedia",
)

data class NavigationOrderedStop(
    val label: String,
    val cngStop: SelectedCngStop? = null,
)

enum class NavigationIntermediateStopLifecycle {
    PLANNED,
    APPROACHING,
    ARRIVED,
    COMPLETED,
}

enum class NavigationFuelStopLifecycle {
    PLANNED,
    APPROACHING,
    ARRIVED,
    REFUELING,
    COMPLETED,
    SKIPPED,
    REPLACED,
}

data class NavigationLeg(
    val sequence: Int,
    val origin: Coordinate,
    val destination: Coordinate,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val geometry: List<Coordinate>,
    val maneuvers: List<Maneuver>,
    val shapeIndexOffset: Int,
    val availableRangeAtDepartureKm: Double? = null,
    val estimatedRemainingRangeAtArrivalKm: Double? = null,
    val reserveMarginAtArrivalKm: Double? = null,
    /** Present only on a two-tank trip. */
    val reserveFuelRangeAtDepartureKm: Double? = null,
    val reserveFuelRangeAtArrivalKm: Double? = null,
    val speedLimits: List<RouteSpeedLimit> = emptyList(),
    val speedLimitSource: String? = null,
) {
    init {
        require(speedLimitSource == null || speedLimitSource == "valhalla_graph")
        require(speedLimits.isEmpty() || speedLimitSource == "valhalla_graph")
        require(speedLimits.all {
            it.beginShapeIndex >= shapeIndexOffset &&
                it.endShapeIndex <= shapeIndexOffset + geometry.lastIndex
        }) { "leg speed-limit profile exceeds its joined geometry range" }
    }
}

data class NavigationFuelPlan(
    val effectiveCngRangeKm: Double,
    val initialRemainingCngRangeKm: Double,
    val reserveCngRangeKm: Double,
    val maximumDetourMinutes: Double? = null,
    val excludedMimitStationIds: Set<String> = emptySet(),
    /** Set only when the driver accepted a trip on gas plus a reserve fuel. */
    val reserveTank: NavigationReserveTank? = null,
)

data class NavigationRoute(
    val routeId: String,
    val origin: Coordinate,
    val destination: Coordinate,
    val totalDistanceMeters: Double,
    val drivingDurationSeconds: Double,
    val totalTripDurationSeconds: Double,
    val geometry: List<Coordinate>,
    val legs: List<NavigationLeg>,
    val maneuvers: List<Maneuver>,
    val fuelStops: List<NavigationFuelStop>,
    val intermediateStops: List<NavigationIntermediateStop> = emptyList(),
    val fuelPlan: NavigationFuelPlan? = null,
    val timing: NavigationTiming,
    val provider: String,
    val gasolineFallback: GasolineFallback? = null,
    val speedLimits: List<RouteSpeedLimit> = emptyList(),
    val speedLimitSource: String? = null,
    val allowsHighways: Boolean = true,
    val travelMode: RouteTravelMode = RouteTravelMode.DRIVING,
    val fuelType: FuelType = FuelType.CNG,
    val objective: RouteObjective = RouteObjective.TIME,
) {
    init {
        require(speedLimitSource == null || speedLimitSource == "valhalla_graph")
        require(speedLimits.isEmpty() || speedLimitSource == "valhalla_graph")
        require(speedLimits.zipWithNext().all { (first, second) ->
            second.beginShapeIndex >= first.endShapeIndex
        }) { "navigation speed-limit profile must be ordered and non-overlapping" }
        require(speedLimits.all { it.endShapeIndex <= geometry.lastIndex }) {
            "navigation speed-limit profile exceeds route geometry"
        }
    }

    fun fuelOf(stop: NavigationFuelStop): FuelType = stop.fuelType ?: fuelType

    /** True when a stop buys a fuel other than the one the route range is computed on. */
    val hasOtherFuelStops: Boolean get() = fuelStops.any { fuelOf(it) != fuelType }

    /** Sets the primary fuel and records it on the stops that do not state their own. */
    fun withPrimaryFuel(fuel: FuelType): NavigationRoute = copy(
        fuelType = fuel,
        fuelStops = fuelStops.map { it.copy(fuelType = it.fuelType ?: fuel) },
    )

    fun asRoutePreview(): RoutePreview = RoutePreview(
        origin = origin,
        destination = destination,
        distanceMeters = totalDistanceMeters,
        durationSeconds = drivingDurationSeconds,
        geometry = geometry,
        maneuvers = maneuvers,
        provider = provider,
        navigation = timing,
        speedLimits = speedLimits,
        speedLimitSource = speedLimitSource,
        allowsHighways = allowsHighways,
        travelMode = travelMode,
        objective = objective,
    )
}

data class NavigationRouteUpdateNotice(
    val routeId: String,
    val previousDurationSeconds: Double,
    val updatedDurationSeconds: Double,
    val createdAtEpochMillis: Long,
) {
    init {
        require(routeId.isNotBlank())
        require(previousDurationSeconds.isFinite() && previousDurationSeconds >= 0.0)
        require(updatedDurationSeconds.isFinite() && updatedDurationSeconds >= 0.0)
        require(createdAtEpochMillis >= 0L)
    }

    val durationDeltaSeconds: Double
        get() = updatedDurationSeconds - previousDurationSeconds
}

data class NavigationState(
    val phase: NavigationPhase = NavigationPhase.IDLE,
    val route: NavigationRoute? = null,
    val rawLocation: NavigationLocation? = null,
    val navigationPosition: NavigationPosition? = null,
    val currentRoadName: String? = null,
    val distanceRemainingMeters: Double? = null,
    val drivingDurationRemainingSeconds: Double? = null,
    val totalDurationRemainingSeconds: Double? = null,
    val estimatedArrivalAt: Instant? = null,
    val currentManeuver: Maneuver? = null,
    val nextManeuver: Maneuver? = null,
    val distanceToNextManeuverMeters: Double? = null,
    val routeProgressFraction: Double = 0.0,
    // Keep journey progress stable when the residual route is replaced.
    val journeyProgressOffset: Double = 0.0,
    val journeyProgressFraction: Double = routeProgressFraction,
    // Planned driving seconds completed on routes replaced during this navigation.
    val journeyCompletedDrivingSeconds: Double = 0.0,
    val nextFuelStop: NavigationFuelStopProgress? = null,
    val fuelStopProgress: List<NavigationFuelStopProgress> = emptyList(),
    val activeFuelStopVisit: NavigationFuelStopVisit? = null,
    val lastCompletedFuelStop: NavigationFuelStop? = null,
    val nextIntermediateStop: NavigationIntermediateStopProgress? = null,
    val intermediateStopProgress: List<NavigationIntermediateStopProgress> = emptyList(),
    val activeIntermediateStopVisit: NavigationIntermediateStopVisit? = null,
    val lastCompletedIntermediateStop: NavigationIntermediateStop? = null,
    val lastIntermediateStopCompletionMode: NavigationIntermediateStopCompletionMode? = null,
    val offRouteStatus: OffRouteStatus = OffRouteStatus.ON_ROUTE,
    val distanceFromRouteMeters: Double? = null,
    val routeMatchConfidence: Double? = null,
    val offRouteDurationMillis: Long = 0L,
    val gpsStatus: GpsStatus = GpsStatus.UNAVAILABLE,
    val reroutingStatus: ReroutingStatus = ReroutingStatus.IDLE,
    val routeUpdateReason: RouteUpdateReason? = null,
    val routeUpdateFailure: RouteUpdateFailure? = null,
    val lastSuccessfulRouteRefreshEpochMillis: Long? = null,
    val routeUpdateNotice: NavigationRouteUpdateNotice? = null,
    val lastSpokenInstruction: String? = null,
    val voiceGuidanceEnabled: Boolean = true,
    val rejectedLocationCount: Int = 0,
    val routeSource: NavigationRouteSource = NavigationRouteSource.LIVE,
    val routeCachedAtEpochMillis: Long? = null,
    val connectivity: NavigationConnectivity = NavigationConnectivity.ONLINE,
    val locationMode: NavigationLocationMode = NavigationLocationMode.DEVICE,
) {
    val snappedLocation: Coordinate?
        get() = navigationPosition?.coordinate

    val currentRouteSegmentIndex: Int?
        get() = navigationPosition?.routeSegmentIndex

    val currentSpeedMetersPerSecond: Double
        get() = navigationPosition?.speedMetersPerSecond ?: 0.0

    val currentSpeedLimitKph: Int?
        get() {
            if (offRouteStatus != OffRouteStatus.ON_ROUTE) return null
            val segmentIndex = currentRouteSegmentIndex ?: return null
            return route?.speedLimits
                ?.firstOrNull { segmentIndex in it.beginShapeIndex until it.endShapeIndex }
                ?.speedLimitKph
        }

    val vehicleBearingDegrees: Double?
        get() = navigationPosition?.bearingDegrees
}

enum class NavigationLocationMode {
    DEVICE,
    DEMO_REPLAY,
}

enum class NavigationRouteSource {
    LIVE,
    CACHE,
}

enum class NavigationConnectivity {
    ONLINE,
    OFFLINE,
    RECOVERING,
    REROUTING_UNAVAILABLE,
}

enum class ReroutingStatus {
    IDLE,
    IN_PROGRESS,
    FAILED,
}

enum class RouteUpdateReason {
    OFF_ROUTE,
    CONNECTIVITY_RECOVERY,
    MANUAL_DEBUG,
    FUEL_STOP_UNAVAILABLE,
}

enum class RouteUpdateFailure {
    NETWORK_OR_SERVER,
    NO_SAFE_FUEL_ALTERNATIVE,
    FUEL_RANGE_PLAN_REQUIRED,
}

enum class OffRouteStatus {
    ON_ROUTE,
    SUSPECTED,
    OFF_ROUTE,
}

enum class GpsStatus {
    UNAVAILABLE,
    ACQUIRING,
    ACTIVE,
    LOST,
}

data class NavigationLocation(
    val coordinate: Coordinate,
    val accuracyMeters: Double,
    val speedMetersPerSecond: Double?,
    val bearingDegrees: Double?,
    val timestampEpochMillis: Long,
    val receivedAtEpochMillis: Long? = null,
)

/** The single authoritative map-matched vehicle position exposed to navigation consumers. */
data class NavigationPosition(
    val coordinate: Coordinate,
    val routeSegmentIndex: Int,
    val speedMetersPerSecond: Double,
    val bearingDegrees: Double,
    val horizontalAccuracyMeters: Double,
    val timestampEpochMillis: Long,
)

data class NavigationFuelStopProgress(
    val stop: NavigationFuelStop,
    val distanceRemainingMeters: Double,
    val lifecycle: NavigationFuelStopLifecycle = NavigationFuelStopLifecycle.PLANNED,
    val estimatedArrivalAt: Instant? = null,
)

data class NavigationIntermediateStopProgress(
    val stop: NavigationIntermediateStop,
    val distanceRemainingMeters: Double,
    val lifecycle: NavigationIntermediateStopLifecycle =
        NavigationIntermediateStopLifecycle.PLANNED,
    val estimatedArrivalAt: Instant? = null,
)

enum class NavigationIntermediateStopCompletionMode {
    USER_CONFIRMATION,
    GPS_DEPARTURE,
}

data class NavigationIntermediateStopVisit(
    val stop: NavigationIntermediateStop,
    val arrivedAtEpochMillis: Long,
) {
    init {
        require(arrivedAtEpochMillis >= 0L)
    }
}

enum class NavigationFuelStopCompletionMode {
    USER_CONFIRMATION,
}

/**
 * Authoritative in-session stop visit. The navigation engine owns this clock so UI recreation,
 * GPS movement and map rendering cannot accidentally complete a refuelling stop.
 */
data class NavigationFuelStopVisit(
    val stop: NavigationFuelStop,
    val arrivedAtEpochMillis: Long,
    val plannedCompletionAtEpochMillis: Long,
    val remainingDwellSeconds: Double,
    val completionMode: NavigationFuelStopCompletionMode =
        NavigationFuelStopCompletionMode.USER_CONFIRMATION,
) {
    init {
        require(arrivedAtEpochMillis >= 0L)
        require(plannedCompletionAtEpochMillis >= arrivedAtEpochMillis)
        require(remainingDwellSeconds.isFinite() && remainingDwellSeconds >= 0.0)
    }

    val plannedDurationElapsed: Boolean
        get() = remainingDwellSeconds <= 0.0
}

fun RoutePreview.toNavigationRoute(
    gasolineFallback: GasolineFallback? = null,
): NavigationRoute = buildNavigationRoute(
    route = this,
    sourceLegs = listOf(this),
    stops = emptyList(),
    rangeLegs = emptyList(),
    gasolineFallback = gasolineFallback,
)

fun RouteWithCngStop.toNavigationRoute(): NavigationRoute = buildNavigationRoute(
    route = asRoutePreview(),
    sourceLegs = legs.map { it.route },
    stops = listOf(selectedStop),
    rangeLegs = emptyList(),
)

fun RouteWithCngItinerary.toNavigationRoute(
    maximumDetourMinutes: Double? = null,
    excludedMimitStationIds: Set<String> = emptySet(),
): NavigationRoute = buildNavigationRoute(
    route = asRoutePreview(),
    sourceLegs = legs.map { it.route },
    stops = selectedStops,
    rangeLegs = legs.map {
        NavigationRangeLeg(
            availableRangeAtDepartureKm = it.availableRangeAtDepartureKm,
            estimatedRemainingRangeAtArrivalKm = it.estimatedRemainingRangeAtArrivalKm,
            reserveMarginAtArrivalKm = it.reserveMarginAtArrivalKm,
        )
    },
    maximumDetourMinutes = maximumDetourMinutes,
    excludedMimitStationIds = excludedMimitStationIds,
)

fun RouteWithIntermediateStop.toNavigationRoute(): NavigationRoute = buildNavigationRoute(
    route = asRoutePreview(),
    sourceLegs = legs,
    stops = emptyList(),
    intermediateStops = listOf(
        NavigationIntermediateStop(sequence = 1, location = stop),
    ),
    rangeLegs = emptyList(),
)

fun RouteWithIntermediateStops.toNavigationRoute(): NavigationRoute = buildNavigationRoute(
    route = asRoutePreview(),
    sourceLegs = legs,
    stops = emptyList(),
    intermediateStops = stops.mapIndexed { index, stop ->
        NavigationIntermediateStop(sequence = index + 1, location = stop)
    },
    rangeLegs = emptyList(),
)

fun RouteWithIntermediateStops.toNavigationRoute(
    orderedStops: List<NavigationOrderedStop>,
): NavigationRoute {
    require(orderedStops.size == stops.size) {
        "ordered stop metadata must match the routed waypoints"
    }
    val fuelStops = orderedStops.mapNotNull(NavigationOrderedStop::cngStop)
    val totalDwellSeconds = fuelStops.sumOf(SelectedCngStop::dwellTimeSeconds)
    val adjustedTiming = navigation.copy(
        refuelingStopCount = fuelStops.size,
        dwellSecondsPerRefuelingStop = fuelStops.firstOrNull()?.dwellTimeSeconds ?: 0,
        totalRefuelingDwellSeconds = totalDwellSeconds.toDouble(),
        totalTripDurationSeconds = navigation.drivingDurationSeconds + totalDwellSeconds,
        tripArrivalAt = navigation.drivingArrivalAt?.plusSeconds(totalDwellSeconds.toLong()),
    )
    val route = asRoutePreview().copy(navigation = adjustedTiming)
    val fuelStopSequences = orderedStops.mapIndexedNotNull { index, stop ->
        if (stop.cngStop == null) null else index + 1
    }
    val navigationRoute = buildNavigationRoute(
        route = route,
        sourceLegs = legs,
        stops = fuelStops,
        intermediateStops = orderedStops.mapIndexedNotNull { index, stop ->
            if (stop.cngStop == null) {
                NavigationIntermediateStop(
                    sequence = index + 1,
                    location = stops[index],
                    mapLabel = stop.label,
                )
            } else {
                null
            }
        },
        rangeLegs = emptyList(),
    )
    return navigationRoute.copy(
        fuelStops = navigationRoute.fuelStops.mapIndexed { index, stop ->
            stop.copy(sequence = fuelStopSequences[index])
        },
    )
}

private fun buildNavigationRoute(
    route: RoutePreview,
    sourceLegs: List<RoutePreview>,
    stops: List<SelectedCngStop>,
    intermediateStops: List<NavigationIntermediateStop> = emptyList(),
    rangeLegs: List<NavigationRangeLeg>,
    maximumDetourMinutes: Double? = null,
    excludedMimitStationIds: Set<String> = emptySet(),
    gasolineFallback: GasolineFallback? = null,
): NavigationRoute {
    require(sourceLegs.isNotEmpty()) { "navigation route needs at least one leg" }
    val navigationLegs = mutableListOf<NavigationLeg>()
    val joinedGeometry = mutableListOf<Coordinate>()
    var shapeOffset = 0
    sourceLegs.forEachIndexed { index, leg ->
        require(leg.geometry.size >= 2) { "navigation route leg needs route geometry" }
        val adjustedManeuvers = leg.maneuvers.map { maneuver ->
            maneuver.copy(
                beginShapeIndex = maneuver.beginShapeIndex + shapeOffset,
                endShapeIndex = maneuver.endShapeIndex + shapeOffset,
            )
        }
        val adjustedSpeedLimits = leg.speedLimits.map { speedLimit ->
            speedLimit.copy(
                beginShapeIndex = speedLimit.beginShapeIndex + shapeOffset,
                endShapeIndex = speedLimit.endShapeIndex + shapeOffset,
            )
        }
        val range = rangeLegs.getOrNull(index)
        navigationLegs += NavigationLeg(
            sequence = index + 1,
            origin = leg.origin,
            destination = leg.destination,
            distanceMeters = leg.distanceMeters,
            durationSeconds = leg.durationSeconds,
            geometry = leg.geometry,
            maneuvers = adjustedManeuvers,
            shapeIndexOffset = shapeOffset,
            availableRangeAtDepartureKm = range?.availableRangeAtDepartureKm,
            estimatedRemainingRangeAtArrivalKm = range?.estimatedRemainingRangeAtArrivalKm,
            reserveMarginAtArrivalKm = range?.reserveMarginAtArrivalKm,
            speedLimits = adjustedSpeedLimits,
            speedLimitSource = leg.speedLimitSource,
        )
        if (index == 0) joinedGeometry += leg.geometry else joinedGeometry += leg.geometry.drop(1)
        shapeOffset += leg.geometry.size - 1
    }
    return NavigationRoute(
        routeId = route.navigation.routeId,
        origin = route.origin,
        destination = route.destination,
        totalDistanceMeters = route.distanceMeters,
        drivingDurationSeconds = route.navigation.drivingDurationSeconds,
        totalTripDurationSeconds = route.navigation.totalTripDurationSeconds,
        geometry = joinedGeometry,
        legs = navigationLegs,
        maneuvers = navigationLegs.flatMap(NavigationLeg::maneuvers),
        fuelStops = stops.mapIndexed { index, stop -> stop.toNavigationFuelStop(index + 1) },
        intermediateStops = intermediateStops,
        fuelPlan = rangeLegs.firstOrNull()?.let { first ->
            NavigationFuelPlan(
                effectiveCngRangeKm = rangeLegs.drop(1)
                    .maxOfOrNull(NavigationRangeLeg::availableRangeAtDepartureKm)
                    ?: first.availableRangeAtDepartureKm,
                initialRemainingCngRangeKm = first.availableRangeAtDepartureKm,
                reserveCngRangeKm = first.estimatedRemainingRangeAtArrivalKm -
                    first.reserveMarginAtArrivalKm,
                maximumDetourMinutes = maximumDetourMinutes,
                excludedMimitStationIds = excludedMimitStationIds,
            )
        },
        timing = route.navigation,
        provider = route.provider,
        gasolineFallback = gasolineFallback,
        speedLimits = navigationLegs.flatMap(NavigationLeg::speedLimits),
        speedLimitSource = sourceLegs.mapNotNull(RoutePreview::speedLimitSource)
            .firstOrNull(),
        allowsHighways = route.allowsHighways,
        travelMode = route.travelMode,
        objective = route.objective,
    )
}

private fun SelectedCngStop.toNavigationFuelStop(sequence: Int): NavigationFuelStop =
    NavigationFuelStop(
        sequence = sequence,
        mimitStationId = mimitStationId,
        name = name,
        municipality = municipality,
        province = province,
        location = location,
        expectedArrivalAt = expectedArrivalAt,
        dwellTimeSeconds = dwellTimeSeconds,
        opening = opening,
        phone = phone,
        brand = brand,
        operator = operator,
        price = price,
        fuelType = fuelType,
        chosenByDriver = chosenByDriver,
    )

private data class NavigationRangeLeg(
    val availableRangeAtDepartureKm: Double,
    val estimatedRemainingRangeAtArrivalKm: Double,
    val reserveMarginAtArrivalKm: Double,
)
