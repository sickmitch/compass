package org.compass.cng.ui.settings

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.compass.cng.BuildConfig
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.offline.OfflineRoutingSettings
import androidx.compose.ui.res.stringResource
import org.compass.cng.R
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.ui.route.RoutePlannerUiState
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.update.ClientUpdateViewModel
import org.compass.cng.voice.VoiceSettings

internal enum class SettingsSection {
    THEME, ROUTE, OFFLINE, VOICE_SEARCH, VOICE_LICENSES, MANAGEMENT, FUEL, VEHICLES, FAVORITES, CONNECTION, INFO, DEBUG,
}

internal val AppThemePreference.settingsLabel: String
    get() = when (this) {
        AppThemePreference.SYSTEM -> "Sistema"
        AppThemePreference.LIGHT -> "Chiaro"
        AppThemePreference.DARK -> "Scuro"
        AppThemePreference.AUTOMATIC -> "Automatico"
    }

@Composable
internal fun GeneralSettings(
    expanded: List<String>,
    voiceSettingsRequest: Int,
    onVoiceSettingsShown: () -> Unit,
    onToggle: (SettingsSection) -> Unit,
    state: RoutePlannerUiState,
    onTheme: (AppThemePreference) -> Unit,
    onVoice: (Boolean) -> Unit,
    onHighways: (Boolean) -> Unit,
    onFuel: (FuelType) -> Unit,
    vehicles: @Composable () -> Unit,
    favorites: @Composable () -> Unit,
    connection: @Composable () -> Unit,
    onRefreshInfo: () -> Unit,
) {
    val voiceHeader = remember { BringIntoViewRequester() }
    val settingsScope = rememberCoroutineScope()
    LaunchedEffect(voiceSettingsRequest) {
        if (voiceSettingsRequest > 0) {
            withFrameNanos { }
            voiceHeader.bringIntoView()
            onVoiceSettingsShown()
        }
    }
    SettingsList {
        SettingsAccordion(
            "Tema", state.appTheme.settingsLabel, Icons.Rounded.Palette,
            SettingsSection.THEME, expanded, onToggle,
        ) {
            SettingsGroup {
                Column(Modifier.selectableGroup()) {
                    AppThemePreference.entries.forEachIndexed { index, option ->
                        if (index > 0) SettingsDivider()
                        SettingsRow(
                            title = option.settingsLabel,
                            detail = if (option == AppThemePreference.AUTOMATIC)
                                "Segue la luce ambiente. Senza sensore usa il tema di sistema." else null,
                            modifier = Modifier.selectable(
                                selected = state.appTheme == option,
                                role = Role.RadioButton,
                                onClick = { onTheme(option) },
                            ),
                            trailing = { RadioButton(selected = state.appTheme == option, onClick = null) },
                        )
                    }
                }
            }
        }
        SettingsAccordion(
            "Percorso", "Autostrade, voce e aree offline", Icons.Rounded.Route,
            SettingsSection.ROUTE, expanded, onToggle,
        ) {
            SettingsGroup {
                SettingsRow("Autostrade",
                    if (state.highwaysEnabled) "Chiedi conferma quando il viaggio le usa"
                    else "Escluse dai nuovi percorsi",
                    Icons.Rounded.Route,
                    modifier = Modifier.toggleable(state.highwaysEnabled, role = Role.Switch,
                        onValueChange = onHighways),
                    trailing = { Switch(state.highwaysEnabled, onCheckedChange = null) },
                )
                SettingsDivider()
                SettingsRow("Indicazioni vocali", "Durante la navigazione", Icons.AutoMirrored.Rounded.VolumeUp,
                    modifier = Modifier.toggleable(state.voiceGuidanceDefault, role = Role.Switch,
                        onValueChange = onVoice),
                    trailing = { Switch(state.voiceGuidanceDefault, onCheckedChange = null) },
                )
            }
            SettingsAccordion(
                "Routing offline", "Aree, importazione e aggiornamenti", Icons.Rounded.Download,
                SettingsSection.OFFLINE, expanded, onToggle,
            ) { OfflineRoutingSettings(settingsScope) }
        }
        SettingsAccordion(
            "Ricerca vocale", "Modello e microfono", Icons.Rounded.Mic,
            SettingsSection.VOICE_SEARCH, expanded, onToggle,
            headerModifier = Modifier.bringIntoViewRequester(voiceHeader),
        ) {
            VoiceSettings(
                licensesExpanded = SettingsSection.VOICE_LICENSES.name in expanded,
                onToggleLicenses = { onToggle(SettingsSection.VOICE_LICENSES) },
            )
        }
        SettingsAccordion(
            "Gestione", "Carburante, veicoli e preferiti", Icons.Rounded.Settings,
            SettingsSection.MANAGEMENT, expanded, onToggle,
        ) {
            val favoritesExpanded = SettingsSection.FAVORITES.name in expanded
            val connectionExpanded = SettingsSection.CONNECTION.name in expanded
            val fuelExpanded = SettingsSection.FUEL.name in expanded
            val vehiclesExpanded = SettingsSection.VEHICLES.name in expanded
            SettingsGroup {
                SettingsAccordionRow(
                    stringResource(R.string.fuel_preference),
                    detail = state.effectiveFuelType.displayName(),
                    icon = Icons.Rounded.Route,
                    expanded = fuelExpanded,
                    onToggle = { onToggle(SettingsSection.FUEL) },
                )
                SettingsExpansion(fuelExpanded) {
                    val manualEnabled = state.vehicleProfiles.selectedProfile == null
                    if (!manualEnabled) SettingsRow(stringResource(R.string.fuel_from_vehicle))
                    FuelOptions(state.effectiveFuelType, manualEnabled, onFuel)
                }
                SettingsDivider()
                SettingsAccordionRow(
                    stringResource(R.string.fuel_vehicles),
                    detail = state.vehicleProfiles.selectedProfile?.name ?: stringResource(R.string.fuel_no_vehicle),
                    icon = Icons.Rounded.Route,
                    expanded = vehiclesExpanded,
                    onToggle = { onToggle(SettingsSection.VEHICLES) },
                )
                SettingsExpansion(vehiclesExpanded, vehicles)
                SettingsDivider()
                SettingsAccordionRow(
                    "Luoghi preferiti", icon = Icons.Rounded.BookmarkBorder,
                    expanded = favoritesExpanded,
                    onToggle = { onToggle(SettingsSection.FAVORITES) },
                )
                SettingsExpansion(favoritesExpanded, favorites)
                SettingsDivider()
                SettingsAccordionRow(
                    "Connessione al server", icon = Icons.Rounded.CloudQueue,
                    expanded = connectionExpanded,
                    onToggle = { onToggle(SettingsSection.CONNECTION) },
                )
                SettingsExpansion(connectionExpanded, connection)
            }
        }
        SettingsAccordion(
            "Info", "App, server e aggiornamenti", Icons.Rounded.Info,
            SettingsSection.INFO, expanded, onToggle,
        ) {
            BackendInformation(state, onRefreshInfo)
            if (!BuildConfig.DEBUG) ClientUpdates()
        }
        SettingsAccordion(
            "Debug", "Log delle sessioni", Icons.Rounded.Info,
            SettingsSection.DEBUG, expanded, onToggle,
        ) { DiagnosticsSettings() }
        state.message?.let { SettingsNote(it) }
    }
}

@Composable
private fun SettingsAccordion(
    title: String,
    detail: String? = null,
    icon: ImageVector,
    section: SettingsSection,
    expanded: List<String>,
    onToggle: (SettingsSection) -> Unit,
    headerModifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val isExpanded = section.name in expanded
    SettingsBody {
        SettingsGroup {
            SettingsAccordionRow(title, detail, icon, isExpanded, modifier = headerModifier) { onToggle(section) }
        }
        SettingsExpansion(isExpanded) {
            SettingsBody { content() }
        }
    }
}

@Composable
private fun BackendInformation(state: RoutePlannerUiState, onRefresh: () -> Unit) {
    SettingsGroup {
        SettingsRow("Versione app", BuildConfig.VERSION_NAME)
        SettingsDivider()
        SettingsRow("Server", state.serverBaseUrlInput.ifBlank { "Non configurato" })
        SettingsDivider()
        SettingsRow("Versione backend", state.backendSystemInfo?.version ?: "Non disponibile")
        SettingsDivider()
        SettingsRow("Stato backend", when {
            state.backendSystemInfoLoading -> "Verifica in corso"
            state.backendSystemInfoError != null -> state.backendSystemInfoError
            state.backendSystemInfo?.status == "ok" -> "Disponibile"
            else -> state.backendSystemInfo?.status ?: "Non disponibile"
        }, Icons.Rounded.CloudQueue, onClick = onRefresh.takeUnless { state.backendSystemInfoLoading })
        if (state.backendSystemInfoLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun ClientUpdates() {
    val updates = viewModel<ClientUpdateViewModel>()
    val state by updates.state.collectAsStateWithLifecycle()
    CompassOutlinedButton(onClick = { updates.check(manual = true) }, modifier = Modifier.fillMaxWidth()) {
        Text("Verifica aggiornamenti")
    }
    state.checkStatus?.let { SettingsNote(it) }
}
