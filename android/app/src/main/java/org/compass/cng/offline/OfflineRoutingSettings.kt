package org.compass.cng.offline

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.compass.cng.CompassApplication
import org.compass.cng.ui.settings.SettingsDivider
import org.compass.cng.ui.settings.SettingsGroup
import org.compass.cng.ui.settings.SettingsBody
import org.compass.cng.ui.settings.SettingsNote
import org.compass.cng.ui.settings.SettingsRow
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassTextButton

@Composable
internal fun OfflineRoutingSettings(scope: CoroutineScope) {
    val context = LocalContext.current
    val container = (context.applicationContext as CompassApplication).container
    val controller = container.offlineRouting
    val downloads = container.offlineAssets
    val remote by downloads.status.collectAsStateWithLifecycle()
    val state by controller.status.collectAsStateWithLifecycle()
    LaunchedEffect(downloads) { downloads.refresh() }
    var pendingRemoval by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch { controller.importPackages(uris) }
    }
    val busy = remote.busy || state.busy
    remote.confirmation?.let { prompt ->
        AlertDialog(
            onDismissRequest = downloads::dismissMobileConfirmation,
            title = { Text("Usare i dati mobili?") },
            text = { Text("Il download richiede circa ${prompt.bytes / (1024 * 1024)} MB.") },
            confirmButton = {
                CompassTextButton(enabled = !remote.busy, onClick = downloads::confirmMobileDownload) { Text("Scarica") }
            },
            dismissButton = { CompassTextButton(onClick = downloads::dismissMobileConfirmation) { Text("Annulla") } },
        )
    }
    state.packages.firstOrNull { it.id == pendingRemoval }?.let { selected ->
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text("Rimuovere ${selected.label}?") },
            text = { Text("Il pacchetto verrà eliminato dal telefono.") },
            confirmButton = {
                CompassTextButton(enabled = !busy, onClick = {
                    pendingRemoval = null
                    scope.launch {
                        controller.removePackage(selected.id)
                        downloads.clearSubscriptionForRemovedPackage()
                    }
                }) { Text("Rimuovi") }
            },
            dismissButton = { CompassTextButton(onClick = { pendingRemoval = null }) { Text("Annulla") } },
        )
    }
    SettingsBody {
        SettingsGroup {
            SettingsRow("Aree disponibili", icon = Icons.Rounded.Download)
            remote.catalog.packages.forEach { area ->
                SettingsDivider()
                AreaRow(area, area.area in remote.subscribed, !busy) {
                    downloads.subscribe(area.area, it)
                }
            }
            if (remote.catalog.packages.isEmpty() && !remote.busy) {
                SettingsRow("Catalogo da caricare")
            }
            SettingsDivider()
            CompassTextButton(enabled = !busy, onClick = downloads::refreshCatalog, modifier = Modifier.fillMaxWidth()) {
                Text("Aggiorna catalogo")
            }
        }
        if (remote.busy) {
            // A subscription update also makes the controller busy: show its import here, once.
            if (state.busy) OfflineProgress(state.message, state.importPercent)
            else OfflineProgress(remote.message, remote.downloadPercent)
        } else {
            remote.message?.let { SettingsNote(it) }
        }
        if (remote.subscribed.isNotEmpty()) {
            CompassButton(enabled = !busy, onClick = downloads::updateNow, modifier = Modifier.fillMaxWidth()) {
                Text("Aggiorna aree")
            }
        }
        SettingsNote("Scaricare un’area attiva gli aggiornamenti automatici su reti non a consumo.")
        SettingsGroup {
            SettingsRow(
                "Pacchetti installati",
                if (state.packages.isEmpty()) "Nessun pacchetto" else state.packages.size.toString(),
                Icons.Rounded.OfflinePin,
            )
            SettingsDivider()
            SettingsRow("Importa ZIP", "Puoi selezionare più pacchetti", Icons.Rounded.FolderOpen,
                onClick = { picker.launch(arrayOf("application/zip", "application/octet-stream")) },
                enabled = !busy)
        }
        state.packages.forEach { dataset ->
            key(dataset.id) {
                SettingsGroup {
                    val status = when {
                        !dataset.usable -> "Rimuovi e reimporta"
                        dataset.graphSet != null -> "Set ${dataset.graphSet}"
                        else -> "Pacchetto indipendente"
                    }
                    val detail = listOfNotNull(
                        status,
                        "${dataset.sourceDate} · ${dataset.bytes / (1024 * 1024)} MB".takeIf { dataset.usable },
                        liquidFuelsDetail(dataset.liquidFuels, remote.catalog.packages.firstOrNull {
                            it.label == dataset.label
                        }, dataset.area != null).takeIf { dataset.usable },
                    ).joinToString("\n")
                    SettingsRow(dataset.label, detail, trailing = {
                        CompassTextButton(enabled = !busy, onClick = { pendingRemoval = dataset.id }) { Text("Rimuovi") }
                    })
                }
            }
        }
        if (!state.busy) state.message?.let { SettingsNote(it) }
        else if (!remote.busy) OfflineProgress(state.message, state.importPercent)
        SettingsNote("Combina le aree dello stesso set. Offline usa preferiti, coordinate o punti sulla mappa. Ricerca indirizzi, piano CNG e mappe richiedono dati separati.")
        if (state.ready) { SettingsNote("© OpenStreetMap contributors — ODbL 1.0") }
    }
}

/** A bar when progress is measurable, otherwise a spinner. */
@Composable
private fun OfflineProgress(message: String?, percent: Int?) {
    if (percent != null) {
        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
        message?.let { SettingsNote(it) }
    } else {
        Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            SettingsNote(message ?: "Attendi…")
        }
    }
}

@Composable
private fun AreaRow(
    area: RemoteOfflinePackage,
    subscribed: Boolean,
    enabled: Boolean,
    onSubscribe: (Boolean) -> Unit,
) {
    val label = offlineAreaLabels.getValue(area.area)
    var menuOpen by remember { mutableStateOf(false) }
    val size = "${(area.bytes + (area.liquidFuels?.bytes ?: 0)) / (1024 * 1024)} MB"
    SettingsRow(label, if (subscribed) "$size · Aggiornamenti attivi" else size, trailing = {
        if (subscribed) {
            Box {
                IconButton(enabled = enabled, onClick = { menuOpen = true }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "Opzioni di $label")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Disattiva aggiornamenti") },
                        enabled = enabled,
                        onClick = {
                            menuOpen = false
                            onSubscribe(false)
                        },
                    )
                }
            }
        } else {
            CompassTextButton(enabled = enabled, onClick = { onSubscribe(true) }) { Text("Scarica") }
        }
    })
}
