package org.compass.cng.ui.settings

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
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.LocalGasStation
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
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
import org.compass.cng.domain.fuel.FuelPair
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.ui.route.RouteObjectiveSelector
import org.compass.cng.ui.route.RoutePlannerUiState
import org.compass.cng.ui.route.label
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassSection
import org.compass.cng.update.ClientUpdateViewModel
import org.compass.cng.voice.VoiceSettings

/** Secondary settings pages reachable from the settings home. */
internal enum class SettingsPage(val title: String) {
    THEME("Tema"),
    ROUTE("Percorso"),
    VOICE_SEARCH("Ricerca vocale"),
    FUEL("Carburante"),
    VEHICLES("I miei veicoli"),
    FAVORITES("Luoghi preferiti"),
    OFFLINE("Routing offline"),
    CONNECTION("Connessione al server"),
    INFO("Info"),
    DEBUG("Debug"),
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
    page: SettingsPage?,
    onOpenPage: (SettingsPage) -> Unit,
    licensesExpanded: Boolean,
    onToggleLicenses: () -> Unit,
    state: RoutePlannerUiState,
    onTheme: (AppThemePreference) -> Unit,
    onVoice: (Boolean) -> Unit,
    onHighways: (Boolean) -> Unit,
    onObjective: (RouteObjective) -> Unit,
    onFuels: (FuelPair) -> Unit,
    vehicles: @Composable () -> Unit,
    favorites: @Composable () -> Unit,
    connection: @Composable () -> Unit,
    onRefreshInfo: () -> Unit,
) {
    val settingsScope = rememberCoroutineScope()
    when (page) {
        null -> SettingsHome(state, onOpenPage)
        SettingsPage.THEME -> SettingsList {
            CompassSection("Aspetto", "Il tema si applica subito a tutta l’app.") {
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
            state.message?.let { SettingsNote(it) }
        }
        SettingsPage.ROUTE -> SettingsList {
            CompassSection("Criterio del percorso", "Vale per i nuovi percorsi in auto.") {
                RouteObjectiveSelector(selected = state.routeObjective, onSelect = onObjective)
            }
            CompassSection("Nuovi percorsi") {
                SettingsGroup {
                    SettingsRow("Autostrade",
                        if (state.highwaysEnabled) "Chiedi conferma quando il viaggio le usa"
                        else "Escluse dai nuovi percorsi",
                        Icons.Rounded.Route,
                        modifier = Modifier.toggleable(state.highwaysEnabled, role = Role.Switch,
                            onValueChange = onHighways),
                        trailing = { Switch(state.highwaysEnabled, onCheckedChange = null) },
                    )
                }
            }
            CompassSection("Navigazione") {
                SettingsGroup {
                    SettingsRow("Indicazioni vocali", "Durante la navigazione", Icons.AutoMirrored.Rounded.VolumeUp,
                        modifier = Modifier.toggleable(state.voiceGuidanceDefault, role = Role.Switch,
                            onValueChange = onVoice),
                        trailing = { Switch(state.voiceGuidanceDefault, onCheckedChange = null) },
                    )
                }
            }
            state.message?.let { SettingsNote(it) }
        }
        SettingsPage.OFFLINE -> SettingsList { OfflineRoutingSettings(settingsScope) }
        SettingsPage.VOICE_SEARCH -> SettingsList {
            VoiceSettings(licensesExpanded = licensesExpanded, onToggleLicenses = onToggleLicenses)
        }
        SettingsPage.FUEL -> SettingsList {
            val manualEnabled = state.vehicleProfiles.selectedProfile == null
            val fuels = state.effectiveFuels
            if (!manualEnabled) SettingsNote(stringResource(R.string.fuel_from_vehicle))
            FuelPairOptions(
                liquid = fuels.liquid,
                gas = GasChoice(fuels.gas),
                enabled = manualEnabled,
                liquidNotice = state.liquidFuelSelectionNotice,
                onLiquid = { onFuels(fuels.copy(liquid = it)) },
                onGas = { onFuels(fuels.copy(gas = it)) },
            )
            if (state.liquidFuelSelectionNotice == null) SettingsNote(stringResource(R.string.fuel_liquid_online_note))
            state.message?.let { SettingsNote(it) }
        }
        SettingsPage.VEHICLES -> SettingsList { vehicles() }
        SettingsPage.FAVORITES -> SettingsList { favorites() }
        SettingsPage.CONNECTION -> SettingsList { connection() }
        SettingsPage.INFO -> SettingsList {
            CompassSection("App e server") { BackendInformation(state, onRefreshInfo) }
            if (!BuildConfig.DEBUG) CompassSection("Aggiornamenti") { ClientUpdates() }
        }
        SettingsPage.DEBUG -> SettingsList {
            CompassSection("Diagnostica") { DiagnosticsSettings() }
        }
    }
}

@Composable
private fun SettingsHome(state: RoutePlannerUiState, onOpenPage: (SettingsPage) -> Unit) {
    SettingsList {
        CompassSection("Aspetto e guida") {
            SettingsGroup {
                SettingsPageRow(SettingsPage.THEME, state.appTheme.settingsLabel, Icons.Rounded.Palette, onOpenPage)
                SettingsDivider()
                SettingsPageRow(
                    SettingsPage.ROUTE,
                    listOf(
                        state.routeObjective.label,
                        if (state.highwaysEnabled) "autostrade con conferma" else "senza autostrade",
                        if (state.voiceGuidanceDefault) "voce attiva" else "voce disattivata",
                    ).joinToString(" · "),
                    Icons.Rounded.Route,
                    onOpenPage,
                )
                SettingsDivider()
                SettingsPageRow(SettingsPage.VOICE_SEARCH, "Modello e microfono", Icons.Rounded.Mic, onOpenPage)
            }
        }
        CompassSection("Viaggio") {
            SettingsGroup {
                SettingsPageRow(
                    SettingsPage.FUEL, state.effectiveFuels.displayName(),
                    Icons.Rounded.LocalGasStation, onOpenPage,
                )
                SettingsDivider()
                SettingsPageRow(
                    SettingsPage.VEHICLES,
                    state.vehicleProfiles.selectedProfile?.name ?: stringResource(R.string.fuel_no_vehicle),
                    Icons.Rounded.DirectionsCar, onOpenPage,
                )
                SettingsDivider()
                SettingsPageRow(
                    SettingsPage.FAVORITES,
                    when (val count = state.favoritePlaces.size) {
                        0 -> "Nessun luogo salvato"
                        1 -> "1 luogo salvato"
                        else -> "$count luoghi salvati"
                    },
                    Icons.Rounded.BookmarkBorder, onOpenPage,
                )
            }
        }
        CompassSection("Dati e connessione") {
            SettingsGroup {
                SettingsPageRow(SettingsPage.OFFLINE, "Aree, importazione e aggiornamenti", Icons.Rounded.Download, onOpenPage)
                SettingsDivider()
                SettingsPageRow(
                    SettingsPage.CONNECTION,
                    state.serverBaseUrlInput.ifBlank { "Non configurato" },
                    Icons.Rounded.CloudQueue, onOpenPage,
                )
            }
        }
        CompassSection("Sistema") {
            SettingsGroup {
                SettingsPageRow(SettingsPage.INFO, "Versione ${BuildConfig.VERSION_NAME}", Icons.Rounded.Info, onOpenPage)
                SettingsDivider()
                SettingsPageRow(SettingsPage.DEBUG, "Log delle sessioni", Icons.Rounded.BugReport, onOpenPage)
            }
        }
        state.message?.let { SettingsNote(it) }
    }
}

@Composable
private fun SettingsPageRow(
    page: SettingsPage,
    detail: String,
    icon: ImageVector,
    onOpenPage: (SettingsPage) -> Unit,
) {
    SettingsRow(page.title, detail, icon, onClick = { onOpenPage(page) })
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
