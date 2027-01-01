package com.dromav.app.ui.route

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import com.dromav.app.ui.theme.DromavTextButton

/** Favorites saved by older versions do not say whether their coordinate came from a Google search. */
@Composable
internal fun FavoriteOriginDialog(
    placeName: String,
    onFromSearch: () -> Unit,
    onOwnPoint: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Come hai salvato $placeName?") },
        text = {
            Text(
                "Google permette di conservare per 30 giorni le posizioni trovate con la ricerca. Se hai " +
                    "salvato questo luogo da una ricerca, Dromav cancella la posizione e dovrai cercarlo " +
                    "di nuovo una volta.",
            )
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                DromavTextButton(onClick = onOwnPoint) { Text("Dalla mappa o dal GPS") }
                DromavTextButton(onClick = onFromSearch) { Text("Da una ricerca") }
                DromavTextButton(onClick = onDismiss) { Text("Annulla") }
            }
        },
    )
}
