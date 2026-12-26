package org.compass.cng.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.Role
import org.compass.cng.domain.vehicle.VehicleProfile
import org.compass.cng.ui.theme.CompassBlockSpacing
import org.compass.cng.ui.theme.CompassButtonRow
import org.compass.cng.ui.theme.CompassCard
import org.compass.cng.ui.theme.CompassCardDivider
import org.compass.cng.ui.theme.CompassCardRow
import org.compass.cng.ui.theme.CompassIconBadge
import org.compass.cng.ui.theme.CompassNotice
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassPaddedCard
import org.compass.cng.ui.theme.CompassSection
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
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
import org.compass.cng.ui.settings.displayName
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
    SettingsBody(verticalSpacing = CompassBlockSpacing) {
        CompassSection("Server Compass", stringResource(R.string.server_connection_https_note)) {
            CompassPaddedCard {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = onBaseUrlChanged,
                    label = { Text(stringResource(R.string.server_connection_endpoint)) },
                    leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) },
                    ),
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = onUsernameChanged,
                    label = { Text(stringResource(R.string.server_connection_username)) },
                    leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) },
                    ),
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = onPasswordChanged,
                    label = { Text(stringResource(R.string.server_connection_password)) },
                    leadingIcon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { focusManager.clearFocus() },
                    ),
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (usesHttp && BuildConfig.DEBUG) {
            CompassCard(
                color = MaterialTheme.compassSemanticColors.warningContainer,
                contentColor = MaterialTheme.compassSemanticColors.onWarningContainer,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = allowInsecureHttp,
                            role = Role.Checkbox,
                            onValueChange = onAllowInsecureHttpChanged,
                        )
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked = allowInsecureHttp, onCheckedChange = null)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.server_connection_allow_http), fontWeight = FontWeight.SemiBold)
                        Text(
                            stringResource(R.string.server_connection_allow_http_warning),
                            style = MaterialTheme.typography.bodySmall,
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
    SettingsBody(verticalSpacing = CompassBlockSpacing) {
        CompassSection("Veicoli salvati", "Il veicolo selezionato fornisce carburante e autonomie ai nuovi viaggi.") {
            if (profiles.profiles.isEmpty()) {
                CompassNotice("Nessun profilo salvato.", icon = Icons.Rounded.DirectionsCar)
            } else {
                CompassCard {
                    profiles.profiles.forEachIndexed { index, profile ->
                        if (index > 0) CompassCardDivider()
                        val selected = profiles.selectedProfileId == profile.id
                        VehicleProfileRow(
                            profile = profile,
                            selected = selected,
                            summary = if (profile.fuelType.isGas) stringResource(
                                R.string.vehicle_profile_summary,
                                profile.fuelType.abbreviation,
                                formatKilometers(profile.effectiveCngRangeKm),
                                profile.reserveFuelType.abbreviation,
                                formatKilometers(profile.effectiveGasolineRangeKm),
                            ) else stringResource(
                                R.string.vehicle_profile_summary_single,
                                profile.fuelType.displayName(),
                                formatKilometers(profile.effectiveCngRangeKm),
                                formatKilometers(profile.cngReserveKm),
                            ),
                            primaryActionLabel = stringResource(
                                if (selected) R.string.vehicle_profile_deselect else R.string.vehicle_profile_select,
                            ),
                            onPrimaryAction = {
                                if (selected) viewModel.clearVehicleProfileSelection()
                                else viewModel.selectVehicleProfile(profile.id)
                            },
                            onEdit = { viewModel.editVehicleProfile(profile); editing = true },
                            onDelete = { deleting = profile.id },
                        )
                    }
                }
            }
        }
        if (editing) {
            CompassSection(
                if (state.editingVehicleProfileId == null) stringResource(R.string.vehicle_profile_add)
                else stringResource(R.string.action_edit),
            ) {
                CompassPaddedCard {
                    VehicleProfileFields(
                        state.vehicleProfileNameInput, viewModel::updateVehicleProfileName,
                        state.vehicleProfileFuel, viewModel::updateVehicleProfileFuel,
                        state.vehicleProfileCngRangeInput, viewModel::updateVehicleProfileCngRange,
                        state.vehicleProfileCngReserveInput, viewModel::updateVehicleProfileCngReserve,
                        state.vehicleProfileReserveFuel, viewModel::updateVehicleProfileReserveFuel,
                        state.vehicleProfileGasolineRangeInput, viewModel::updateVehicleProfileGasolineRange,
                        state.vehicleProfileGasolineReserveInput, viewModel::updateVehicleProfileGasolineReserve,
                        liquidNotice = state.liquidFuelSelectionNotice,
                    )
                }
            }
            state.message?.let { InlineError(it) }
            CompassButtonRow {
                CompassOutlinedButton(
                    onClick = { editing = false; viewModel.editVehicleProfile(null) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
                CompassButton(
                    onClick = { if (viewModel.saveVehicleProfile()) editing = false },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        } else {
            CompassButton(
                onClick = { viewModel.editVehicleProfile(null); editing = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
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

/** One saved vehicle: badge, name, ranges, a primary action and an overflow menu. */
@Composable
internal fun VehicleProfileRow(
    profile: VehicleProfile,
    selected: Boolean,
    summary: String,
    primaryActionLabel: String,
    onPrimaryAction: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val semantic = MaterialTheme.compassSemanticColors
    CompassCardRow(
        title = profile.name,
        supportingText = summary,
        overline = if (selected) "In uso" else null,
        leading = {
            CompassIconBadge(
                Icons.Rounded.DirectionsCar,
                container = if (selected) semantic.successContainer else MaterialTheme.colorScheme.secondaryContainer,
                content = if (selected) semantic.onSuccessContainer else MaterialTheme.colorScheme.onSecondaryContainer,
            )
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(onClick = onPrimaryAction) { Text(primaryActionLabel, maxLines = 1) }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Altre azioni per ${profile.name}")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_edit)) },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onEdit()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_delete)) },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        },
    )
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
    reserveFuel: FuelType, onReserveFuel: (FuelType) -> Unit,
    reserveFuelRange: String, onReserveFuelRange: (String) -> Unit,
    reserveFuelReserve: String, onReserveFuelReserve: (String) -> Unit,
    liquidNotice: String? = null,
) {
    OutlinedTextField(
        value = name, onValueChange = onName, label = { Text(stringResource(R.string.vehicle_profile_name)) },
        singleLine = true, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
    )
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        FuelOptions(fuel, liquidNotice = liquidNotice, onSelect = onFuel)
    }
    val product = fuel?.abbreviation.orEmpty()
    VehicleProfileNumberField(range, onRange, stringResource(R.string.fuel_range_full, product))
    VehicleProfileNumberField(reserve, onReserve, stringResource(R.string.fuel_range_reserve, product))
    if (fuel?.isGas != false) {
        val reserveProduct = reserveFuel.abbreviation
        Text(stringResource(R.string.vehicle_reserve_fuel), style = MaterialTheme.typography.titleSmall)
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            FuelOptions(
                reserveFuel,
                fuels = listOf(FuelType.GASOLINE, FuelType.DIESEL),
                onSelect = onReserveFuel,
            )
        }
        VehicleProfileNumberField(
            reserveFuelRange, onReserveFuelRange, stringResource(R.string.fuel_range_full, reserveProduct),
        )
        VehicleProfileNumberField(
            reserveFuelReserve, onReserveFuelReserve, stringResource(R.string.fuel_range_reserve, reserveProduct),
        )
    }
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
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    )
}

internal enum class VehiclePanel { PARAMETERS, PROFILES, FORM }
