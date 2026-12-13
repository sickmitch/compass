package org.compass.cng.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import org.compass.cng.CompassApplication

@Composable
internal fun VoiceSettings() {
    val context = LocalContext.current
    val controller = (context.applicationContext as? CompassApplication)?.container?.voiceSearch ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by controller.state.collectAsStateWithLifecycle()
    fun hasPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(hasPermission()) }
    var consent by remember { mutableStateOf(false) }
    var licensesVisible by remember { mutableStateOf(false) }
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
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Ricerca vocale", style = MaterialTheme.typography.titleLarge)
        Text("La voce viene trascritta sul telefono. La ricerca di luoghi esterni richiede una connessione.")
        Text("Compass usa il microfono del telefono anche con auricolari Bluetooth.")
        Text("Modello italiano FastConformer INT8", style = MaterialTheme.typography.titleMedium)
        Text(if (state.hasModel) "Modello installato" else "Download di circa 174 MB")
        if (state.hasLegacyModel && !state.hasModel) Text("È presente il modello precedente.")
        if (state.message.isNotBlank()) Text(state.message)
        if (state.busy) {
            val percent = state.downloadPercent
            if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                Text("Download: $percent%")
                TextButton(onClick = controller::cancel) { Text("Annulla download") }
            }
        } else {
            if (!state.hasModel) Button(onClick = { consent = true }) { Text("Scarica modello") }
            if (state.hasModel || state.hasLegacyModel) {
                TextButton(onClick = controller::removeModel) {
                    Text(if (state.hasModel) "Rimuovi modelli scaricati" else "Rimuovi vecchio modello")
                }
            }
        }
        Text("Microfono", style = MaterialTheme.typography.titleMedium)
        Text(if (granted) "Accesso consentito" else "Accesso da consentire")
        if (!granted) Button(onClick = { permission.launch(Manifest.permission.RECORD_AUDIO) }) {
            Text("Consenti accesso")
        }
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        }) { Text("Permessi Android") }
        TextButton(onClick = { licensesVisible = true }) { Text("Licenze") }
    }
    if (consent) AlertDialog(
        onDismissRequest = { consent = false },
        title = { Text("Scaricare il modello vocale?") },
        text = { Text("Il download usa circa 174 MB da Hugging Face e GitHub e può consumare dati mobili.") },
        confirmButton = { TextButton(onClick = { consent = false; controller.download() }) { Text("Scarica") } },
        dismissButton = { TextButton(onClick = { consent = false }) { Text("Annulla") } },
    )
    if (licensesVisible) {
        val licenses by produceState("", context) {
            value = withContext(Dispatchers.IO) {
                context.assets.open("voice-licenses.txt").bufferedReader().use { it.readText() }
            }
        }
        AlertDialog(
            onDismissRequest = { licensesVisible = false },
            title = { Text("Licenze ricerca vocale") },
            text = { Text(licenses, modifier = Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { licensesVisible = false }) { Text("Chiudi") } },
        )
    }
}
