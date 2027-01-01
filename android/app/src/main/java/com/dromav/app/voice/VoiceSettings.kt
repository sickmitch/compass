package com.dromav.app.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.runtime.saveable.rememberSaveable
import com.dromav.app.ui.settings.SettingsAccordionRow
import com.dromav.app.ui.settings.SettingsExpansion
import com.dromav.app.ui.settings.SettingsDivider
import com.dromav.app.ui.settings.SettingsGroup
import com.dromav.app.ui.settings.SettingsBody
import com.dromav.app.ui.settings.SettingsNote
import com.dromav.app.ui.settings.SettingsRow
import com.dromav.app.ui.theme.DromavButton
import com.dromav.app.ui.theme.DromavTextButton
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import com.dromav.app.DromavApplication

@Composable
internal fun VoiceSettings(licensesExpanded: Boolean, onToggleLicenses: () -> Unit) {
    val context = LocalContext.current
    val controller = (context.applicationContext as? DromavApplication)?.container?.voiceSearch ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by controller.state.collectAsStateWithLifecycle()
    fun hasPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(hasPermission()) }
    var consent by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }

    LaunchedEffect(controller) {
        controller.state.first { !it.busy }
        controller.checkModel()
    }
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) granted = hasPermission()
            if (event == Lifecycle.Event.ON_STOP) controller.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.cancel()
        }
    }
    SettingsBody {
        SettingsGroup {
            SettingsRow(
                "FastConformer italiano INT8",
                when {
                    state.hasModel -> "Installato"
                    state.hasLegacyModel -> "Modello precedente presente"
                    else -> "Download · circa 174 MB"
                },
                Icons.Rounded.Memory,
            )
            state.message.takeIf { it.isNotBlank() }?.let {
                SettingsNote(it, Modifier.padding(horizontal = 12.dp))
            }
            if (state.busy) {
                val percent = state.downloadPercent
                val progressModifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                if (percent == null) LinearProgressIndicator(progressModifier)
                else {
                    LinearProgressIndicator(progress = { percent / 100f }, modifier = progressModifier)
                    SettingsNote("Download · $percent%", Modifier.padding(horizontal = 12.dp))
                    DromavTextButton(onClick = controller::cancel, modifier = Modifier.fillMaxWidth()) { Text("Annulla download") }
                }
            } else {
                if (!state.hasModel) {
                    DromavButton(onClick = { consent = true }, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        Text("Scarica modello")
                    }
                }
                if (state.hasModel || state.hasLegacyModel) {
                    DromavTextButton(onClick = controller::removeModel, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.hasModel) "Rimuovi modelli scaricati" else "Rimuovi vecchio modello")
                    }
                }
            }
        }
        SettingsGroup {
            val managePermission: () -> Unit = {
                if (granted) context.openAppPermissions()
                else permission.launch(Manifest.permission.RECORD_AUDIO)
            }
            SettingsRow("Microfono", if (granted) "Accesso consentito" else "Consenti accesso",
                Icons.Rounded.Mic, onClick = managePermission)
            if (!granted) {
                DromavTextButton(onClick = { context.openAppPermissions() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Permessi Android")
                }
            }
            SettingsDivider()
            SettingsAccordionRow(
                "Licenze", "Modello e dipendenze", Icons.Rounded.Description,
                expanded = licensesExpanded, onToggle = onToggleLicenses,
            )
            SettingsExpansion(licensesExpanded) {
                VoiceLicenses()
            }
        }
        SettingsNote("Trascrizione offline tramite il microfono del telefono, anche con auricolari Bluetooth. La ricerca di luoghi esterni richiede rete.")
    }
    if (consent) AlertDialog(
        onDismissRequest = { consent = false },
        title = { Text("Scaricare il modello vocale?") },
        text = { Text("Il download usa circa 174 MB da Hugging Face e GitHub e può consumare dati mobili.") },
        confirmButton = { DromavTextButton(onClick = { consent = false; controller.download() }) { Text("Scarica") } },
        dismissButton = { DromavTextButton(onClick = { consent = false }) { Text("Annulla") } },
    )
}

private fun android.content.Context.openAppPermissions() {
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
}

@Composable
private fun VoiceLicenses() {
    val context = LocalContext.current
    val licenses by produceState<String?>(null, context) {
        value = withContext(Dispatchers.IO) {
            context.assets.open("voice-licenses.txt").bufferedReader().use { it.readText() }
        }
    }
    val text = licenses
    if (text == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else SettingsGroup {
        SelectionContainer {
            Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}
