package org.compass.cng.navigation

import org.compass.cng.domain.fuel.FuelType

/** The liquid tank used after the gas. Its range is a driver estimate, like the gas range. */
data class NavigationReserveTank(
    val fuelType: FuelType,
    val initialRemainingRangeKm: Double,
    val reserveRangeKm: Double,
    /** Null when unknown: a stop for this fuel then adds no range. */
    val fullRangeKm: Double?,
)

/**
 * Computes both tanks on every leg: gas first, then the reserve fuel, each down to its own reserve.
 * A stop fills only the tank of the fuel it sells. Returns null when a leg would use a reserve.
 */
fun NavigationRoute.withFuelTanks(plan: NavigationFuelPlan): NavigationRoute? {
    val tank = requireNotNull(plan.reserveTank) { "the two-tank check needs a reserve tank" }
    var gas = plan.initialRemainingCngRangeKm
    var liquid = tank.initialRemainingRangeKm
    val checkedLegs = legs.mapIndexed { index, leg ->
        val afterLeg = burn(gas, liquid, leg.distanceMeters / 1_000, plan)
        if (afterLeg.reserveUsed) return null
        val checked = leg.copy(
            availableRangeAtDepartureKm = gas,
            estimatedRemainingRangeAtArrivalKm = afterLeg.gasKm,
            reserveMarginAtArrivalKm = afterLeg.gasKm - plan.reserveCngRangeKm,
            reserveFuelRangeAtDepartureKm = liquid,
            reserveFuelRangeAtArrivalKm = afterLeg.liquidKm,
        )
        gas = afterLeg.gasKm
        liquid = afterLeg.liquidKm
        // Stop sequences count every stop of the trip, so stop N closes leg N.
        when (fuelStops.firstOrNull { it.sequence == index + 1 }?.let(::fuelOf)) {
            fuelType -> gas = plan.effectiveCngRangeKm
            tank.fuelType -> liquid = tank.fullRangeKm ?: liquid
            else -> Unit
        }
        checked
    }
    return copy(legs = checkedLegs, fuelPlan = plan)
}

/** The plan with both tanks at the current position, counting only completed fuel stops as filled. */
internal fun NavigationState.fuelTanksAtProgress(plan: NavigationFuelPlan): NavigationFuelPlan {
    val route = requireNotNull(route)
    val tank = requireNotNull(plan.reserveTank)
    val drivenMeters = route.totalDistanceMeters * routeProgressFraction
    var index = 0
    var beforeLegMeters = 0.0
    while (index < route.legs.lastIndex && drivenMeters > beforeLegMeters + route.legs[index].distanceMeters) {
        beforeLegMeters += route.legs[index].distanceMeters
        index += 1
    }
    var intoLegKm = ((drivenMeters - beforeLegMeters) / 1_000).coerceAtLeast(0.0)
    val completed = fuelStopProgress
        .filter { it.lifecycle == NavigationFuelStopLifecycle.COMPLETED }
        .map { it.stop.sequence }.toSet()
    // The position can still be just before a station where the driver has already refuelled.
    while (index < route.legs.lastIndex && index + 1 in completed) {
        index += 1
        intoLegKm = 0.0
    }
    val leg = route.legs[index]
    val now = burn(
        leg.availableRangeAtDepartureKm ?: plan.initialRemainingCngRangeKm,
        leg.reserveFuelRangeAtDepartureKm ?: tank.initialRemainingRangeKm,
        intoLegKm,
        plan,
    )
    return plan.copy(
        initialRemainingCngRangeKm = now.gasKm.coerceAtMost(plan.effectiveCngRangeKm),
        reserveTank = tank.copy(initialRemainingRangeKm = now.liquidKm.coerceAtLeast(0.0)),
    )
}

private data class Burned(val gasKm: Double, val liquidKm: Double, val reserveUsed: Boolean)

private fun burn(gasKm: Double, liquidKm: Double, distanceKm: Double, plan: NavigationFuelPlan): Burned {
    val onGas = distanceKm.coerceAtMost((gasKm - plan.reserveCngRangeKm).coerceAtLeast(0.0))
    val onLiquid = distanceKm - onGas
    val left = liquidKm - onLiquid
    val reserve = requireNotNull(plan.reserveTank).reserveRangeKm
    return Burned(gasKm - onGas, left, onLiquid > ROUNDING_KM && left < reserve - ROUNDING_KM)
}

/** Absorbs floating-point rounding only: one centimetre. */
private const val ROUNDING_KM = 0.00001
