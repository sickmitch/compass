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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LocationCity
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import org.compass.cng.ui.theme.CompassButtonProgress
import org.compass.cng.ui.theme.CompassIconBadge
import org.compass.cng.ui.theme.CompassNotice
import org.compass.cng.ui.theme.CompassPaddedCard
import org.compass.cng.ui.theme.CompassScreenPadding
import org.compass.cng.ui.theme.CompassSectionHeader
import org.compass.cng.ui.theme.CompassTitleBlock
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
    offlineSearch: Boolean = false,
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
        message != OFFLINE_PLACE_SEARCH_EMPTY_MESSAGE &&
        message != OFFLINE_ALONG_ROUTE_SEARCH_MESSAGE &&
        pendingResolvedDestination == null
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = CompassScreenPadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "search-form") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!searchAvailable) {
                    CompassNotice(PLACE_SEARCH_OFFLINE_MESSAGE, icon = Icons.Rounded.CloudOff)
                } else if (offlineSearch) {
                    CompassNotice(OFFLINE_PLACE_SEARCH_NOTICE, icon = Icons.Rounded.CloudOff)
                }
                if (offlineSearch) {
                    CompassTitleBlock(
                        "Via o località",
                        "Scrivi la via e, se serve, il comune: Via Roma Treviso.",
                    )
                } else CompassTitleBlock(
                    if (target == RouteEndpoint.INTERMEDIATE_STOP) {
                        "Cerca lungo il percorso"
                    } else {
                        "Indirizzo, città, attività o POI"
                    },
                    "Per un indirizzo separa il civico con una virgola: " +
                        "Via Cappafredda, 12, Roverchiara.",
                )
                OutlinedTextField(
                    enabled = searchAvailable,
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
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
                            when {
                                offlineSearch -> "es. Via Roma Treviso"
                                target == RouteEndpoint.INTERMEDIATE_STOP -> "es. farmacia"
                                else -> "es. Via Cappafredda, 12, Roverchiara"
                            }
                        )
                    },
                    shape = MaterialTheme.shapes.medium,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { if (canSearch) onSearch() }),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                CompassButton(
                    onClick = onSearch,
                    enabled = canSearch,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isBusy) CompassButtonProgress(MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (isBusy) "Attendi…" else "Cerca")
                }
                if (isBusy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                message?.takeIf { searchAvailable || it != PLACE_SEARCH_OFFLINE_MESSAGE }?.let {
                    if (isRecoverableError) {
                        InlineError(it)
                        CompassOutlinedButton(
                            onClick = onSearch,
                            enabled = canSearch,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Riprova")
                        }
                    } else {
                        CompassNotice(it)
                    }
                }
                pendingResolvedDestination?.let { resolved ->
                    CompassPaddedCard {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CompassIconBadge(Icons.Rounded.LocationOn)
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Destinazione disponibile solo come coordinate",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "${resolved.navigationTarget.location.latitude}, " +
                                        "${resolved.navigationTarget.location.longitude}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        CompassButton(
                            onClick = onConfirmCoordinateOnly,
                            enabled = searchAvailable,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Usa queste coordinate")
                        }
                    }
                }
                if (results.isNotEmpty()) {
                    CompassSectionHeader(
                        "Risultati",
                        if (results.all { it.provider == OFFLINE_PLACE_PROVIDER }) {
                            "Dati offline $OFFLINE_PLACE_ATTRIBUTION"
                        } else {
                            "Risultati forniti da Google Maps"
                        },
                    )
                }
            }
        }
        val (placeCards, textResults) = results.partition(DestinationSuggestion::needsPlaceCard)
        if (placeCards.isNotEmpty()) {
            // One item: a recycled card would load, and be billed, again on every scroll.
            item(key = "place-cards") {
                PlaceCards(
                    results = placeCards,
                    target = target,
                    enabled = searchAvailable && !isBusy,
                    canLoadMore = canLoadMore,
                    onSelect = onSelect,
                    onLoadMore = onLoadMore,
                )
            }
        }
        itemsIndexed(textResults, key = { _, result -> result.id }) { _, result ->
            Surface(
                onClick = { onSelect(result) },
                enabled = searchAvailable && !isBusy,
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    CompassIconBadge(
                        when (result.kind) {
                            DestinationKind.ADDRESS -> Icons.Rounded.Home
                            DestinationKind.LOCALITY -> Icons.Rounded.LocationCity
                            DestinationKind.BUSINESS -> Icons.Rounded.Storefront
                            DestinationKind.UNKNOWN -> Icons.Rounded.Place
                        },
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(result.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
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
                        val details = resultDetails(result, target)
                        if (details.isNotEmpty()) {
                            Text(
                                details.joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            result.attribution,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (canLoadMore && placeCards.isEmpty()) {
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

internal fun resultDetails(result: DestinationSuggestion, target: RouteEndpoint): List<String> = buildList {
    result.distanceMeters?.let { distance ->
        add("${formatDistance(distance.toDouble())} in linea d'aria")
    }
    result.marginalAddedDurationSeconds?.let { seconds ->
        add(
            buildString {
                append("Tempo aggiunto ")
                append(formatAddedDuration(seconds))
                if (result.withinTimeBudget == false) {
                    append(" · oltre il limite")
                }
            },
        )
    }
    if (
        target == RouteEndpoint.INTERMEDIATE_STOP &&
        result.searchIntent in setOf("specific", "ambiguous") &&
        result.withinTimeBudget == null
    ) {
        add("Deviazione da verificare nell'anteprima")
    }
}
