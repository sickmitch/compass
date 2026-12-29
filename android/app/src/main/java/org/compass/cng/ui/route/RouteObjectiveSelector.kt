package org.compass.cng.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.compass.cng.domain.model.RouteObjective

internal const val ROUTE_OBJECTIVE_UNSUPPORTED_MESSAGE =
    "Il server non supporta ancora questo criterio, quindi il percorso è calcolato per durata. " +
        "Aggiorna il backend alla versione 0.16.0."

internal val RouteObjective.label: String
    get() = when (this) {
        RouteObjective.TIME -> "Durata"
        RouteObjective.DISTANCE -> "Distanza"
        RouteObjective.CONSUMPTION -> "Consumi"
    }

internal val RouteObjective.explanation: String
    get() = when (this) {
        RouteObjective.TIME -> "Il percorso più rapido, senza considerare il traffico."
        RouteObjective.DISTANCE -> "Meno chilometri, anche se il viaggio dura di più."
        RouteObjective.CONSUMPTION ->
            "Consumi stimati più bassi con un aumento contenuto della durata. " +
                "La stima vale per un’auto media e non considera le salite."
    }

/** What car routes minimize: used by the trip preview and by the settings. */
@Composable
internal fun RouteObjectiveSelector(
    selected: RouteObjective,
    onSelect: (RouteObjective) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            RouteObjective.entries.forEachIndexed { index, objective ->
                SegmentedButton(
                    selected = selected == objective,
                    onClick = { if (selected != objective) onSelect(objective) },
                    shape = SegmentedButtonDefaults.itemShape(index, RouteObjective.entries.size),
                    icon = {},
                ) {
                    Text(objective.label, maxLines = 1)
                }
            }
        }
        Text(
            selected.explanation,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
