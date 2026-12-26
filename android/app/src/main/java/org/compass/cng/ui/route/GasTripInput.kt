package org.compass.cng.ui.route

import org.compass.cng.domain.model.MixedFuelPlan
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.ReserveFuelRequest
import org.compass.cng.navigation.NavigationFuelPlan
import org.compass.cng.navigation.NavigationReserveTank

/** Checked ranges of one trip with a CNG or LPG vehicle. */
internal sealed interface GasTripInput {
    data class Invalid(val message: String) : GasTripInput

    data class Valid(
        val fullRangeKm: Double,
        /** Never below the reserve: gas already in reserve counts as no usable gas. */
        val remainingRangeKm: Double,
        val reserveRangeKm: Double,
        val maximumDetourMinutes: Double,
        val reserveFuel: ReserveFuelRequest?,
    ) : GasTripInput {
        val hasUsableGas: Boolean get() = remainingRangeKm > reserveRangeKm
    }
}

internal fun RoutePlannerUiState.gasTripInput(withReserveFuel: Boolean): GasTripInput {
    fun invalid(message: String) = GasTripInput.Invalid(message)
    val gas = effectiveFuelType.abbreviation
    val full = effectiveRangeKmInput.parseDecimal()?.takeIf { it > 0 && it <= 2_000 }
        ?: return invalid("Inserisci un'autonomia effettiva maggiore di 0 e fino a 2.000 km.")
    val remaining = estimatedRemainingRangeKmInput.parseDecimal()?.takeIf { it >= 0 }
        ?: return invalid("Inserisci l'autonomia $gas residua stimata. Zero è ammesso.")
    if (remaining > full) return invalid("L'autonomia residua non può superare l'autonomia effettiva.")
    val reserve = reserveRangeKmInput.parseDecimal()?.takeIf { it >= 0 }
        ?: return invalid("Inserisci una riserva $gas non negativa.")
    if (reserve >= full) return invalid("La riserva deve essere inferiore all'autonomia piena.")
    val detour = maximumDetourMinutesInput.parseDecimal()?.takeIf { it in 0.0..240.0 }
        ?: return invalid("Inserisci un tempo massimo di deviazione tra 0 e 240 minuti.")
    val reserveFuel = if (!withReserveFuel) null else {
        val liquid = requireNotNull(reserveFuelType)
        val profile = vehicleProfiles.selectedProfile
            ?: return invalid("Seleziona un profilo mezzo con autonomia e riserva ${liquid.abbreviation}.")
        val liquidRemaining = estimatedRemainingGasolineRangeKmInput.parseDecimal()
            ?.takeIf { it in 0.0..2_000.0 }
            ?: return invalid("Inserisci l'autonomia ${liquid.abbreviation} residua stimata. Zero è ammesso.")
        val liquidFull = profile.effectiveGasolineRangeKm.takeIf { it > 0 }
        if (liquidFull != null && liquidRemaining > liquidFull) {
            return invalid("L'autonomia ${liquid.abbreviation} residua supera il massimo del profilo selezionato.")
        }
        ReserveFuelRequest(liquid, liquidRemaining, profile.gasolineReserveKm, liquidFull)
    }
    return GasTripInput.Valid(full, remaining.coerceAtLeast(reserve), reserve, detour, reserveFuel)
}

/** The tanks at departure, as the server used them for [plan]. */
internal fun PredictiveCngSuggestion.navigationFuelTanks(plan: MixedFuelPlan) = NavigationFuelPlan(
    effectiveCngRangeKm = rangeBasis.effectiveCngRangeKm,
    initialRemainingCngRangeKm = rangeBasis.estimatedRemainingCngRangeKm,
    reserveCngRangeKm = rangeBasis.reserveCngRangeKm,
    maximumDetourMinutes = maximumDetourMinutes,
    reserveTank = NavigationReserveTank(
        fuelType = plan.reserveFuel.fuelType,
        initialRemainingRangeKm = plan.reserveFuel.estimatedRemainingRangeKm,
        reserveRangeKm = plan.reserveFuel.reserveRangeKm,
        fullRangeKm = plan.reserveFuel.fullRangeKm,
    ),
)
