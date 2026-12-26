package org.compass.cng.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.compass.cng.R
import org.compass.cng.domain.fuel.FuelPair
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassCard
import org.compass.cng.ui.theme.CompassSection

@Composable
internal fun FuelType.displayName(): String = stringResource(
    when (this) {
        FuelType.CNG -> R.string.fuel_cng_name
        FuelType.LPG -> R.string.fuel_lpg_name
        FuelType.GASOLINE -> R.string.fuel_gasoline_name
        FuelType.DIESEL -> R.string.fuel_diesel_name
    },
)

@Composable
internal fun FuelPair.displayName(): String =
    listOfNotNull(liquid, gas).map { it.displayName() }.joinToString(" + ")

/** A choice already made in the gas group; a null [fuel] means that the vehicle has no gas tank. */
internal data class GasChoice(val fuel: FuelType?)

/**
 * One choice between gasoline and diesel and one between the gases. [liquidNotice] explains why
 * the vehicle cannot use its liquid fuel alone; beside a gas the choice always stays available.
 */
@Composable
internal fun FuelPairOptions(
    liquid: FuelType?,
    gas: GasChoice?,
    enabled: Boolean = true,
    liquidNotice: String? = null,
    groupColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    onLiquid: (FuelType) -> Unit,
    onGas: (FuelType?) -> Unit,
) {
    CompassSection(stringResource(R.string.fuel_liquid_group)) {
        CompassCard(Modifier.selectableGroup(), color = groupColor) {
            listOf(FuelType.GASOLINE, FuelType.DIESEL).forEachIndexed { index, fuel ->
                if (index > 0) SettingsDivider()
                FuelRow(fuel.displayName(), liquid == fuel, enabled) { onLiquid(fuel) }
            }
        }
    }
    CompassSection(stringResource(R.string.fuel_gas_group)) {
        CompassCard(Modifier.selectableGroup(), color = groupColor) {
            listOf(FuelType.LPG, FuelType.CNG, null).forEachIndexed { index, fuel ->
                if (index > 0) SettingsDivider()
                FuelRow(
                    fuel?.displayName() ?: stringResource(R.string.fuel_gas_none),
                    gas != null && gas.fuel == fuel,
                    enabled && (fuel != null || liquidNotice == null),
                ) { onGas(fuel) }
            }
        }
        liquidNotice?.let { SettingsNote(it) }
    }
}

@Composable
private fun FuelRow(title: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    SettingsRow(
        title = title,
        modifier = Modifier.selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
        trailing = { RadioButton(selected, onClick = null, enabled = enabled) },
    )
}

@Composable
internal fun FuelOnboarding(error: String?, liquidNotice: String? = null, onComplete: (FuelPair) -> Unit) {
    var liquid by rememberSaveable { mutableStateOf<FuelType?>(null) }
    var gas by rememberSaveable { mutableStateOf<FuelType?>(null) }
    var gasChosen by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Text(stringResource(R.string.fuel_onboarding_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.fuel_onboarding_body), style = MaterialTheme.typography.bodyMedium)
        FuelPairOptions(
            liquid = liquid,
            gas = if (gasChosen) GasChoice(gas) else null,
            liquidNotice = liquidNotice,
            onLiquid = { liquid = it },
            onGas = { gas = it; gasChosen = true },
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        CompassButton(
            // An older server can become known after the choice of a vehicle without gas.
            enabled = liquid != null && gasChosen && (gas != null || liquidNotice == null),
            onClick = { liquid?.let { onComplete(FuelPair(it, gas)) } },
        ) {
            Text(stringResource(R.string.fuel_continue))
        }
    }
}
