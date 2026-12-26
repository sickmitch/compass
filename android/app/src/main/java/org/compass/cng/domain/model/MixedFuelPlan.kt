package org.compass.cng.domain.model

import java.time.OffsetDateTime
import kotlin.math.abs
import org.compass.cng.domain.fuel.FuelType

/** The liquid tank of a CNG or LPG vehicle, as the driver describes it for one trip. */
data class ReserveFuelRequest(
    val fuelType: FuelType,
    val estimatedRemainingRangeKm: Double,
    val reserveRangeKm: Double,
    /** Null when unknown: then no stop for this fuel can be proposed. */
    val fullRangeKm: Double?,
    /** Zero-based intermediate stops where the driver already fills this tank. */
    val refuelStopIndexes: Set<Int> = emptySet(),
) {
    init {
        require(!fuelType.isGas) { "the reserve fuel must be gasoline or diesel" }
        require(estimatedRemainingRangeKm in 0.0..2_000.0) { "reserve fuel range is out of bounds" }
        require(reserveRangeKm >= 0) { "reserve fuel margin must not be negative" }
        require(fullRangeKm == null || (reserveRangeKm < fullRangeKm && estimatedRemainingRangeKm <= fullRangeKm)) {
            "reserve fuel ranges exceed the full tank"
        }
        require(fullRangeKm != null || refuelStopIndexes.isEmpty()) {
            "a reserve fuel stop needs the full tank range"
        }
    }
}

/** Travel since the previous proposed stop. Ranges include each tank's reserve. */
data class MixedFuelLeg(
    val distanceMeters: Double,
    val durationSeconds: Double,
    val reserveFuelDistanceMeters: Double,
    val primaryRangeAtDepartureKm: Double,
    val primaryRangeAtArrivalKm: Double,
    val reserveFuelRangeAtDepartureKm: Double,
    val reserveFuelRangeAtArrivalKm: Double,
) {
    init {
        require(
            listOf(
                distanceMeters, durationSeconds, reserveFuelDistanceMeters, primaryRangeAtDepartureKm,
                primaryRangeAtArrivalKm, reserveFuelRangeAtDepartureKm, reserveFuelRangeAtArrivalKm,
            ).all { it.isFinite() && it >= 0 },
        ) { "mixed-fuel leg values must not be negative" }
    }
}

data class MixedFuelStop(
    val sequence: Int,
    /** Always states its own fuel, arrival time, opening and price. */
    val station: SelectedCngStop,
    val leg: MixedFuelLeg,
    /** Zero-based mandatory user-route leg that holds this stop. */
    val insertionLegIndex: Int,
) {
    val fuelType: FuelType get() = requireNotNull(station.fuelType)

    init {
        require(insertionLegIndex >= 0) { "mixed-fuel insertion leg must not be negative" }
        requireNotNull(station.fuelType) { "a mixed-fuel stop must state its fuel" }
    }
}

/** A proposal that burns the gas first and then the reserve fuel. The driver accepts or refuses it. */
data class MixedFuelPlan(
    val reserveFuel: ReserveFuelRequest,
    val stops: List<MixedFuelStop>,
    val destinationLeg: MixedFuelLeg,
    val destinationEta: OffsetDateTime,
    val reserveFuelDistanceMeters: Double,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
    val totalTripDurationSeconds: Double,
) {
    init {
        require(stops.size <= 32) { "a mixed-fuel plan contains too many stops" }
        require(stops.map(MixedFuelStop::sequence) == (1..stops.size).toList()) {
            "mixed-fuel stop sequence must be contiguous"
        }
        require(stops.zipWithNext().all { (current, next) -> current.insertionLegIndex <= next.insertionLegIndex }) {
            "mixed-fuel stops must follow mandatory route legs"
        }
        require(stops.all { it.fuelType.isGas || it.fuelType == reserveFuel.fuelType }) {
            "mixed-fuel stops must sell a fuel of this vehicle"
        }
        val legs = stops.map(MixedFuelStop::leg) + destinationLeg
        require(abs(legs.sumOf(MixedFuelLeg::distanceMeters) - totalDistanceMeters) <= SUM_TOLERANCE) {
            "mixed-fuel distance does not reconcile with its legs"
        }
        require(abs(legs.sumOf(MixedFuelLeg::durationSeconds) - totalDurationSeconds) <= SUM_TOLERANCE) {
            "mixed-fuel duration does not reconcile with its legs"
        }
    }

    private companion object {
        const val SUM_TOLERANCE = 2.0
    }
}

/** A fuel stop chosen by the planner and the user-route leg where it belongs. */
data class PlannedFuelStop(val insertionLegIndex: Int, val stop: SelectedCngStop)

/** Stops of either kind of plan, each with its own fuel. */
fun PredictiveCngSuggestion.plannedFuelStops(primaryFuel: FuelType): List<PlannedFuelStop> =
    mixedFuelPlan?.stops?.map { PlannedFuelStop(it.insertionLegIndex, it.station) }
        ?: itinerary?.stops.orEmpty().map { planned ->
            PlannedFuelStop(
                planned.insertionLegIndex,
                planned.station.copy(
                    expectedArrivalAt = planned.arrivalAt,
                    dwellTimeSeconds = planned.dwellTimeSeconds,
                    fuelType = primaryFuel,
                ).withNavigationDetailsFrom(planned),
            )
        }

/** Puts the planned stops between the stops the user asked for, which keep their order. */
fun <T> List<T>.mergePlannedFuelStops(
    planned: List<PlannedFuelStop>,
    create: (SelectedCngStop) -> T,
): List<T> {
    require(planned.all { it.insertionLegIndex in 0..size }) { "invalid planned insertion leg" }
    val byLeg = planned.groupBy(PlannedFuelStop::insertionLegIndex)
    return buildList {
        for (leg in 0..this@mergePlannedFuelStops.size) {
            byLeg[leg].orEmpty().forEach { add(create(it.stop)) }
            this@mergePlannedFuelStops.getOrNull(leg)?.let { add(it) }
        }
    }
}
