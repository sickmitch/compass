package com.dromav.app.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LocalGasStation
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dromav.app.domain.model.RoutePreview
import com.dromav.app.domain.model.RouteTravelMode
import com.dromav.app.ui.theme.DromavBottomBar
import com.dromav.app.ui.theme.DromavButton
import com.dromav.app.ui.theme.DromavButtonProgress
import com.dromav.app.ui.theme.DromavCardDivider
import com.dromav.app.ui.theme.DromavChoiceTile
import com.dromav.app.ui.theme.DromavIconBadge
import com.dromav.app.ui.theme.DromavCard
import com.dromav.app.ui.theme.DromavScreenColumn
import com.dromav.app.ui.theme.DromavSection
import com.dromav.app.ui.theme.DromavTileGrid
import com.dromav.app.ui.theme.dromavSemanticColors

@OptIn(ExperimentalMaterial3Api::class)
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
    Column(modifier = Modifier.fillMaxSize()) {
        DromavScreenColumn(modifier = Modifier.weight(1f)) {
            DromavSection("Modalità di viaggio") {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    RouteTravelMode.entries.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = travelMode == mode,
                            onClick = { if (travelMode != mode) onTravelModeChanged(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index, RouteTravelMode.entries.size),
                            icon = {
                                SegmentedButtonDefaults.Icon(active = travelMode == mode) {
                                    Icon(
                                        mode.icon,
                                        contentDescription = null,
                                        modifier = Modifier.size(SegmentedButtonDefaults.IconSize),
                                    )
                                }
                            },
                        ) {
                            Text(mode.label, maxLines = 1)
                        }
                    }
                }
            }
            DromavSection("Itinerario") {
                DromavCard {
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
                    DromavCardDivider()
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
            }
            message?.let { text -> InlineError(text) }
        }
        DromavBottomBar {
            DromavButton(
                onClick = onApply,
                enabled = endpointsReady && !isCalculating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isCalculating) {
                    DromavButtonProgress()
                } else {
                    Icon(Icons.AutoMirrored.Rounded.AltRoute, contentDescription = null)
                    Spacer(modifier = Modifier.width(10.dp))
                }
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
    val hasNamedSelection = selectedMethod != null &&
        displayName != "Non selezionata" &&
        selectedMethod != RouteLocationMethod.CURRENT_LOCATION
    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (hasNamedSelection) {
            SelectedEndpointCard(
                title = title,
                titleIcon = titleIcon,
                displayName = displayName,
                method = requireNotNull(selectedMethod),
                attributions = attributions,
            )
        } else {
            EndpointHeading(
                title = title,
                icon = titleIcon,
                value = when {
                    selectedMethod == RouteLocationMethod.CURRENT_LOCATION &&
                        currentLocationStatus == CurrentLocationAcquisitionStatus.SUCCESS ->
                        "Posizione attuale"
                    selectedMethod == RouteLocationMethod.CURRENT_LOCATION &&
                        currentLocationStatus == CurrentLocationAcquisitionStatus.ACQUIRING ->
                        "Rilevamento della posizione…"
                    else -> "Non selezionata"
                },
            )
        }
        val methods = listOf(
            RouteLocationMethod.CURRENT_LOCATION,
            RouteLocationMethod.FAVORITES,
            RouteLocationMethod.SEARCH,
            RouteLocationMethod.COORDINATES,
        )
        DromavTileGrid(methods) { method, tileModifier ->
            if (method == RouteLocationMethod.CURRENT_LOCATION) {
                CurrentLocationChoiceButton(
                    selected = method == selectedMethod,
                    status = currentLocationStatus,
                    modifier = tileModifier,
                    onClick = { onUseCurrentLocation(endpoint) },
                )
            } else {
                DromavChoiceTile(
                    label = method.choiceLabel,
                    icon = method.choiceIcon,
                    selected = method == selectedMethod,
                    enabled = method != RouteLocationMethod.SEARCH || searchAvailable,
                    modifier = tileModifier,
                    onClick = {
                        when (method) {
                            RouteLocationMethod.SEARCH -> onSearch(endpoint)
                            RouteLocationMethod.COORDINATES -> onCoordinates(endpoint)
                            RouteLocationMethod.FAVORITES -> onFavorites(endpoint)
                            RouteLocationMethod.CURRENT_LOCATION -> onUseCurrentLocation(endpoint)
                            RouteLocationMethod.FUEL_STATION -> Unit // set from the follow-mode list only
                        }
                    },
                )
            }
        }
    }
}

private val RouteLocationMethod.choiceLabel: String
    get() = when (this) {
        RouteLocationMethod.CURRENT_LOCATION -> "Posizione attuale"
        RouteLocationMethod.FAVORITES -> "Posizioni preferite"
        RouteLocationMethod.SEARCH -> "Ricerca"
        RouteLocationMethod.COORDINATES -> "Selezione dalla mappa"
        RouteLocationMethod.FUEL_STATION -> "Distributore"
    }

private val RouteLocationMethod.choiceIcon: ImageVector
    get() = when (this) {
        RouteLocationMethod.CURRENT_LOCATION -> Icons.Rounded.MyLocation
        RouteLocationMethod.FAVORITES -> Icons.Rounded.BookmarkBorder
        RouteLocationMethod.SEARCH -> Icons.Rounded.Search
        RouteLocationMethod.COORDINATES -> Icons.Rounded.Map
        RouteLocationMethod.FUEL_STATION -> Icons.Rounded.LocalGasStation
    }

@Composable
private fun EndpointHeading(title: String, icon: ImageVector, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        DromavIconBadge(
            icon,
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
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
    val semanticColors = MaterialTheme.dromavSemanticColors
    val containerColor = when {
        !selected -> MaterialTheme.colorScheme.surfaceContainerHigh
        status == CurrentLocationAcquisitionStatus.SUCCESS -> semanticColors.successContainer
        status == CurrentLocationAcquisitionStatus.FAILURE -> MaterialTheme.colorScheme.errorContainer
        status == CurrentLocationAcquisitionStatus.ACQUIRING -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = when {
        !selected -> MaterialTheme.colorScheme.onSurface
        status == CurrentLocationAcquisitionStatus.SUCCESS -> semanticColors.onSuccessContainer
        status == CurrentLocationAcquisitionStatus.FAILURE -> MaterialTheme.colorScheme.onErrorContainer
        status == CurrentLocationAcquisitionStatus.ACQUIRING -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }
    DromavChoiceTile(
        label = "Posizione attuale",
        icon = Icons.Rounded.MyLocation,
        onClick = onClick,
        modifier = modifier,
        selected = selected,
        container = containerColor,
        contentColor = contentColor,
        trailing = when (status.takeIf { selected }) {
            CurrentLocationAcquisitionStatus.ACQUIRING -> {
                {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = contentColor,
                    )
                }
            }
            CurrentLocationAcquisitionStatus.SUCCESS -> {
                { Icon(Icons.Rounded.CheckCircle, contentDescription = "Rilevata", modifier = Modifier.size(18.dp)) }
            }
            CurrentLocationAcquisitionStatus.FAILURE -> {
                { Icon(Icons.Rounded.Close, contentDescription = "Non rilevata", modifier = Modifier.size(18.dp)) }
            }
            else -> null
        },
    )
}

/** Makes an already chosen endpoint unmistakable: check mark, name and how it was chosen. */
@Composable
internal fun SelectedEndpointCard(
    title: String,
    titleIcon: ImageVector,
    displayName: String,
    method: RouteLocationMethod,
    attributions: List<String>,
) {
    val colors = MaterialTheme.dromavSemanticColors
    val source = when (method) {
        RouteLocationMethod.FUEL_STATION -> "Distributore selezionato"
        RouteLocationMethod.FAVORITES -> "Dalle posizioni preferite"
        RouteLocationMethod.SEARCH -> attributions.takeIf { it.isNotEmpty() }
            ?.let { "Risultato fornito da ${it.joinToString()}" } ?: "Dalla ricerca"
        RouteLocationMethod.COORDINATES -> "Dalla mappa"
        RouteLocationMethod.CURRENT_LOCATION -> "Posizione attuale"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = "$title impostata: $displayName" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        DromavIconBadge(
            if (method == RouteLocationMethod.FUEL_STATION) Icons.Rounded.LocalGasStation else titleIcon,
            container = colors.successContainer,
            content = colors.onSuccessContainer,
        )
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                displayName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                source,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = colors.success)
    }
}
