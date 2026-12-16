package org.compass.cng.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import org.compass.cng.CompassApplication
import org.compass.cng.diagnostics.DiagnosticSession
import org.compass.cng.ui.theme.CompassTextButton

@Composable
internal fun DiagnosticsSettings() {
    val context = LocalContext.current
    val logs = (context.applicationContext as CompassApplication).container.diagnostics
    val scope = rememberCoroutineScope()
    val sessions by produceState<List<DiagnosticSession>?>(null, logs) { value = logs.sessions() }
    var feedback by remember { mutableStateOf<String?>(null) }

    SettingsGroup {
        SettingsRow("Log per sessione", "Eventi tecnici salvati in locale")
        sessions?.forEach { session ->
            SettingsDivider()
            SettingsRow(
                if (session.current) "Sessione corrente" else "Sessione precedente",
                session.startedAt.replace('T', ' ').substringBefore('.') + " UTC",
                trailing = {
                    CompassTextButton(onClick = {
                        scope.launch {
                            val text = logs.text(session.id)
                            feedback = if (text.isNullOrBlank()) {
                                "Log della sessione non disponibile"
                            } else {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                clipboard.setPrimaryClip(ClipData.newPlainText("Log Compass", text))
                                "Log copiato"
                            }
                        }
                    }) { Text("Copia log") }
                },
            )
        }
        if (sessions?.isEmpty() == true) SettingsNote("Nessuna sessione registrata")
    }
    feedback?.let { SettingsNote(it) }
}
