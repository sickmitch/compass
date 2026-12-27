package org.compass.cng.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.compass.cng.R
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.MixedFuelLeg
import org.compass.cng.domain.model.MixedFuelPlan
import org.compass.cng.domain.model.MixedFuelStop
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.ui.map.RouteMap
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassDialogActions
import org.compass.cng.ui.theme.CompassButtonProgress
import org.compass.cng.ui.theme.CompassButtonRow
import org.compass.cng.ui.theme.CompassIconBadge
import org.compass.cng.ui.theme.CompassMapSheetLayout
import org.compass.cng.ui.theme.CompassNotice
import org.compass.cng.ui.theme.CompassNoticeTone
import org.compass.cng.ui.theme.CompassNumberBadge
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassPaddedCard
import org.compass.cng.ui.theme.CompassScreenPadding
import org.compass.cng.ui.theme.CompassSheetActions
import org.compass.cng.ui.theme.CompassTitleBlock

/** Asks for the reserve fuel left in this trip. The answer is an estimate and is never saved. */
@Composable
internal fun ReserveFuelDialog(
    gas: FuelType,
    reserveFuel: FuelType,
    remainingInput: String,
    hasProfile: Boolean,
    /** Backends before 0.9.0 only check whether the residual fuel reaches the destination. */
    plansStops: Boolean,
    online: Boolean,
    message: String?,
    onRemainingChanged: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val product = reserveFuel.abbreviation
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mixed_fuel_dialog_title, gas.abbreviation)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    stringResource(
                        if (plansStops) R.string.mixed_fuel_dialog_body else R.string.mixed_fuel_dialog_body_direct,
                        product,
                    ),
                )
                OutlinedTextField(
                    value = remainingInput,
                    onValueChange = onRemainingChanged,
                    label = { Text(stringResource(R.string.mixed_fuel_remaining, product)) },
                    supportingText = if (plansStops) {
                        { Text(stringResource(R.string.mixed_fuel_zero_allowed)) }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!hasProfile) {
                    Text(
                        stringResource(R.string.mixed_fuel_needs_profile, product),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                message?.let { InlineError(it) }
            }
        },
        confirmButton = {
            CompassDialogActions(
                confirmLabel = stringResource(R.string.mixed_fuel_search),
                onConfirm = onConfirm,
                confirmEnabled = online && hasProfile && remainingInput.isNotBlank(),
                dismissLabel = stringResource(R.string.mixed_fuel_edit_inputs),
                onDismiss = onDismiss,
            )
        },
    )
}

/** The two-fuel proposal: nothing changes in the trip until the driver accepts it. */
@Composable
internal fun MixedFuelPlanContent(
    online: Boolean,
    suggestion: PredictiveCngSuggestion,
    calculating: Boolean,
    message: String?,
    onAccept: () -> Unit,
    onEdit: () -> Unit,
    onCancel: () -> Unit,
) {
    val plan = requireNotNull(suggestion.mixedFuelPlan)
    val gas = LocalPlanningFuel.current
    val gasReserveKm = suggestion.rangeBasis.reserveCngRangeKm
    CompassMapSheetLayout(
        maxSheetFraction = 0.64f,
        map = { mapModifier ->
            RouteMap(
                route = suggestion.baseRoute,
                cngStops = plan.stops.map { it.station.location },
                modifier = mapModifier,
            )
        },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(start = CompassScreenPadding, end = CompassScreenPadding, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "summary") { MixedPlanSummary(plan, gas, gasReserveKm, message) }
            items(plan.stops, key = { "${it.sequence}" }) { stop ->
                MixedFuelStopCard(stop, plan, gas, gasReserveKm)
            }
            item(key = "destination") {
                CompassPaddedCard(spacing = 8.dp) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompassIconBadge(
                            Icons.Rounded.Flag,
                            container = MaterialTheme.colorScheme.primaryContainer,
                            content = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            stringResource(R.string.mixed_fuel_last_leg),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        "${formatDistance(plan.destinationLeg.distanceMeters)} · arrivo ${formatTime(plan.destinationEta)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TankLines(plan.destinationLeg, plan, gas, gasReserveKm)
                }
            }
        }
        CompassSheetActions {
            CompassButton(
                onClick = onAccept,
                enabled = online && !calculating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (calculating) {
                    CompassButtonProgress(MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.mixed_fuel_checking))
                } else {
                    Text(stringResource(R.string.mixed_fuel_accept))
                }
            }
            CompassButtonRow {
                CompassOutlinedButton(onClick = onEdit, enabled = !calculating, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.action_edit))
                }
                CompassOutlinedButton(onClick = onCancel, enabled = !calculating, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        }
    }
}

@Composable
private fun MixedPlanSummary(plan: MixedFuelPlan, gas: FuelType, gasReserveKm: Double, message: String?) {
    val reserveFuel = plan.reserveFuel
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompassTitleBlock(
            stringResource(R.string.mixed_fuel_title, gas.abbreviation, reserveFuel.fuelType.abbreviation),
            stringResource(R.string.mixed_fuel_explanation, gas.abbreviation, reserveFuel.fuelType.abbreviation),
        )
        CompassNotice(
            stringResource(
                R.string.mixed_fuel_distance,
                formatKilometers(plan.reserveFuelDistanceMeters / 1_000),
                reserveFuel.fuelType.abbreviation,
            ),
            tone = CompassNoticeTone.INFO,
        )
        Text(
            stringResource(
                R.string.mixed_fuel_reserves,
                gas.abbreviation, formatKilometers(gasReserveKm),
                reserveFuel.fuelType.abbreviation, formatKilometers(reserveFuel.reserveRangeKm),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (plan.stops.isEmpty()) {
            Text(
                stringResource(R.string.mixed_fuel_no_stops, reserveFuel.fuelType.abbreviation),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        message?.let { InlineError(it) }
    }
}

@Composable
private fun MixedFuelStopCard(stop: MixedFuelStop, plan: MixedFuelPlan, gas: FuelType, gasReserveKm: Double) {
    val station = stop.station
    CompassPaddedCard(spacing = 8.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            CompassNumberBadge(
                "${stop.sequence}",
                container = MaterialTheme.colorScheme.tertiaryContainer,
                content = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.fuel_stop, stop.fuelType.abbreviation),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    listOfNotNull(
                        station.name ?: "MIMIT ${station.mimitStationId}", station.municipality, station.province,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            station.opening?.let { OpeningBadge(it.state) }
        }
        Text(
            "Tratta precedente ${formatDistance(stop.leg.distanceMeters)}" +
                station.expectedArrivalAt?.let { " · arrivo ${formatTime(it)}" }.orEmpty(),
            style = MaterialTheme.typography.bodyMedium,
        )
        TankLines(stop.leg, plan, gas, gasReserveKm)
        Text(
            station.opening?.openingHours ?: "Orari non disponibili",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            station.price?.let { "${formatPrice(it)} · rilevato ${formatDateTime(it.observedAt)}" }
                ?: "Prezzo ${stop.fuelType.abbreviation} non disponibile",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TankLines(leg: MixedFuelLeg, plan: MixedFuelPlan, gas: FuelType, gasReserveKm: Double) {
    TankLine(gas, leg.primaryRangeAtArrivalKm, gasReserveKm)
    TankLine(plan.reserveFuel.fuelType, leg.reserveFuelRangeAtArrivalKm, plan.reserveFuel.reserveRangeKm)
}

@Composable
private fun TankLine(fuel: FuelType, rangeKm: Double, reserveKm: Double) {
    val used = rangeKm <= reserveKm
    Text(
        if (used) {
            stringResource(R.string.mixed_fuel_tank_at_reserve, fuel.abbreviation)
        } else {
            stringResource(
                R.string.mixed_fuel_tank_at_arrival,
                fuel.abbreviation, formatKilometers(rangeKm), formatKilometers(rangeKm - reserveKm),
            )
        },
        style = MaterialTheme.typography.bodySmall,
        color = if (used) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
    )
}
