package org.compass.cng.ui.route

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.LocalGasStation
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Search
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.compassSemanticColors

@Composable
internal fun ConfigureRouteContent(
    searchAvailable: Boolean,
    route: RoutePreview?,
    travelMode: RouteTravelMode,
    originLatitudeInput: String,
    originLongitudeInput: String,
    destinationLatitudeInput: String,
    destinationLongitudeInput: String,
    originDisplayName: String,
    destinationDisplayName: String,
    originAttributions: List<String>,
    destinationAttributions: List<String>,
    originLocationMethod: RouteLocationMethod?,
    destinationLocationMethod: RouteLocationMethod?,
    originCurrentLocationStatus: CurrentLocationAcquisitionStatus,
    destinationCurrentLocationStatus: CurrentLocationAcquisitionStatus,
    routeInputsDirty: Boolean,
    isCalculating: Boolean,
    message: String?,
    onSearch: (RouteEndpoint) -> Unit,
    onFavorites: (RouteEndpoint) -> Unit,
    onCoordinates: (RouteEndpoint) -> Unit,
    onUseCurrentLocation: (RouteEndpoint) -> Unit,
    onTravelModeChanged: (RouteTravelMode) -> Unit,
    onApply: () -> Unit,
) {
    val originReady = originLatitudeInput.isNotBlank() &&
        originLongitudeInput.isNotBlank() &&
        (
            originLocationMethod != RouteLocationMethod.CURRENT_LOCATION ||
                originCurrentLocationStatus == CurrentLocationAcquisitionStatus.SUCCESS
            )
    val destinationReady = destinationLatitudeInput.isNotBlank() &&
        destinationLongitudeInput.isNotBlank() &&
        (
            destinationLocationMethod != RouteLocationMethod.CURRENT_LOCATION ||
                destinationCurrentLocationStatus == CurrentLocationAcquisitionStatus.SUCCESS
            )
    val endpointsReady = originReady && destinationReady
    val routeReady = endpointsReady && route != null &&
        !routeInputsDirty && !isCalculating
    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            userScrollEnabled = false,
            contentPadding = PaddingValues(
                start = 24.dp,
                top = 4.dp,
                end = 24.dp,
                bottom = 84.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Modalità di viaggio", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RouteTravelMode.entries.forEach { mode ->
                            val content: @Composable RowScope.() -> Unit = {
                                Icon(mode.icon, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(mode.label, maxLines = 1)
                            }
                            if (travelMode == mode) {
                                CompassButton(
                                    onClick = { },
                                    modifier = Modifier.weight(1f).height(56.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    content = content,
                                )
                            } else {
                                CompassOutlinedButton(
                                    onClick = { onTravelModeChanged(mode) },
                                    modifier = Modifier.weight(1f).height(56.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    content = content,
                                )
                            }
                        }
                    }
                }
            }
            item {
                RouteEndpointSelector(
                    searchAvailable = searchAvailable,
                    title = "Partenza",
                    titleIcon = Icons.Rounded.Navigation,
                    endpoint = RouteEndpoint.ORIGIN,
                    displayName = originDisplayName,
                    attributions = originAttributions,
                    selectedMethod = originLocationMethod,
                    currentLocationStatus = originCurrentLocationStatus,
                    onSearch = onSearch,
                    onFavorites = onFavorites,
                    onCoordinates = onCoordinates,
                    onUseCurrentLocation = onUseCurrentLocation,
                )
            }
            item {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            item {
                RouteEndpointSelector(
                    searchAvailable = searchAvailable,
                    title = "Destinazione",
                    titleIcon = Icons.Rounded.LocationOn,
                    endpoint = RouteEndpoint.DESTINATION,
                    displayName = destinationDisplayName,
                    attributions = destinationAttributions,
                    selectedMethod = destinationLocationMethod,
                    currentLocationStatus = destinationCurrentLocationStatus,
                    onSearch = onSearch,
                    onFavorites = onFavorites,
                    onCoordinates = onCoordinates,
                    onUseCurrentLocation = onUseCurrentLocation,
                )
            }
            message?.let { text -> item { InlineError(text) } }
        }
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
            tonalElevation = 3.dp,
        ) {
            CompassButton(
                onClick = onApply,
                enabled = endpointsReady && !isCalculating,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                contentPadding = TRIP_COMPACT_BUTTON_PADDING,
            ) {
                if (isCalculating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(Icons.AutoMirrored.Rounded.AltRoute, contentDescription = null)
                }
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    when {
                        isCalculating -> "Calcolo percorso…"
                        routeReady -> "Ricalcola percorso"
                        else -> "Calcola percorso"
                    },
                )
            }
        }
    }
}

@Composable
internal fun RouteEndpointSelector(
    searchAvailable: Boolean,
    title: String,
    titleIcon: ImageVector,
    endpoint: RouteEndpoint,
    displayName: String,
    attributions: List<String>,
    selectedMethod: RouteLocationMethod?,
    currentLocationStatus: CurrentLocationAcquisitionStatus,
    onSearch: (RouteEndpoint) -> Unit,
    onFavorites: (RouteEndpoint) -> Unit,
    onCoordinates: (RouteEndpoint) -> Unit,
    onUseCurrentLocation: (RouteEndpoint) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Box(
                    modifier = Modifier.size(40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(titleIcon, contentDescription = null)
                }
            }
            Text(title, style = MaterialTheme.typography.titleLarge)
        }
        if (
            selectedMethod != null &&
            displayName != "Non selezionata" &&
            selectedMethod != RouteLocationMethod.CURRENT_LOCATION
        ) {
            SelectedEndpointCard(
                title = title,
                displayName = displayName,
                method = selectedMethod,
                attributions = attributions,
            )
        }
        val methods = listOf(
            RouteLocationMethod.CURRENT_LOCATION,
            RouteLocationMethod.FAVORITES,
            RouteLocationMethod.SEARCH,
            RouteLocationMethod.COORDINATES,
        )
        val choose: (RouteLocationMethod) -> Unit = { method ->
            when (method) {
                RouteLocationMethod.CURRENT_LOCATION -> onUseCurrentLocation(endpoint)
                RouteLocationMethod.SEARCH -> onSearch(endpoint)
                RouteLocationMethod.COORDINATES -> onCoordinates(endpoint)
                RouteLocationMethod.FAVORITES -> onFavorites(endpoint)
                RouteLocationMethod.FUEL_STATION -> Unit // set from the follow-mode list only
            }
        }
        methods.chunked(2).forEach { rowMethods ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rowMethods.forEach { method ->
                    val label = when (method) {
                        RouteLocationMethod.CURRENT_LOCATION -> "Posizione attuale"
                        RouteLocationMethod.FAVORITES -> "Posizioni preferite"
                        RouteLocationMethod.SEARCH -> "Ricerca"
                        RouteLocationMethod.COORDINATES -> "Selezione dalla mappa"
                        RouteLocationMethod.FUEL_STATION -> "Distributore"
                    }
                    val icon = when (method) {
                        RouteLocationMethod.CURRENT_LOCATION -> Icons.Rounded.MyLocation
                        RouteLocationMethod.FAVORITES -> Icons.Rounded.BookmarkBorder
                        RouteLocationMethod.SEARCH -> Icons.Rounded.Search
                        RouteLocationMethod.COORDINATES -> Icons.Rounded.Map
                        RouteLocationMethod.FUEL_STATION -> Icons.Rounded.LocalGasStation
                    }
                    if (method == RouteLocationMethod.CURRENT_LOCATION) {
                        CurrentLocationChoiceButton(
                            selected = method == selectedMethod,
                            status = currentLocationStatus,
                            modifier = Modifier
                                .weight(1f)
                                .height(TRIP_LOCATION_OPTION_HEIGHT),
                            onClick = { onUseCurrentLocation(endpoint) },
                        )
                    } else if (method == selectedMethod) {
                        CompassButton(
                            enabled = method != RouteLocationMethod.SEARCH || searchAvailable,
                            onClick = { choose(method) },
                            modifier = Modifier
                                .weight(1f)
                                .height(TRIP_LOCATION_OPTION_HEIGHT),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.compassSemanticColors.successContainer,
                                contentColor = MaterialTheme.compassSemanticColors.onSuccessContainer,
                            ),
                            contentPadding = TRIP_COMPACT_BUTTON_PADDING,
                        ) {
                            Icon(icon, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        CompassOutlinedButton(
                            enabled = method != RouteLocationMethod.SEARCH || searchAvailable,
                            onClick = { choose(method) },
                            modifier = Modifier
                                .weight(1f)
                                .height(TRIP_LOCATION_OPTION_HEIGHT),
                            contentPadding = TRIP_COMPACT_BUTTON_PADDING,
                        ) {
                            Icon(icon, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (rowMethods.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
internal fun CurrentLocationChoiceButton(
    selected: Boolean,
    status: CurrentLocationAcquisitionStatus,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val semanticColors = MaterialTheme.compassSemanticColors
    val active = selected || status != CurrentLocationAcquisitionStatus.IDLE
    if (active) {
        val containerColor = when (status) {
            CurrentLocationAcquisitionStatus.SUCCESS -> semanticColors.successContainer
            CurrentLocationAcquisitionStatus.FAILURE -> MaterialTheme.colorScheme.errorContainer
            CurrentLocationAcquisitionStatus.ACQUIRING ->
                MaterialTheme.colorScheme.secondaryContainer
            CurrentLocationAcquisitionStatus.IDLE -> MaterialTheme.colorScheme.primaryContainer
        }
        val contentColor = when (status) {
            CurrentLocationAcquisitionStatus.SUCCESS -> semanticColors.onSuccessContainer
            CurrentLocationAcquisitionStatus.FAILURE -> MaterialTheme.colorScheme.onErrorContainer
            CurrentLocationAcquisitionStatus.ACQUIRING ->
                MaterialTheme.colorScheme.onSecondaryContainer
            CurrentLocationAcquisitionStatus.IDLE -> MaterialTheme.colorScheme.onPrimaryContainer
        }
        CompassButton(
            onClick = onClick,
            modifier = modifier,
            colors = ButtonDefaults.buttonColors(
                containerColor = containerColor,
                contentColor = contentColor,
            ),
            contentPadding = TRIP_COMPACT_BUTTON_PADDING,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(Icons.Rounded.MyLocation, contentDescription = null)
                Text(
                    "Posizione attuale",
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                when (status) {
                    CurrentLocationAcquisitionStatus.ACQUIRING -> CircularProgressIndicator(
                        modifier = Modifier.size(17.dp),
                        strokeWidth = 2.dp,
                        color = contentColor,
                    )
                    CurrentLocationAcquisitionStatus.SUCCESS -> Text(
                        "✓",
                        fontWeight = FontWeight.Bold,
                    )
                    CurrentLocationAcquisitionStatus.FAILURE -> Text(
                        "✕",
                        fontWeight = FontWeight.Bold,
                    )
                    CurrentLocationAcquisitionStatus.IDLE -> Unit
                }
            }
        }
    } else {
        CompassOutlinedButton(
            onClick = onClick,
            modifier = modifier,
            contentPadding = TRIP_COMPACT_BUTTON_PADDING,
        ) {
            Icon(Icons.Rounded.MyLocation, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Posizione attuale", maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Makes an already chosen endpoint unmistakable: check mark, name and how it was chosen. */
@Composable
internal fun SelectedEndpointCard(
    title: String,
    displayName: String,
    method: RouteLocationMethod,
    attributions: List<String>,
) {
    val colors = MaterialTheme.compassSemanticColors
    val source = when (method) {
        RouteLocationMethod.FUEL_STATION -> "Distributore selezionato"
        RouteLocationMethod.FAVORITES -> "Dalle posizioni preferite"
        RouteLocationMethod.SEARCH -> attributions.takeIf { it.isNotEmpty() }
            ?.let { "Risultato fornito da ${it.joinToString()}" } ?: "Dalla ricerca"
        RouteLocationMethod.COORDINATES -> "Dalla mappa"
        RouteLocationMethod.CURRENT_LOCATION -> "Posizione attuale"
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = "$title impostata: $displayName" },
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.successContainer,
        contentColor = colors.onSuccessContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                if (method == RouteLocationMethod.FUEL_STATION) Icons.Rounded.LocalGasStation
                else Icons.Rounded.CheckCircle,
                contentDescription = null,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(source, style = MaterialTheme.typography.labelMedium)
            }
            Icon(Icons.Rounded.Check, contentDescription = null)
        }
    }
}
