package org.compass.cng.ui.route

import androidx.compose.material.icons.rounded.Search
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import org.compass.cng.BuildConfig
import org.compass.cng.domain.model.DestinationKind
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.domain.model.ResolvedDestination
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassTextButton

@Composable
internal fun DestinationSearchContent(
    searchAvailable: Boolean,
    target: RouteEndpoint,
    query: String,
    results: List<DestinationSuggestion>,
    isSearching: Boolean,
    isResolving: Boolean,
    message: String?,
    pendingResolvedDestination: ResolvedDestination?,
    canLoadMore: Boolean,
    onQueryChanged: (String) -> Unit,
    onVoiceQuery: (String) -> Unit,
    showVoiceControl: Boolean,
    voiceSnackbar: SnackbarHostState,
    onOpenVoiceSettings: () -> Unit,
    onSearch: () -> Unit,
    onSelect: (DestinationSuggestion) -> Unit,
    onLoadMore: () -> Unit,
    onConfirmCoordinateOnly: () -> Unit,
) {
    var input by remember { mutableStateOf(TextFieldValue(query)) }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(searchAvailable) {
        if (!searchAvailable) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    LaunchedEffect(query) {
        if (query != input.text && input.composition == null) {
            input = TextFieldValue(query)
        }
    }
    LaunchedEffect(results, isSearching, isResolving) {
        if (results.isNotEmpty() && !isSearching && !isResolving) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    val isBusy = isSearching || isResolving
    val canSearch = searchAvailable && query.count { !it.isWhitespace() } >= BuildConfig.DESTINATION_SEARCH_MIN_CHARS &&
        !isBusy
    val emptyMessage = if (target == RouteEndpoint.INTERMEDIATE_STOP) {
        "Nessun risultato trovato lungo questo percorso."
    } else {
        "Nessun luogo trovato."
    }
    val isRecoverableError = message != null &&
        !message.startsWith("Digita almeno") &&
        message != emptyMessage &&
        message != "Calcola prima un percorso." &&
        pendingResolvedDestination == null
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            if (!searchAvailable) {
                Text(PLACE_SEARCH_OFFLINE_MESSAGE, style = MaterialTheme.typography.bodyMedium)
                Spacer(modifier = Modifier.height(8.dp))
            }
            Text(
                if (target == RouteEndpoint.INTERMEDIATE_STOP) {
                    "Cerca lungo il percorso"
                } else {
                    "Indirizzo, città, attività o POI"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                enabled = searchAvailable,
                trailingIcon = {
                    if (searchAvailable && showVoiceControl) key(target, input.text) {
                        org.compass.cng.voice.VoiceSearchButton(
                            enabled = !isResolving,
                            onQuery = { spoken ->
                                input = input.copy(composition = null)
                                onVoiceQuery(spoken)
                            },
                            onNotice = { text, settings ->
                                val action = if (settings) "Impostazioni" else null
                                if (voiceSnackbar.showSnackbar(text, actionLabel = action, withDismissAction = true) ==
                                    SnackbarResult.ActionPerformed) onOpenVoiceSettings()
                            },
                        )
                    }
                },
                value = input,
                onValueChange = { value ->
                    input = value
                    if (value.composition == null) onQueryChanged(value.text)
                },
                label = {
                    Text(
                        when (target) {
                            RouteEndpoint.ORIGIN -> "Partenza"
                            RouteEndpoint.INTERMEDIATE_STOP -> "Cerca lungo il percorso"
                            RouteEndpoint.DESTINATION -> "Destinazione"
                        },
                    )
                },
                placeholder = {
                    Text(
                        if (target == RouteEndpoint.INTERMEDIATE_STOP) "es. farmacia"
                        else "es. Via Cappafredda, 12, Roverchiara"
                    )
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (canSearch) onSearch() }),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Per un indirizzo separa il civico con una virgola: " +
                    "Via Cappafredda, 12, Roverchiara.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
            Spacer(modifier = Modifier.height(8.dp))
            CompassButton(
                onClick = onSearch,
                enabled = canSearch,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (isBusy) "Attendi…" else "Cerca")
            }
            if (isBusy) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            message?.takeIf { searchAvailable || it != PLACE_SEARCH_OFFLINE_MESSAGE }?.let {
                Spacer(modifier = Modifier.height(8.dp))
                if (isRecoverableError) {
                    InlineError(it)
                    CompassTextButton(onClick = onSearch, enabled = canSearch) {
                        Text("Riprova")
                    }
                } else {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (results.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text("Risultati forniti da Google Maps", style = MaterialTheme.typography.labelMedium)
            }
            pendingResolvedDestination?.let { resolved ->
                Spacer(modifier = Modifier.height(10.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Destinazione disponibile solo come coordinate")
                        Text(
                            "${resolved.navigationTarget.location.latitude}, " +
                                "${resolved.navigationTarget.location.longitude}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        CompassButton(onClick = onConfirmCoordinateOnly, enabled = searchAvailable) {
                            Text("Usa queste coordinate")
                        }
                    }
                }
            }
        }
        itemsIndexed(results, key = { _, result -> result.id }) { _, result ->
            Card(
                onClick = { onSelect(result) },
                enabled = searchAvailable && !isBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1.15f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(result.title, fontWeight = FontWeight.SemiBold)
                        result.subtitle?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            when (result.kind) {
                                DestinationKind.ADDRESS -> "Indirizzo"
                                DestinationKind.LOCALITY -> "Città o località"
                                DestinationKind.BUSINESS -> "Attività"
                                DestinationKind.UNKNOWN -> "Risultato"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Column(
                        modifier = Modifier.weight(0.85f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        horizontalAlignment = Alignment.End,
                    ) {
                        result.distanceMeters?.let { distance ->
                            Text(
                                "${formatDistance(distance.toDouble())} in linea d'aria",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        result.marginalAddedDurationSeconds?.let { seconds ->
                            Text(
                                buildString {
                                    append("Tempo aggiunto ")
                                    append(formatAddedDuration(seconds))
                                    if (result.withinTimeBudget == false) {
                                        append(" · oltre il limite")
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (
                            target == RouteEndpoint.INTERMEDIATE_STOP &&
                            result.searchIntent in setOf("specific", "ambiguous") &&
                            result.withinTimeBudget == null
                        ) {
                            Text(
                                "Deviazione da verificare nell'anteprima",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            result.attribution,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (canLoadMore) {
            item {
                CompassOutlinedButton(
                    onClick = onLoadMore,
                    enabled = searchAvailable && !isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Carica altri risultati")
                }
            }
        }
    }
}
