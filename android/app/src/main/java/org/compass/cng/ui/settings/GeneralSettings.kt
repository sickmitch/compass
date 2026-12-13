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
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.compass.cng.BuildConfig
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.offline.OfflineRoutingSettings
import org.compass.cng.ui.route.RoutePlannerUiState
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.update.ClientUpdateViewModel
import org.compass.cng.voice.VoiceSettings

internal enum class SettingsPage(val title: String) {
    ROOT("Impostazioni"),
    THEME("Tema"),
    ROUTE("Percorso"),
    OFFLINE("Routing offline"),
    VOICE_SEARCH("Ricerca vocale"),
    VOICE_LICENSES("Licenze ricerca vocale"),
    MANAGEMENT("Gestione"),
    INFO("Info");

    val parent: SettingsPage?
        get() = when (this) {
            ROOT -> null
            OFFLINE -> ROUTE
            VOICE_LICENSES -> VOICE_SEARCH
            else -> ROOT
        }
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
    page: SettingsPage,
    state: RoutePlannerUiState,
    onPage: (SettingsPage) -> Unit,
    onTheme: (AppThemePreference) -> Unit,
    onVoice: (Boolean) -> Unit,
    onHighways: (Boolean) -> Unit,
    onFavorites: () -> Unit,
    onConnection: () -> Unit,
    onRefreshInfo: () -> Unit,
) {
    when (page) {
        SettingsPage.OFFLINE -> OfflineRoutingSettings()
        SettingsPage.VOICE_SEARCH, SettingsPage.VOICE_LICENSES -> VoiceSettings(
            showLicenses = page == SettingsPage.VOICE_LICENSES,
            onOpenLicenses = { onPage(SettingsPage.VOICE_LICENSES) },
        )
        else -> SettingsList {
            when (page) {
                SettingsPage.ROOT -> {
                    item { SettingsGroup {
                        SettingsRow("Tema", state.appTheme.settingsLabel, Icons.Rounded.Palette,
                            onClick = { onPage(SettingsPage.THEME) })
                    } }
                    item { SettingsGroup {
                        SettingsRow("Percorso", "Autostrade, voce e aree offline", Icons.Rounded.Route,
                            onClick = { onPage(SettingsPage.ROUTE) })
                    } }
                    item { SettingsGroup {
                        SettingsRow("Ricerca vocale", "Modello e microfono", Icons.Rounded.Mic,
                            onClick = { onPage(SettingsPage.VOICE_SEARCH) })
                    } }
                    item { SettingsGroup {
                        SettingsRow("Gestione", "Preferiti e connessione", Icons.Rounded.Settings,
                            onClick = { onPage(SettingsPage.MANAGEMENT) })
                    } }
                    item { SettingsGroup {
                        SettingsRow("Info", "App, server e aggiornamenti", Icons.Rounded.Info,
                            onClick = { onPage(SettingsPage.INFO) })
                    } }
                }
                SettingsPage.THEME -> item {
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
                SettingsPage.ROUTE -> {
                    item { SettingsGroup {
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
                    } }
                    item { SettingsGroup {
                        SettingsRow("Routing offline", "Aree, importazione e aggiornamenti", Icons.Rounded.Download,
                            onClick = { onPage(SettingsPage.OFFLINE) })
                    } }
                }
                SettingsPage.MANAGEMENT -> item { SettingsGroup {
                    SettingsRow("Luoghi preferiti", icon = Icons.Rounded.BookmarkBorder, onClick = onFavorites)
                    SettingsDivider()
                    SettingsRow("Connessione al server", icon = Icons.Rounded.CloudQueue, onClick = onConnection)
                } }
                SettingsPage.INFO -> {
                    item { BackendInformation(state, onRefreshInfo) }
                    if (!BuildConfig.DEBUG) item { ClientUpdates() }
                }
                SettingsPage.OFFLINE, SettingsPage.VOICE_SEARCH, SettingsPage.VOICE_LICENSES -> Unit
            }
            state.message?.takeIf { page == SettingsPage.THEME || page == SettingsPage.ROUTE }?.let {
                item { SettingsNote(it) }
            }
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
