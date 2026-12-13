package org.compass.cng.offline

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.compass.cng.CompassApplication
import org.compass.cng.ui.settings.SettingsDivider
import org.compass.cng.ui.settings.SettingsGroup
import org.compass.cng.ui.settings.SettingsList
import org.compass.cng.ui.settings.SettingsNote
import org.compass.cng.ui.settings.SettingsRow
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassTextButton

@Composable
internal fun OfflineRoutingSettings() {
    val context = LocalContext.current
    val container = (context.applicationContext as CompassApplication).container
    val controller = container.offlineRouting
    val downloads = container.offlineAssets
    val remote by downloads.status.collectAsStateWithLifecycle()
    val state by controller.status.collectAsStateWithLifecycle()
    LaunchedEffect(downloads) { downloads.refresh() }
    val scope = rememberCoroutineScope()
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
                TextButton(enabled = !remote.busy, onClick = downloads::confirmMobileDownload) { Text("Scarica") }
            },
            dismissButton = { TextButton(onClick = downloads::dismissMobileConfirmation) { Text("Annulla") } },
        )
    }
    state.packages.firstOrNull { it.id == pendingRemoval }?.let { selected ->
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text("Rimuovere ${selected.label}?") },
            text = { Text("Il pacchetto verrà eliminato dal telefono.") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    pendingRemoval = null
                    scope.launch {
                        controller.removePackage(selected.id)
                        downloads.clearSubscriptionForRemovedPackage()
                    }
                }) { Text("Rimuovi") }
            },
            dismissButton = { TextButton(onClick = { pendingRemoval = null }) { Text("Annulla") } },
        )
    }
    SettingsList {
        item {
            SettingsGroup {
                SettingsRow("Aree disponibili", icon = Icons.Rounded.Download)
                remote.catalog.packages.forEach { area ->
                    SettingsDivider()
                    AreaRow(area, area.area in remote.subscribed, !busy) {
                        downloads.subscribe(area.area, it)
                    }
                }
                if (remote.catalog.packages.isEmpty() && !remote.busy) {
                    SettingsRow("Nessuna area disponibile")
                }
                SettingsDivider()
                CompassTextButton(enabled = !busy, onClick = downloads::refresh) { Text("Aggiorna catalogo") }
            }
        }
        if (remote.busy) item {
            val progress = remote.downloadPercent
            if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
        }
        remote.message?.let { item { SettingsNote(it) } }
        if (remote.subscribed.isNotEmpty()) item {
            CompassButton(enabled = !busy, onClick = downloads::updateNow, modifier = Modifier.fillMaxWidth()) {
                Text("Aggiorna aree")
            }
        }
        item { SettingsNote("Scaricare un’area attiva gli aggiornamenti automatici su reti non a consumo.") }
        item {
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
        }
        items(state.packages, key = { it.id }) { dataset ->
            SettingsGroup {
                val status = when {
                    !dataset.usable -> "Rimuovi e reimporta"
                    dataset.graphSet != null -> "Set ${dataset.graphSet}"
                    else -> "Pacchetto indipendente"
                }
                val detail = listOfNotNull(
                    status,
                    "${dataset.sourceDate} · ${dataset.bytes / (1024 * 1024)} MB".takeIf { dataset.usable },
                ).joinToString("\n")
                SettingsRow(dataset.label, detail, trailing = {
                    TextButton(enabled = !busy, onClick = { pendingRemoval = dataset.id }) { Text("Rimuovi") }
                })
            }
        }
        if (state.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        state.message?.let { item { SettingsNote(it) } }
        item { SettingsNote("Combina le aree dello stesso set. Offline usa preferiti, coordinate o punti sulla mappa. Ricerca indirizzi, piano CNG e mappe richiedono dati separati.") }
        if (state.ready) item { SettingsNote("© OpenStreetMap contributors — ODbL 1.0") }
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
    val size = "${area.bytes / (1024 * 1024)} MB"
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
            TextButton(enabled = enabled, onClick = { onSubscribe(true) }) { Text("Scarica") }
        }
    })
}
