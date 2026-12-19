package org.compass.cng.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.compass.cng.BuildConfig
import org.compass.cng.R
import org.compass.cng.ui.settings.FuelOptions
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.ui.settings.SettingsBody
import org.compass.cng.ui.settings.SettingsNote
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassTextButton
import org.compass.cng.ui.theme.compassSemanticColors

@Composable
internal fun ServerConnectionContent(
    baseUrl: String,
    username: String,
    password: String,
    allowInsecureHttp: Boolean,
    message: String?,
    onBaseUrlChanged: (String) -> Unit,
    onUsernameChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onAllowInsecureHttpChanged: (Boolean) -> Unit,
    onSave: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    if (BuildConfig.COMPASS_OIDC_ENABLED) {
        org.compass.cng.auth.OidcConnectionContent(onContinue = onSave)
        return
    }
    val usesHttp = baseUrl.trim().startsWith("http://", ignoreCase = true)
    SettingsBody {
        SettingsNote(stringResource(R.string.server_connection_https_note))
        OutlinedTextField(
            value = baseUrl,
            onValueChange = onBaseUrlChanged,
            label = { Text(stringResource(R.string.server_connection_endpoint)) },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
            ),
            keyboardActions = KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Down) },
            ),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = username,
            onValueChange = onUsernameChanged,
            label = { Text(stringResource(R.string.server_connection_username)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Down) },
            ),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChanged,
            label = { Text(stringResource(R.string.server_connection_password)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onDone = { focusManager.clearFocus() },
            ),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (usesHttp && BuildConfig.DEBUG) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = allowInsecureHttp,
                        onCheckedChange = onAllowInsecureHttpChanged,
                    )
                    Column(modifier = Modifier.padding(start = 8.dp)) {
                        Text(stringResource(R.string.server_connection_allow_http), fontWeight = FontWeight.SemiBold)
                        Text(
                            stringResource(R.string.server_connection_allow_http_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.compassSemanticColors.onWarningContainer,
                        )
                    }
                }
            }
        }
        message?.let { error -> InlineError(error) }
        CompassButton(onClick = onSave, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.server_connection_save))
        }
    }
}

@Composable
internal fun VehicleProfilesContent(state: RoutePlannerUiState, viewModel: RoutePlannerViewModel) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    val profiles = state.vehicleProfiles
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CompassTextButton(
            onClick = viewModel::clearVehicleProfileSelection,
            enabled = profiles.selectedProfileId != null,
        ) { Text(stringResource(R.string.fuel_no_vehicle)) }
        profiles.profiles.forEach { profile ->
            Text(profile.name, style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(
                    R.string.vehicle_profile_summary,
                    profile.fuelType.abbreviation,
                    formatKilometers(profile.effectiveCngRangeKm),
                    formatKilometers(profile.effectiveGasolineRangeKm),
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val selected = profiles.selectedProfileId == profile.id
                CompassTextButton(
                    onClick = { viewModel.selectVehicleProfile(profile.id) },
                    enabled = !selected,
                ) { Text(stringResource(if (selected) R.string.vehicle_profile_selected else R.string.vehicle_profile_select)) }
                CompassTextButton(onClick = { viewModel.editVehicleProfile(profile); editing = true }) {
                    Text(stringResource(R.string.action_edit))
                }
                CompassTextButton(onClick = { deleting = profile.id }) { Text(stringResource(R.string.action_delete)) }
            }
        }
        if (editing) {
            VehicleProfileFields(
                state.vehicleProfileNameInput, viewModel::updateVehicleProfileName,
                state.vehicleProfileFuel, viewModel::updateVehicleProfileFuel,
                state.vehicleProfileCngRangeInput, viewModel::updateVehicleProfileCngRange,
                state.vehicleProfileCngReserveInput, viewModel::updateVehicleProfileCngReserve,
                state.vehicleProfileGasolineRangeInput, viewModel::updateVehicleProfileGasolineRange,
                state.vehicleProfileGasolineReserveInput, viewModel::updateVehicleProfileGasolineReserve,
            )
            state.message?.let { InlineError(it) }
            Row {
                CompassButton(onClick = { if (viewModel.saveVehicleProfile()) editing = false }) {
                    Text(stringResource(R.string.action_save))
                }
                CompassTextButton(onClick = { editing = false; viewModel.editVehicleProfile(null) }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        } else {
            CompassTextButton(onClick = { viewModel.editVehicleProfile(null); editing = true }) {
                Text(stringResource(R.string.vehicle_profile_add))
            }
        }
    }
    deleting?.let { id ->
        ConfirmVehicleDeletion(onDismiss = { deleting = null }, onDelete = {
            viewModel.deleteVehicleProfile(id)
            deleting = null
        })
    }
}

@Composable
internal fun ConfirmVehicleDeletion(onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vehicle_profile_delete_title)) },
        confirmButton = { CompassTextButton(onClick = onDelete) { Text(stringResource(R.string.action_delete)) } },
        dismissButton = { CompassTextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
internal fun VehicleProfileFields(
    name: String, onName: (String) -> Unit,
    fuel: FuelType?, onFuel: (FuelType) -> Unit,
    range: String, onRange: (String) -> Unit,
    reserve: String, onReserve: (String) -> Unit,
    gasolineRange: String, onGasolineRange: (String) -> Unit,
    gasolineReserve: String, onGasolineReserve: (String) -> Unit,
) {
    OutlinedTextField(
        value = name, onValueChange = onName, label = { Text(stringResource(R.string.vehicle_profile_name)) },
        singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    FuelOptions(fuel, onSelect = onFuel)
    val product = fuel?.abbreviation.orEmpty()
    VehicleProfileNumberField(range, onRange, stringResource(R.string.fuel_range_full, product))
    VehicleProfileNumberField(reserve, onReserve, stringResource(R.string.fuel_range_reserve, product))
    VehicleProfileNumberField(gasolineRange, onGasolineRange, stringResource(R.string.vehicle_profile_gasoline_range))
    VehicleProfileNumberField(gasolineReserve, onGasolineReserve, stringResource(R.string.vehicle_profile_gasoline_reserve))
}

@Composable
internal fun VehicleProfileNumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

internal enum class VehiclePanel { PARAMETERS, PROFILES, FORM }
