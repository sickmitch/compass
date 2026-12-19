package org.compass.cng.ui.route

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.AddLocationAlt
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.compass.cng.BuildConfig
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.navigation.NavigationRoute
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.navigation.NavigationRouteSource
import org.compass.cng.navigation.NavigationState
import org.compass.cng.ui.map.RouteMap
import org.compass.cng.ui.map.RoutePointPickerMap
import org.compass.cng.R
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassTextButton
import org.compass.cng.ui.theme.compassSemanticColors

@Composable
internal fun PreviewContent(
    cngAvailable: Boolean,
    route: RoutePreview,
    onStartNavigation: () -> Unit,
    onEditRoute: () -> Unit,
    onExtendedPlanning: () -> Unit,
    onAddIntermediateStops: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        RouteMap(
            route = route,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
                Text(
                    "Personalizza il viaggio",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                RouteSummary(route = route, modifier = Modifier.fillMaxWidth())
                Text(
                    if (cngAvailable) "Scegli una modalità. La mappa e il riepilogo si aggiorneranno senza perdere partenza e destinazione."
                    else "Il piano automatico delle soste richiede una connessione. Puoi aggiungere tappe con le aree offline.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CompassOutlinedButton(
                        onClick = onEditRoute,
                        modifier = Modifier.weight(1f).height(62.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.AltRoute, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Cambia percorso", maxLines = 2)
                    }
                    CompassOutlinedButton(
                        onClick = onAddIntermediateStops,
                        modifier = Modifier.weight(1f).height(62.dp),
                    ) {
                        Icon(Icons.Rounded.AddLocationAlt, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Aggiungi tappe", maxLines = 2)
                    }
                }
                if (route.travelMode == RouteTravelMode.DRIVING) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CompassOutlinedButton(
                            onClick = onExtendedPlanning,
                            enabled = cngAvailable,
                            modifier = Modifier.weight(1f).height(62.dp),
                        ) {
                            Icon(Icons.Rounded.Tune, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Piano ${LocalPlanningFuel.current.abbreviation}")
                        }
                        CompassButton(
                            onClick = onStartNavigation,
                            modifier = Modifier.weight(1f).height(62.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.AltRoute, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Percorso diretto", maxLines = 2)
                        }
                    }
                } else {
                    CompassButton(
                        onClick = onStartNavigation,
                        modifier = Modifier.fillMaxWidth().height(62.dp),
                    ) {
                        Icon(route.travelMode.icon, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Avvia navigazione ${route.travelMode.navigationLabel}")
                    }
                }
        }
    }
}

@Composable
internal fun IntermediateStopPreviewContent(
    directRoute: RoutePreview,
    candidateRoute: RouteWithIntermediateStops,
    highlightedStop: Coordinate,
    onChoose: () -> Unit,
    onChange: () -> Unit,
) {
    val preview = candidateRoute.asRoutePreview()
    val addedDistanceMeters =
        (candidateRoute.distanceMeters - directRoute.distanceMeters).coerceAtLeast(0.0)
    val addedDurationSeconds =
        (candidateRoute.durationSeconds - directRoute.durationSeconds).coerceAtLeast(0.0)
    Column(modifier = Modifier.fillMaxSize()) {
        RouteMap(
            route = preview,
            intermediateStops = candidateRoute.stops,
            highlightedIntermediateStop = highlightedStop,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Tappa proposta",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Il punto evidenziato verrà inserito tra partenza e destinazione.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    SummaryValue("Percorso", formatDistance(candidateRoute.distanceMeters))
                    SummaryValue("Deviazione", "+${formatDistance(addedDistanceMeters)}")
                    SummaryValue("Tempo", formatAddedDuration(addedDurationSeconds))
                }
                CompassButton(onClick = onChoose, modifier = Modifier.fillMaxWidth()) {
                    Text("Scegli")
                }
                CompassTextButton(onClick = onChange, modifier = Modifier.fillMaxWidth()) {
                    Text("Cambia risultato")
                }
            }
        }
    }
}

@Composable
internal fun MapPointPickerContent(
    target: RouteEndpoint,
    coordinate: Coordinate,
    isCalculating: Boolean,
    message: String?,
    onCoordinateSelected: (Coordinate) -> Unit,
    onChoose: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        RoutePointPickerMap(
            initialCoordinate = coordinate,
            selectedCoordinate = coordinate,
            onCoordinateSelected = onCoordinateSelected,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    when (target) {
                        RouteEndpoint.ORIGIN -> "Partenza sulla mappa"
                        RouteEndpoint.INTERMEDIATE_STOP -> "Tappa sulla mappa"
                        RouteEndpoint.DESTINATION -> "Destinazione sulla mappa"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Tocca la mappa per spostare il punto.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "%.6f, %.6f".format(Locale.US, coordinate.latitude, coordinate.longitude),
                    style = MaterialTheme.typography.labelMedium,
                )
                message?.let { InlineError(it) }
                CompassButton(
                    onClick = onChoose,
                    enabled = !isCalculating,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isCalculating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(if (isCalculating) "Ricalcolo percorso…" else "Scegli")
                }
            }
        }
    }
}

@Composable
internal fun IntermediateStopsContent(
    searchAvailable: Boolean,
    cngAvailable: Boolean,
    predictiveAvailable: Boolean,
    route: RoutePreview,
    stops: List<PlannedIntermediateStop>,
    mode: IntermediateStopsMode,
    editingStopId: String?,
    isCalculating: Boolean,
    message: String?,
    onFavorites: () -> Unit,
    onSearch: () -> Unit,
    onMapSelection: () -> Unit,
    onCngStop: () -> Unit,
    onMove: (Int, Int) -> Unit,
    onEdit: (String) -> Unit,
    onCancelEdit: () -> Unit,
    onStartAdding: () -> Unit,
    onDelete: (String) -> Unit,
    onCalculate: () -> Unit,
) {
    var addControlsExpanded by rememberSaveable(stops.isEmpty()) {
        mutableStateOf(stops.isEmpty())
    }
    val listState = rememberLazyListState()
    val editingStop = stops.firstOrNull { it.id == editingStopId }
    LaunchedEffect(editingStopId) {
        if (editingStopId != null) {
            addControlsExpanded = true
            listState.animateScrollToItem(stops.size + 1)
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        RouteMap(
            route = route,
            intermediateStops = stops.map { it.location },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 500.dp),
        ) {
            if (stops.isNotEmpty()) {
                item {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            "Tappe del viaggio",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "Tieni premuta una tappa e trascinala per cambiarne l’ordine.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            itemsIndexed(stops, key = { _, stop -> stop.id }) { index, stop ->
            var accumulatedDrag by remember(stop.id) { mutableStateOf(0f) }
            var isDragging by remember(stop.id) { mutableStateOf(false) }
            val cardColor by animateColorAsState(
                targetValue = if (isDragging || stop.id == editingStopId) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                label = "stop-card-color",
            )
            val elevation by animateDpAsState(
                targetValue = if (isDragging) 10.dp else 0.dp,
                label = "stop-card-elevation",
            )
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 5.dp)
                    .pointerInput(stop.id, index, stops.size) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { isDragging = true },
                            onDragEnd = {
                                accumulatedDrag = 0f
                                isDragging = false
                            },
                            onDragCancel = {
                                accumulatedDrag = 0f
                                isDragging = false
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                accumulatedDrag += dragAmount.y
                                val threshold = 56.dp.toPx()
                                when {
                                    accumulatedDrag > threshold && index < stops.lastIndex -> {
                                        onMove(index, index + 1)
                                        accumulatedDrag = 0f
                                    }
                                    accumulatedDrag < -threshold && index > 0 -> {
                                        onMove(index, index - 1)
                                        accumulatedDrag = 0f
                                    }
                                }
                            },
                        )
                    },
                colors = CardDefaults.cardColors(containerColor = cardColor),
                elevation = CardDefaults.cardElevation(defaultElevation = elevation),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Text(
                            "${index + 1}",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (stop.isCng) "Sosta ${LocalPlanningFuel.current.abbreviation} ${index + 1}" else "Tappa ${index + 1}",
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stop.privateDisplayName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        stop.cngStop?.let { cng ->
                            Text(
                                "Sosta prevista ${cng.dwellTimeSeconds / 60} min",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    CompassTextButton(onClick = { onEdit(stop.id) }) { Text("Modifica") }
                    CompassTextButton(onClick = { onDelete(stop.id) }) { Text("Elimina") }
                }
            }
        }
        item {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AnimatedVisibility(visible = editingStop != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "Modifica ${editingStop?.privateDisplayName.orEmpty()}: " +
                                    "scegli il nuovo punto.",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            CompassTextButton(onClick = onCancelEdit) { Text("Annulla") }
                        }
                    }
                }
                if (editingStop == null) {
                    if (stops.isNotEmpty()) {
                        CompassOutlinedButton(
                            onClick = {
                                if (addControlsExpanded) {
                                    addControlsExpanded = false
                                } else {
                                    onStartAdding()
                                    addControlsExpanded = true
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Aggiungi tappa")
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(
                                imageVector = if (addControlsExpanded) {
                                    Icons.Rounded.ExpandLess
                                } else {
                                    Icons.Rounded.ExpandMore
                                },
                                contentDescription = if (addControlsExpanded) {
                                    "Comprimi opzioni"
                                } else {
                                    "Espandi opzioni"
                                },
                            )
                        }
                    } else {
                        Text("Aggiungi tappa", fontWeight = FontWeight.SemiBold)
                    }
                }
                AnimatedVisibility(
                    visible = editingStop != null || stops.isEmpty() || addControlsExpanded,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        intermediateStopActionRows(
                            mode = mode,
                            supportsCng = route.travelMode == RouteTravelMode.DRIVING,
                        ).forEach { actions ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                actions.forEach { action ->
                                    val onClick = when (action) {
                                        IntermediateStopAddAction.FAVORITES -> onFavorites
                                        IntermediateStopAddAction.SEARCH -> onSearch
                                        IntermediateStopAddAction.MAP -> onMapSelection
                                        IntermediateStopAddAction.CNG -> onCngStop
                                    }
                                    CompassOutlinedButton(
                                        onClick = onClick,
                                        enabled = when (action) {
                                            IntermediateStopAddAction.CNG -> cngAvailable
                                            IntermediateStopAddAction.SEARCH -> searchAvailable
                                            else -> true
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(INTERMEDIATE_STOP_ACTION_HEIGHT),
                                    ) {
                                        Text(
                                            if (action == IntermediateStopAddAction.CNG)
                                                stringResource(R.string.fuel_stop, LocalPlanningFuel.current.abbreviation)
                                            else action.label,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (actions.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
                message?.let { InlineError(it) }
                CompassButton(
                    onClick = onCalculate,
                    enabled = (stops.isNotEmpty() || mode == IntermediateStopsMode.CNG_PLAN) &&
                        !isCalculating && (mode != IntermediateStopsMode.CNG_PLAN || predictiveAvailable),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isCalculating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        if (isCalculating) {
                            if (mode == IntermediateStopsMode.CNG_PLAN) {
                                "Calcolo piano…"
                            } else {
                                "Calcolo percorso…"
                            }
                        } else if (mode == IntermediateStopsMode.CNG_PLAN) {
                            "Calcola piano"
                        } else {
                            "Calcola percorso"
                        },
                    )
                }
            }
        }
    }
}

}


@Composable
internal fun NavigationPreviewContent(
    cngAvailable: Boolean,
    route: NavigationRoute,
    state: NavigationState,
    destinationLabel: String,
    plannedIntermediateStops: List<PlannedIntermediateStop>,
    message: String?,
    onStartNavigation: () -> Unit,
    onStartNavigationReplay: () -> Unit,
    onRequestRouteUpdate: () -> Unit,
    onRemoveNextStop: () -> Unit,
    onAddStop: () -> Unit,
    onSimulateOffRoute: () -> Unit,
    onReplaceUnavailableFuelStop: () -> Unit,
    onVoiceGuidanceEnabledChange: (Boolean) -> Unit,
    onCompleteFuelStop: () -> Unit,
    onCompleteIntermediateStop: () -> Unit,
    onEditEndpoints: () -> Unit,
    onEditIntermediateStop: (String) -> Unit,
    onDeleteIntermediateStop: (String) -> Unit,
    onEditCngPlan: () -> Unit,
    onDeleteCngStop: (String) -> Unit,
    onStopNavigation: () -> Unit,
    onOpenOptions: () -> Unit,
    onSaveParking: () -> Unit,
) {
    if (state.phase != NavigationPhase.ROUTE_PREVIEW) {
        ActiveNavigationScreen(
            cngAvailable = cngAvailable,
            state = state,
            onRequestRouteUpdate = onRequestRouteUpdate,
            onRemoveNextStop = onRemoveNextStop,
            onAddStop = onAddStop,
            onSimulateOffRoute = onSimulateOffRoute,
            onReplaceUnavailableFuelStop = onReplaceUnavailableFuelStop,
            onVoiceGuidanceEnabledChange = onVoiceGuidanceEnabledChange,
            onCompleteFuelStop = onCompleteFuelStop,
            onCompleteIntermediateStop = onCompleteIntermediateStop,
            onStopNavigation = onStopNavigation,
            onOpenOptions = onOpenOptions,
            onSaveParking = onSaveParking,
        )
        return
    }
    val preview = route.asRoutePreview()
    var showDeveloperTools by rememberSaveable { mutableStateOf(false) }
    var editSummary by rememberSaveable { mutableStateOf(false) }
    var selectedEditItem by rememberSaveable { mutableStateOf<String?>(null) }
    val ordinaryPlannedStops = ordinaryStopsForSummary(plannedIntermediateStops)
    val totalStopCount = route.fuelStops.size + route.intermediateStops.size
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            RouteMap(
                route = preview,
                cngStops = route.fuelStops.map { it.location },
                intermediateStops = route.intermediateStops.map { it.location },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp),
            )
        }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Riepilogo viaggio",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Destinazione",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        destinationLabel,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SummaryValue("Distanza", formatDistance(route.totalDistanceMeters))
                        if (route.travelMode != RouteTravelMode.DRIVING) {
                            SummaryValue(
                                if (route.travelMode == RouteTravelMode.WALKING) "Cammino" else "Pedalata",
                                formatDuration(route.drivingDurationSeconds),
                            )
                        }
                        SummaryValue("Totale", formatDuration(route.totalTripDurationSeconds))
                    }
                    if (route.travelMode != RouteTravelMode.DRIVING) {
                        Text("Percorso ${route.travelMode.navigationLabel}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (
                        route.fuelStops.isNotEmpty() &&
                        state.routeSource == NavigationRouteSource.CACHE
                    ) {
                        Text(
                            "Prezzi e orari dei distributori potrebbero non essere aggiornati.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.compassSemanticColors.onWarningContainer,
                        )
                    }
                    if (totalStopCount > 0) {
                        Text(
                            formatTripStopSummary(
                                totalStopCount = totalStopCount,
                                cngStopCount = route.fuelStops.size,
                                ordinaryStopCount = route.intermediateStops.size,
                                fuel = LocalPlanningFuel.current,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    route.gasolineFallback?.let { fallback ->
                        Text(
                            "Fallback benzina · uso stimato fino a " +
                                formatKilometers(fallback.requiredGasolineRangeKm) +
                                " · margine " +
                                formatKilometers(fallback.gasolineMarginAtDestinationKm),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
        if (route.fuelStops.isNotEmpty()) {
            item {
                Text(
                    "Tappe ${LocalPlanningFuel.current.abbreviation}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
            itemsIndexed(route.fuelStops) { index, stop ->
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        "${index + 1}. ${stop.name ?: "MIMIT ${stop.mimitStationId}"}",
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        listOfNotNull(stop.municipality, stop.province).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Sosta prevista ${formatDuration(stop.dwellTimeSeconds.toDouble())}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
            }
        }
        if (route.intermediateStops.isNotEmpty()) {
            item {
                Text(
                    "Tappe del viaggio",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
            itemsIndexed(route.intermediateStops) { index, stop ->
                val label = stop.mapLabel.takeIf(String::isNotBlank)
                    ?: ordinaryPlannedStops.getOrNull(index)
                        ?.privateDisplayName
                        ?.takeIf(String::isNotBlank)
                    ?: "Tappa intermedia ${index + 1}"
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text("${index + 1}. $label", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Nessun tempo di sosta",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
            }
        }
        if (editSummary) {
            item {
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Modifica",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    CompassOutlinedButton(
                        onClick = onEditEndpoints,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Partenza o destinazione")
                    }
                    ordinaryPlannedStops.forEachIndexed { index, stop ->
                        val itemKey = "ordinary:${stop.id}"
                        CompassOutlinedButton(
                            onClick = {
                                selectedEditItem = if (selectedEditItem == itemKey) null else itemKey
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "Tappa ${index + 1} · " +
                                    stop.privateDisplayName.ifBlank { "Tappa intermedia" },
                            )
                        }
                        AnimatedVisibility(visible = selectedEditItem == itemKey) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CompassButton(
                                    onClick = { onEditIntermediateStop(stop.id) },
                                    modifier = Modifier.weight(1f),
                                ) { Text("Modifica") }
                                CompassOutlinedButton(
                                    onClick = { onDeleteIntermediateStop(stop.id) },
                                    modifier = Modifier.weight(1f),
                                ) { Text("Elimina") }
                            }
                        }
                    }
                    route.fuelStops.forEachIndexed { index, stop ->
                        val itemKey = "cng:${stop.mimitStationId}"
                        CompassOutlinedButton(
                            onClick = {
                                selectedEditItem = if (selectedEditItem == itemKey) null else itemKey
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Sosta ${LocalPlanningFuel.current.abbreviation} ${index + 1} · ${stop.name ?: stop.mimitStationId}")
                        }
                        AnimatedVisibility(visible = selectedEditItem == itemKey) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CompassButton(
                                    onClick = onEditCngPlan,
                                    enabled = cngAvailable,
                                    modifier = Modifier.weight(1f),
                                ) { Text("Modifica") }
                                CompassOutlinedButton(
                                    onClick = { onDeleteCngStop(stop.mimitStationId) },
                                    enabled = cngAvailable || route.fuelStops.size == 1,
                                    modifier = Modifier.weight(1f),
                                ) { Text("Elimina") }
                            }
                        }
                    }
                }
            }
        }
        if (message != null) {
            item {
                InlineError(
                    message = message,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
        }
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CompassOutlinedButton(
                    onClick = { editSummary = !editSummary },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (editSummary) "Chiudi modifica" else "Modifica")
                }
                CompassButton(
                    onClick = onStartNavigation,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Avvia navigazione")
                }
            }
        }
        if (BuildConfig.DEBUG) {
            item {
                CompassTextButton(
                    onClick = { showDeveloperTools = !showDeveloperTools },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Strumenti sviluppatore")
                }
                AnimatedVisibility(visible = showDeveloperTools) {
                    CompassOutlinedButton(
                        onClick = onStartNavigationReplay,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 4.dp),
                    ) {
                        Text("Riproduci percorso demo")
                    }
                }
            }
        }
    }
}
