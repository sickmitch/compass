package org.compass.cng.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.compass.cng.R
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.ui.theme.CompassButton

@Composable
internal fun FuelType.displayName(): String = stringResource(
    when (this) {
        FuelType.CNG -> R.string.fuel_cng_name
        FuelType.LPG -> R.string.fuel_lpg_name
    },
)

@Composable
internal fun FuelOptions(selected: FuelType?, enabled: Boolean = true, onSelect: (FuelType) -> Unit) {
    Column(Modifier.selectableGroup()) {
        FuelType.entries.forEachIndexed { index, fuel ->
            if (index > 0) SettingsDivider()
            SettingsRow(
                title = fuel.displayName(),
                modifier = Modifier.selectable(
                    selected = selected == fuel,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = { onSelect(fuel) },
                ),
                trailing = { RadioButton(selected == fuel, onClick = null, enabled = enabled) },
            )
        }
    }
}

@Composable
internal fun FuelOnboarding(error: String?, onComplete: (FuelType) -> Unit) {
    var selection by rememberSaveable { mutableStateOf<FuelType?>(null) }
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, androidx.compose.ui.Alignment.CenterVertically),
    ) {
        Text(stringResource(R.string.fuel_onboarding_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.fuel_onboarding_body), style = MaterialTheme.typography.bodyMedium)
        SettingsGroup { FuelOptions(selection) { selection = it } }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        CompassButton(enabled = selection != null, onClick = { selection?.let(onComplete) }) {
            Text(stringResource(R.string.fuel_continue))
        }
    }
}
