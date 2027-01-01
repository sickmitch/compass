package com.dromav.app.ui.route

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.dromav.app.ui.theme.DromavDialogActions

/** Offers the system location settings when the current position is requested with location off. */
@Composable
internal fun LocationActivationDialog(onActivate: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Attivare la geolocalizzazione?") },
        text = {
            Text(
                "La posizione del dispositivo è disattivata. Attivala nelle impostazioni e torna " +
                    "a Dromav per usare la posizione attuale.",
            )
        },
        confirmButton = { DromavDialogActions("Attiva", onActivate, "Annulla", onDismiss) },
    )
}
