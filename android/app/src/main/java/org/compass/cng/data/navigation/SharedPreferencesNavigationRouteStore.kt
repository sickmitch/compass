package org.compass.cng.data.navigation

import org.compass.cng.domain.fuel.FuelType
import android.content.Context
import java.time.OffsetDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.GasolineFallback
import org.compass.cng.domain.model.Maneuver
import org.compass.cng.domain.model.ManeuverSign
import org.compass.cng.domain.model.ManeuverSignElement
import org.compass.cng.domain.model.NavigationTiming
import org.compass.cng.domain.model.OpeningAtEta
import org.compass.cng.domain.model.OpeningState
import org.compass.cng.domain.model.OpeningValidation
import org.compass.cng.domain.model.PriceFreshness
import org.compass.cng.domain.model.RouteSpeedLimit
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.navigation.CachedNavigationRoute
import org.compass.cng.navigation.NavigationFuelPlan
import org.compass.cng.navigation.NavigationFuelStop
import org.compass.cng.navigation.NavigationFuelStopCompletionMode
import org.compass.cng.navigation.NavigationFuelStopVisit
import org.compass.cng.navigation.NavigationIntermediateStop
import org.compass.cng.navigation.NavigationIntermediateStopVisit
import org.compass.cng.navigation.NavigationLeg
import org.compass.cng.navigation.NavigationLocationMode
import org.compass.cng.navigation.NavigationPosition
import org.compass.cng.navigation.NavigationProgressSnapshot
import org.compass.cng.navigation.NavigationReserveTank
import org.compass.cng.domain.favorite.MAX_PROVIDER_COORDINATE_AGE_MILLIS
import org.compass.cng.navigation.NavigationRoute
import org.compass.cng.navigation.NavigationRouteStore

class SharedPreferencesNavigationRouteStore internal constructor(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val codec: NavigationRouteDocumentCodec = NavigationRouteDocumentCodec(),
) : NavigationRouteStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    /** A route may contain Google coordinates, so it is deleted when those would expire. */
    override fun load(): CachedNavigationRoute? {
        val cached = codec.decode(preferences.getString(ROUTE_KEY, null)) ?: return null
        if (clock() - cached.cachedAtEpochMillis < MAX_PROVIDER_COORDINATE_AGE_MILLIS) return cached
        clear()
        return null
    }

    override fun save(
        route: NavigationRoute,
        navigationWasActive: Boolean,
        progress: NavigationProgressSnapshot?,
    ) {
        preferences.edit().putString(
            ROUTE_KEY,
            codec.encode(
                CachedNavigationRoute(
                    route = route,
                    cachedAtEpochMillis = clock(),
                    navigationWasActive = navigationWasActive,
                    progress = progress,
                ),
            ),
        ).apply()
    }

    override fun clear() {
        preferences.edit().remove(ROUTE_KEY).apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "compass_navigation_cache"
        const val ROUTE_KEY = "active_route_v1"
    }
}

internal class NavigationRouteDocumentCodec(
    // Older cache documents can carry retired metadata; version and domain invariants
    // still validate the geometry, timings and saved progress that we restore.
    private val json: Json = Json { ignoreUnknownKeys = true; explicitNulls = true },
) {
    fun encode(value: CachedNavigationRoute): String = json.encodeToString(
        StoredNavigationRouteDocument.fromDomain(value),
    )

    fun decode(value: String?): CachedNavigationRoute? {
        if (value.isNullOrBlank()) return null
        return try {
            json.decodeFromString<StoredNavigationRouteDocument>(value).toDomain()
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.time.DateTimeException) {
            null
        }
    }
}

@Serializable
private data class StoredNavigationRouteDocument(
    val schemaVersion: Int = 4,
    val cachedAtEpochMillis: Long,
    val navigationWasActive: Boolean,
    val route: StoredNavigationRoute,
    val progress: StoredNavigationProgress? = null,
) {
    init {
        require(schemaVersion in 1..4) { "unsupported navigation cache schema" }
        require(cachedAtEpochMillis >= 0) { "invalid navigation cache timestamp" }
    }

    fun toDomain(): CachedNavigationRoute {
        val domainRoute = route.toDomain()
        return CachedNavigationRoute(
            route = domainRoute,
            cachedAtEpochMillis = cachedAtEpochMillis,
            navigationWasActive = navigationWasActive,
            progress = progress?.toDomain(domainRoute),
        )
    }

    companion object {
        fun fromDomain(value: CachedNavigationRoute) = StoredNavigationRouteDocument(
            cachedAtEpochMillis = value.cachedAtEpochMillis,
            navigationWasActive = value.navigationWasActive,
            route = StoredNavigationRoute.fromDomain(value.route),
            progress = value.progress?.let(StoredNavigationProgress::fromDomain),
        )
    }
}

@Serializable
private data class StoredNavigationPosition(
    val coordinate: StoredCoordinate,
    val routeSegmentIndex: Int,
    val speedMetersPerSecond: Double,
    val bearingDegrees: Double,
    val horizontalAccuracyMeters: Double,
    val timestampEpochMillis: Long,
) {
    fun toDomain() = NavigationPosition(
        coordinate.toDomain(), routeSegmentIndex, speedMetersPerSecond, bearingDegrees,
        horizontalAccuracyMeters, timestampEpochMillis,
    )

    companion object {
        fun fromDomain(value: NavigationPosition) = StoredNavigationPosition(
            StoredCoordinate.fromDomain(value.coordinate), value.routeSegmentIndex,
            value.speedMetersPerSecond, value.bearingDegrees, value.horizontalAccuracyMeters,
            value.timestampEpochMillis,
        )
    }
}

@Serializable
private data class StoredFuelStopVisit(
    val stopSequence: Int,
    val arrivedAtEpochMillis: Long,
    val plannedCompletionAtEpochMillis: Long,
    val remainingDwellSeconds: Double,
    val completionMode: String,
) {
    fun toDomain(route: NavigationRoute): NavigationFuelStopVisit? {
        val stop = route.fuelStops.firstOrNull { it.sequence == stopSequence } ?: return null
        return NavigationFuelStopVisit(
            stop, arrivedAtEpochMillis, plannedCompletionAtEpochMillis, remainingDwellSeconds,
            NavigationFuelStopCompletionMode.valueOf(completionMode),
        )
    }

    companion object {
        fun fromDomain(value: NavigationFuelStopVisit) = StoredFuelStopVisit(
            value.stop.sequence, value.arrivedAtEpochMillis, value.plannedCompletionAtEpochMillis,
            value.remainingDwellSeconds, value.completionMode.name,
        )
    }
}

@Serializable
private data class StoredIntermediateStopVisit(
    val stopSequence: Int,
    val arrivedAtEpochMillis: Long,
) {
    fun toDomain(route: NavigationRoute): NavigationIntermediateStopVisit? =
        route.intermediateStops.firstOrNull { it.sequence == stopSequence }?.let {
            NavigationIntermediateStopVisit(it, arrivedAtEpochMillis)
        }

    companion object {
        fun fromDomain(value: NavigationIntermediateStopVisit) = StoredIntermediateStopVisit(
            value.stop.sequence,
            value.arrivedAtEpochMillis,
        )
    }
}

@Serializable
private data class StoredNavigationProgress(
    val savedAtEpochMillis: Long,
    val navigationPosition: StoredNavigationPosition?,
    val routeProgressFraction: Double,
    val distanceRemainingMeters: Double?,
    val drivingDurationRemainingSeconds: Double?,
    val totalDurationRemainingSeconds: Double?,
    val estimatedArrivalAtEpochMillis: Long?,
    val currentRoadName: String?,
    val currentManeuverIndex: Int?,
    val nextManeuverIndex: Int?,
    val distanceToNextManeuverMeters: Double?,
    val completedFuelStopSequences: Set<Int>,
    val activeFuelStopVisit: StoredFuelStopVisit?,
    val lastCompletedFuelStopSequence: Int?,
    val lastSpokenInstruction: String?,
    val voiceGuidanceEnabled: Boolean,
    val lastSuccessfulRouteRefreshEpochMillis: Long?,
    val locationMode: String = "DEVICE",
    val completedIntermediateStopSequences: Set<Int> = emptySet(),
    val activeIntermediateStopVisit: StoredIntermediateStopVisit? = null,
    val lastCompletedIntermediateStopSequence: Int? = null,
    val journeyProgressOffset: Double = 0.0,
    val journeyProgressFraction: Double = routeProgressFraction,
    val journeyCompletedDrivingSeconds: Double = 0.0,
) {
    fun toDomain(route: NavigationRoute) = NavigationProgressSnapshot(
        savedAtEpochMillis = savedAtEpochMillis,
        navigationPosition = navigationPosition?.toDomain(),
        routeProgressFraction = routeProgressFraction,
        journeyProgressOffset = journeyProgressOffset,
        journeyProgressFraction = journeyProgressFraction,
        journeyCompletedDrivingSeconds = journeyCompletedDrivingSeconds,
        distanceRemainingMeters = distanceRemainingMeters,
        drivingDurationRemainingSeconds = drivingDurationRemainingSeconds,
        totalDurationRemainingSeconds = totalDurationRemainingSeconds,
        estimatedArrivalAtEpochMillis = estimatedArrivalAtEpochMillis,
        currentRoadName = currentRoadName,
        currentManeuverIndex = currentManeuverIndex,
        nextManeuverIndex = nextManeuverIndex,
        distanceToNextManeuverMeters = distanceToNextManeuverMeters,
        completedFuelStopSequences = completedFuelStopSequences,
        activeFuelStopVisit = activeFuelStopVisit?.toDomain(route),
        lastCompletedFuelStopSequence = lastCompletedFuelStopSequence,
        lastSpokenInstruction = lastSpokenInstruction,
        voiceGuidanceEnabled = voiceGuidanceEnabled,
        lastSuccessfulRouteRefreshEpochMillis = lastSuccessfulRouteRefreshEpochMillis,
        locationMode = NavigationLocationMode.valueOf(locationMode),
        completedIntermediateStopSequences = completedIntermediateStopSequences,
        activeIntermediateStopVisit = activeIntermediateStopVisit?.toDomain(route),
        lastCompletedIntermediateStopSequence = lastCompletedIntermediateStopSequence,
    )

    companion object {
        fun fromDomain(value: NavigationProgressSnapshot) = StoredNavigationProgress(
            value.savedAtEpochMillis,
            value.navigationPosition?.let(StoredNavigationPosition::fromDomain),
            value.routeProgressFraction,
            value.distanceRemainingMeters,
            value.drivingDurationRemainingSeconds,
            value.totalDurationRemainingSeconds,
            value.estimatedArrivalAtEpochMillis,
            value.currentRoadName,
            value.currentManeuverIndex,
            value.nextManeuverIndex,
            value.distanceToNextManeuverMeters,
            value.completedFuelStopSequences,
            value.activeFuelStopVisit?.let(StoredFuelStopVisit::fromDomain),
            value.lastCompletedFuelStopSequence,
            value.lastSpokenInstruction,
            value.voiceGuidanceEnabled,
            value.lastSuccessfulRouteRefreshEpochMillis,
            value.locationMode.name,
            value.completedIntermediateStopSequences,
            value.activeIntermediateStopVisit?.let(StoredIntermediateStopVisit::fromDomain),
            value.lastCompletedIntermediateStopSequence,
            value.journeyProgressOffset,
            value.journeyProgressFraction,
            value.journeyCompletedDrivingSeconds,
        )
    }
}

@Serializable
private data class StoredCoordinate(val latitude: Double, val longitude: Double) {
    fun toDomain() = Coordinate(latitude, longitude)

    companion object {
        fun fromDomain(value: Coordinate) = StoredCoordinate(value.latitude, value.longitude)
    }
}

@Serializable
private data class StoredManeuver(
    val type: Int,
    val instruction: String,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val beginShapeIndex: Int,
    val endShapeIndex: Int,
    val streetNames: List<String>,
    val verbalTransitionAlertInstruction: String?,
    val verbalPreTransitionInstruction: String?,
    val verbalPostTransitionInstruction: String?,
    val bearingBefore: Int?,
    val bearingAfter: Int?,
    val travelMode: String?,
    val travelType: String?,
    val sign: StoredManeuverSign? = null,
    val roundaboutExitCount: Int? = null,
) {
    fun toDomain() = Maneuver(
        type = type,
        instruction = instruction,
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        beginShapeIndex = beginShapeIndex,
        endShapeIndex = endShapeIndex,
        streetNames = streetNames,
        verbalTransitionAlertInstruction = verbalTransitionAlertInstruction,
        verbalPreTransitionInstruction = verbalPreTransitionInstruction,
        verbalPostTransitionInstruction = verbalPostTransitionInstruction,
        bearingBefore = bearingBefore,
        bearingAfter = bearingAfter,
        travelMode = travelMode,
        travelType = travelType,
        sign = sign?.toDomain(),
        roundaboutExitCount = roundaboutExitCount,
    )

    companion object {
        fun fromDomain(value: Maneuver) = StoredManeuver(
            value.type, value.instruction, value.distanceMeters, value.durationSeconds,
            value.beginShapeIndex, value.endShapeIndex, value.streetNames,
            value.verbalTransitionAlertInstruction, value.verbalPreTransitionInstruction,
            value.verbalPostTransitionInstruction, value.bearingBefore, value.bearingAfter,
            value.travelMode, value.travelType, value.sign?.let(StoredManeuverSign::fromDomain),
            value.roundaboutExitCount,
        )
    }
}

@Serializable
private data class StoredManeuverSignElement(
    val text: String,
    val consecutiveCount: Int? = null,
) {
    fun toDomain() = ManeuverSignElement(text, consecutiveCount)

    companion object {
        fun fromDomain(value: ManeuverSignElement) = StoredManeuverSignElement(
            value.text,
            value.consecutiveCount,
        )
    }
}

@Serializable
private data class StoredManeuverSign(
    val exitNumberElements: List<StoredManeuverSignElement> = emptyList(),
    val exitBranchElements: List<StoredManeuverSignElement> = emptyList(),
    val exitTowardElements: List<StoredManeuverSignElement> = emptyList(),
    val exitNameElements: List<StoredManeuverSignElement> = emptyList(),
) {
    fun toDomain() = ManeuverSign(
        exitNumberElements.map(StoredManeuverSignElement::toDomain),
        exitBranchElements.map(StoredManeuverSignElement::toDomain),
        exitTowardElements.map(StoredManeuverSignElement::toDomain),
        exitNameElements.map(StoredManeuverSignElement::toDomain),
    )

    companion object {
        fun fromDomain(value: ManeuverSign) = StoredManeuverSign(
            value.exitNumberElements.map(StoredManeuverSignElement::fromDomain),
            value.exitBranchElements.map(StoredManeuverSignElement::fromDomain),
            value.exitTowardElements.map(StoredManeuverSignElement::fromDomain),
            value.exitNameElements.map(StoredManeuverSignElement::fromDomain),
        )
    }
}

@Serializable
private data class StoredNavigationTiming(
    val routeId: String,
    val drivingDurationSeconds: Double,
    val remainingDrivingDurationSeconds: Double,
    val refuelingStopCount: Int,
    val dwellSecondsPerRefuelingStop: Int,
    val totalRefuelingDwellSeconds: Double,
    val totalTripDurationSeconds: Double,
    val departureAt: String?,
    val drivingArrivalAt: String?,
    val tripArrivalAt: String?,
) {
    fun toDomain() = NavigationTiming(
        routeId, drivingDurationSeconds, remainingDrivingDurationSeconds, refuelingStopCount,
        dwellSecondsPerRefuelingStop, totalRefuelingDwellSeconds, totalTripDurationSeconds,
        departureAt?.let(OffsetDateTime::parse), drivingArrivalAt?.let(OffsetDateTime::parse),
        tripArrivalAt?.let(OffsetDateTime::parse),
    )

    companion object {
        fun fromDomain(value: NavigationTiming) = StoredNavigationTiming(
            value.routeId, value.drivingDurationSeconds, value.remainingDrivingDurationSeconds,
            value.refuelingStopCount, value.dwellSecondsPerRefuelingStop,
            value.totalRefuelingDwellSeconds, value.totalTripDurationSeconds,
            value.departureAt?.toString(), value.drivingArrivalAt?.toString(),
            value.tripArrivalAt?.toString(),
        )
    }
}

@Serializable
private data class StoredRouteSpeedLimit(
    val beginShapeIndex: Int,
    val endShapeIndex: Int,
    val speedLimitKph: Int,
) {
    fun toDomain() = RouteSpeedLimit(beginShapeIndex, endShapeIndex, speedLimitKph)

    companion object {
        fun fromDomain(value: RouteSpeedLimit) = StoredRouteSpeedLimit(
            value.beginShapeIndex,
            value.endShapeIndex,
            value.speedLimitKph,
        )
    }
}

@Serializable
private data class StoredNavigationLeg(
    val sequence: Int,
    val origin: StoredCoordinate,
    val destination: StoredCoordinate,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val geometry: List<StoredCoordinate>,
    val maneuvers: List<StoredManeuver>,
    val shapeIndexOffset: Int,
    val availableRangeAtDepartureKm: Double?,
    val estimatedRemainingRangeAtArrivalKm: Double?,
    val reserveMarginAtArrivalKm: Double?,
    val speedLimits: List<StoredRouteSpeedLimit> = emptyList(),
    val speedLimitSource: String? = null,
    val reserveFuelRangeAtDepartureKm: Double? = null,
    val reserveFuelRangeAtArrivalKm: Double? = null,
) {
    fun toDomain() = NavigationLeg(
        sequence, origin.toDomain(), destination.toDomain(), distanceMeters, durationSeconds,
        geometry.map(StoredCoordinate::toDomain), maneuvers.map(StoredManeuver::toDomain),
        shapeIndexOffset, availableRangeAtDepartureKm, estimatedRemainingRangeAtArrivalKm,
        reserveMarginAtArrivalKm, reserveFuelRangeAtDepartureKm, reserveFuelRangeAtArrivalKm,
        speedLimits.map(StoredRouteSpeedLimit::toDomain), speedLimitSource,
    )

    companion object {
        fun fromDomain(value: NavigationLeg) = StoredNavigationLeg(
            value.sequence, StoredCoordinate.fromDomain(value.origin),
            StoredCoordinate.fromDomain(value.destination), value.distanceMeters,
            value.durationSeconds, value.geometry.map(StoredCoordinate::fromDomain),
            value.maneuvers.map(StoredManeuver::fromDomain), value.shapeIndexOffset,
            value.availableRangeAtDepartureKm, value.estimatedRemainingRangeAtArrivalKm,
            value.reserveMarginAtArrivalKm,
            value.speedLimits.map(StoredRouteSpeedLimit::fromDomain), value.speedLimitSource,
            value.reserveFuelRangeAtDepartureKm, value.reserveFuelRangeAtArrivalKm,
        )
    }
}

@Serializable
private data class StoredFuelStop(
    val sequence: Int,
    val mimitStationId: String,
    val name: String?,
    val municipality: String?,
    val province: String?,
    val location: StoredCoordinate,
    val expectedArrivalAt: String?,
    val dwellTimeSeconds: Int,
    val opening: StoredOpeningAtEta? = null,
    val phone: String? = null,
    val brand: String? = null,
    val operator: String? = null,
    val price: StoredCngPrice? = null,
    val fuel: FuelType? = null,
    val chosenByDriver: Boolean = false,
) {
    fun toDomain() = NavigationFuelStop(
        sequence, mimitStationId, name, municipality, province, location.toDomain(),
        expectedArrivalAt?.let(OffsetDateTime::parse), dwellTimeSeconds, opening?.toDomain(),
        phone, brand, operator, price?.toDomain(), fuel, chosenByDriver,
    )

    companion object {
        fun fromDomain(value: NavigationFuelStop) = StoredFuelStop(
            value.sequence, value.mimitStationId, value.name, value.municipality, value.province,
            StoredCoordinate.fromDomain(value.location), value.expectedArrivalAt?.toString(),
            value.dwellTimeSeconds, value.opening?.let(StoredOpeningAtEta::fromDomain),
            value.phone, value.brand, value.operator, value.price?.let(StoredCngPrice::fromDomain),
            value.fuelType, value.chosenByDriver,
        )
    }
}

@Serializable
private data class StoredIntermediateStop(
    val sequence: Int,
    val location: StoredCoordinate,
    val mapLabel: String = "Tappa intermedia",
    /** False in routes saved up to 0.44.0, whose label could be a name received from Google. */
    val ownLabel: Boolean = false,
) {
    fun toDomain() = NavigationIntermediateStop(
        sequence, location.toDomain(), if (ownLabel) mapLabel else "Tappa intermedia",
    )

    companion object {
        fun fromDomain(value: NavigationIntermediateStop) = StoredIntermediateStop(
            value.sequence,
            StoredCoordinate.fromDomain(value.location),
            value.mapLabel,
            ownLabel = true,
        )
    }
}

@Serializable
private data class StoredOpeningAtEta(
    val state: String,
    val validation: String,
    val openingHours: String?,
    val source: String?,
    val sourceConfidence: Double?,
    val evaluatedAt: String,
    val timezone: String,
    val nextChangeAt: String?,
    val warnings: List<String>,
) {
    fun toDomain() = OpeningAtEta(
        OpeningState.valueOf(state), OpeningValidation.valueOf(validation), openingHours, source,
        sourceConfidence, OffsetDateTime.parse(evaluatedAt), timezone,
        nextChangeAt?.let(OffsetDateTime::parse), warnings,
    )

    companion object {
        fun fromDomain(value: OpeningAtEta) = StoredOpeningAtEta(
            value.state.name, value.validation.name, value.openingHours, value.source,
            value.sourceConfidence, value.evaluatedAt.toString(), value.timezone,
            value.nextChangeAt?.toString(), value.warnings,
        )
    }
}

@Serializable
private data class StoredCngPrice(
    val unitPrice: Double,
    val currency: String,
    val unit: String,
    val serviceMode: String,
    val observedAt: String,
    val ingestedAt: String,
    val sourceName: String,
    val ageSeconds: Double?,
    val freshness: String,
) {
    fun toDomain() = CngPrice(
        unitPrice, currency, unit, serviceMode, OffsetDateTime.parse(observedAt),
        OffsetDateTime.parse(ingestedAt), sourceName, ageSeconds,
        PriceFreshness.valueOf(freshness),
    )

    companion object {
        fun fromDomain(value: CngPrice) = StoredCngPrice(
            value.unitPrice, value.currency, value.unit, value.serviceMode,
            value.observedAt.toString(), value.ingestedAt.toString(), value.sourceName,
            value.ageSeconds, value.freshness.name,
        )
    }
}

@Serializable
private data class StoredFuelPlan(
    val effectiveCngRangeKm: Double,
    val initialRemainingCngRangeKm: Double,
    val reserveCngRangeKm: Double,
    val maximumDetourMinutes: Double?,
    val excludedMimitStationIds: Set<String>,
    val reserveTank: StoredReserveTank? = null,
) {
    fun toDomain() = NavigationFuelPlan(
        effectiveCngRangeKm, initialRemainingCngRangeKm, reserveCngRangeKm,
        maximumDetourMinutes, excludedMimitStationIds,
        reserveTank?.run {
            NavigationReserveTank(fuel, initialRemainingRangeKm, reserveRangeKm, fullRangeKm)
        },
    )

    companion object {
        fun fromDomain(value: NavigationFuelPlan) = StoredFuelPlan(
            value.effectiveCngRangeKm, value.initialRemainingCngRangeKm,
            value.reserveCngRangeKm, value.maximumDetourMinutes, value.excludedMimitStationIds,
            value.reserveTank?.run {
                StoredReserveTank(fuelType, initialRemainingRangeKm, reserveRangeKm, fullRangeKm)
            },
        )
    }
}

@Serializable
private data class StoredReserveTank(
    val fuel: FuelType,
    val initialRemainingRangeKm: Double,
    val reserveRangeKm: Double,
    val fullRangeKm: Double? = null,
)

@Serializable
private data class StoredGasolineFallback(
    val estimatedRemainingGasolineRangeKm: Double,
    val reserveGasolineRangeKm: Double,
    val usableGasolineRangeKm: Double,
    val cngRangeUsedBeforeSwitchKm: Double,
    val requiredGasolineRangeKm: Double,
    val gasolineMarginAtDestinationKm: Double,
    val strategy: String,
) {
    fun toDomain() = GasolineFallback(
        estimatedRemainingGasolineRangeKm, reserveGasolineRangeKm, usableGasolineRangeKm,
        cngRangeUsedBeforeSwitchKm, requiredGasolineRangeKm, gasolineMarginAtDestinationKm,
        strategy,
    )

    companion object {
        fun fromDomain(value: GasolineFallback) = StoredGasolineFallback(
            value.estimatedRemainingGasolineRangeKm, value.reserveGasolineRangeKm,
            value.usableGasolineRangeKm, value.cngRangeUsedBeforeSwitchKm,
            value.requiredGasolineRangeKm, value.gasolineMarginAtDestinationKm, value.strategy,
        )
    }
}

@Serializable
private data class StoredNavigationRoute(
    val routeId: String,
    val origin: StoredCoordinate,
    val destination: StoredCoordinate,
    val totalDistanceMeters: Double,
    val drivingDurationSeconds: Double,
    val totalTripDurationSeconds: Double,
    val geometry: List<StoredCoordinate>,
    val legs: List<StoredNavigationLeg>,
    val maneuvers: List<StoredManeuver>,
    val fuelStops: List<StoredFuelStop>,
    val intermediateStops: List<StoredIntermediateStop> = emptyList(),
    val fuelPlan: StoredFuelPlan?,
    val timing: StoredNavigationTiming,
    val provider: String,
    val gasolineFallback: StoredGasolineFallback?,
    val speedLimits: List<StoredRouteSpeedLimit> = emptyList(),
    val speedLimitSource: String? = null,
    val allowsHighways: Boolean = true,
    val travelMode: String = RouteTravelMode.DRIVING.name,
    val fuel: FuelType = FuelType.CNG,
    val objective: String = RouteObjective.TIME.name,
) {
    fun toDomain() = NavigationRoute(
        routeId = routeId,
        origin = origin.toDomain(),
        destination = destination.toDomain(),
        totalDistanceMeters = totalDistanceMeters,
        drivingDurationSeconds = drivingDurationSeconds,
        totalTripDurationSeconds = totalTripDurationSeconds,
        geometry = geometry.map(StoredCoordinate::toDomain),
        legs = legs.map(StoredNavigationLeg::toDomain),
        maneuvers = maneuvers.map(StoredManeuver::toDomain),
        fuelStops = fuelStops.map(StoredFuelStop::toDomain),
        intermediateStops = intermediateStops.map(StoredIntermediateStop::toDomain),
        fuelPlan = fuelPlan?.toDomain(),
        timing = timing.toDomain(),
        provider = provider,
        gasolineFallback = gasolineFallback?.toDomain(),
        speedLimits = speedLimits.map(StoredRouteSpeedLimit::toDomain),
        speedLimitSource = speedLimitSource,
        allowsHighways = allowsHighways,
        fuelType = fuel,
        travelMode = RouteTravelMode.entries.firstOrNull { it.name == travelMode }
            ?: RouteTravelMode.DRIVING,
        objective = RouteObjective.entries.firstOrNull { it.name == objective } ?: RouteObjective.TIME,
    )

    companion object {
        fun fromDomain(value: NavigationRoute) = StoredNavigationRoute(
            value.routeId, StoredCoordinate.fromDomain(value.origin),
            StoredCoordinate.fromDomain(value.destination), value.totalDistanceMeters,
            value.drivingDurationSeconds, value.totalTripDurationSeconds,
            value.geometry.map(StoredCoordinate::fromDomain),
            value.legs.map(StoredNavigationLeg::fromDomain),
            value.maneuvers.map(StoredManeuver::fromDomain),
            value.fuelStops.map(StoredFuelStop::fromDomain),
            value.intermediateStops.map(StoredIntermediateStop::fromDomain),
            value.fuelPlan?.let(StoredFuelPlan::fromDomain),
            StoredNavigationTiming.fromDomain(value.timing), value.provider,
            value.gasolineFallback?.let(StoredGasolineFallback::fromDomain),
            value.speedLimits.map(StoredRouteSpeedLimit::fromDomain), value.speedLimitSource,
            value.allowsHighways,
            value.travelMode.name,
            value.fuelType,
            value.objective.name,
        )
    }
}
