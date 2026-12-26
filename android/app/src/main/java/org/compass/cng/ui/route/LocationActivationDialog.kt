package org.compass.cng.ui.route

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassTextButton

/** Offers the system location settings when the current position is requested with location off. */
@Composable
internal fun LocationActivationDialog(onActivate: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Attivare la geolocalizzazione?") },
        text = {
            Text(
                "La posizione del dispositivo è disattivata. Attivala nelle impostazioni e torna " +
                    "a Compass per usare la posizione attuale.",
            )
        },
        confirmButton = { CompassButton(onClick = onActivate) { Text("Attiva") } },
        dismissButton = { CompassTextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}
