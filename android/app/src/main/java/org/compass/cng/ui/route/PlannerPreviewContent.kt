package org.compass.cng.ui.route

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.AddLocationAlt
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LocalGasStation
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.compass.cng.BuildConfig
import org.compass.cng.R
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.navigation.NavigationFuelStop
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.navigation.NavigationRoute
import org.compass.cng.navigation.NavigationRouteSource
import org.compass.cng.navigation.NavigationState
import org.compass.cng.ui.map.RouteMap
import org.compass.cng.ui.map.RoutePointPickerMap
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassButtonProgress
import org.compass.cng.ui.theme.CompassButtonRow
import org.compass.cng.ui.theme.CompassCard
import org.compass.cng.ui.theme.CompassCardDivider
import org.compass.cng.ui.theme.CompassCardRow
import org.compass.cng.ui.theme.CompassChoiceTile
import org.compass.cng.ui.theme.CompassIconBadge
import org.compass.cng.ui.theme.CompassMapSheetLayout
import org.compass.cng.ui.theme.CompassNotice
import org.compass.cng.ui.theme.CompassNoticeTone
import org.compass.cng.ui.theme.CompassNumberBadge
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassScreenPadding
import org.compass.cng.ui.theme.CompassSection
import org.compass.cng.ui.theme.CompassSectionHeader
import org.compass.cng.ui.theme.CompassSheetActions
import org.compass.cng.ui.theme.CompassSheetBody
import org.compass.cng.ui.theme.CompassStat
import org.compass.cng.ui.theme.CompassStatStrip
import org.compass.cng.ui.theme.CompassTag
import org.compass.cng.ui.theme.CompassTextButton
import org.compass.cng.ui.theme.CompassTileGrid
import org.compass.cng.ui.theme.CompassTitleBlock

@Composable
internal fun PreviewContent(
    cngAvailable: Boolean,
    planNotice: String? = null,
    message: String? = null,
    route: RoutePreview,
    onObjectiveChanged: ((RouteObjective) -> Unit)? = null,
    onStartNavigation: () -> Unit,
    onEditRoute: () -> Unit,
    onExtendedPlanning: () -> Unit,
    onAddIntermediateStops: () -> Unit,
) {
    val fuel = LocalPlanningFuel.current
    CompassMapSheetLayout(
        map = { mapModifier -> RouteMap(route = route, modifier = mapModifier) },
    ) {
        CompassSheetBody(modifier = Modifier.weight(1f, fill = false)) {
            CompassTitleBlock(
                "Personalizza il viaggio",
                if (cngAvailable) {
                    planNotice ?: "Scegli una modalità. La mappa e il riepilogo si aggiorneranno senza perdere partenza e destinazione."
                } else {
                    "Il piano automatico delle soste richiede una connessione. Puoi aggiungere tappe con le aree offline."
                },
            )
            RouteSummary(route = route)
            if (onObjectiveChanged != null && route.travelMode == RouteTravelMode.DRIVING) {
                // The computed route is the truth: an older server may not honour the choice.
                RouteObjectiveSelector(selected = route.objective, onSelect = onObjectiveChanged)
            }
            message?.let { CompassNotice(it, tone = CompassNoticeTone.WARNING) }
        }
        val actions = buildList {
            add(PreviewAction("Cambia percorso", Icons.AutoMirrored.Rounded.AltRoute, true, onEditRoute))
            add(PreviewAction("Aggiungi tappe", Icons.Rounded.AddLocationAlt, true, onAddIntermediateStops))
            if (route.travelMode == RouteTravelMode.DRIVING) {
                add(PreviewAction("Piano ${fuel.abbreviation}", Icons.Rounded.Tune, cngAvailable && planNotice == null, onExtendedPlanning))
                add(PreviewAction("Percorso diretto", Icons.Rounded.Navigation, true, onStartNavigation, primary = true))
            } else {
                add(
                    PreviewAction(
                        "Avvia navigazione ${route.travelMode.navigationLabel}",
                        route.travelMode.icon,
                        true,
                        onStartNavigation,
                        primary = true,
                    ),
                )
            }
        }
        // Every choice, starting included, is one equal tile resting at the bottom of the sheet.
        CompassSheetActions {
            CompassTileGrid(actions) { action, tileModifier ->
                CompassChoiceTile(
                    label = action.label,
                    icon = action.icon,
                    enabled = action.enabled,
                    onClick = action.onClick,
                    container = if (action.primary) MaterialTheme.colorScheme.primary else null,
                    contentColor = if (action.primary) MaterialTheme.colorScheme.onPrimary else null,
                    modifier = tileModifier,
                )
            }
        }
    }
}

private data class PreviewAction(
    val label: String,
    val icon: ImageVector,
    val enabled: Boolean,
    val onClick: () -> Unit,
    val primary: Boolean = false,
)

@Composable
internal fun IntermediateStopPreviewContent(
    directRoute: RoutePreview,
    candidateRoute: RouteWithIntermediateStops,
    highlightedStop: Coordinate,
    nameInput: String,
    onNameChanged: (String) -> Unit,
    onChoose: () -> Unit,
    onChange: () -> Unit,
) {
    val preview = candidateRoute.asRoutePreview()
    val addedDistanceMeters =
        (candidateRoute.distanceMeters - directRoute.distanceMeters).coerceAtLeast(0.0)
    val addedDurationSeconds =
        (candidateRoute.durationSeconds - directRoute.durationSeconds).coerceAtLeast(0.0)
    CompassMapSheetLayout(
        map = { mapModifier ->
            RouteMap(
                route = preview,
                intermediateStops = candidateRoute.stops,
                highlightedIntermediateStop = highlightedStop,
                modifier = mapModifier,
            )
        },
    ) {
        CompassSheetBody(modifier = Modifier.weight(1f, fill = false)) {
            CompassTitleBlock(
                "Tappa proposta",
                "Il punto evidenziato verrà inserito tra partenza e destinazione.",
            )
            CompassStatStrip(
                listOf(
                    CompassStat("Percorso", formatDistance(candidateRoute.distanceMeters)),
                    CompassStat("Deviazione", "+${formatDistance(addedDistanceMeters)}"),
                    CompassStat("Tempo", formatAddedDuration(addedDurationSeconds)),
                ),
            )
            OutlinedTextField(
                value = nameInput,
                onValueChange = onNameChanged,
                label = { Text("Nome della tappa (facoltativo)") },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        CompassSheetActions {
            CompassButtonRow {
                CompassOutlinedButton(onClick = onChange, modifier = Modifier.weight(1f)) {
                    Text("Cambia risultato")
                }
                CompassButton(onClick = onChoose, modifier = Modifier.weight(1f)) {
                    Text("Scegli")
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
    CompassMapSheetLayout(
        maxSheetFraction = 0.45f,
        map = { mapModifier ->
            RoutePointPickerMap(
                initialCoordinate = coordinate,
                selectedCoordinate = coordinate,
                onCoordinateSelected = onCoordinateSelected,
                modifier = mapModifier,
            )
        },
    ) {
        CompassSheetBody(modifier = Modifier.weight(1f, fill = false)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompassIconBadge(Icons.Rounded.LocationOn)
                CompassTitleBlock(
                    when (target) {
                        RouteEndpoint.ORIGIN -> "Partenza sulla mappa"
                        RouteEndpoint.INTERMEDIATE_STOP -> "Tappa sulla mappa"
                        RouteEndpoint.DESTINATION -> "Destinazione sulla mappa"
                    },
                    "Tocca la mappa per spostare il punto.",
                    modifier = Modifier.weight(1f),
                )
            }
            CompassTag("%.6f, %.6f".format(Locale.US, coordinate.latitude, coordinate.longitude))
            message?.let { InlineError(it) }
        }
        CompassSheetActions {
            CompassButton(
                onClick = onChoose,
                enabled = !isCalculating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isCalculating) CompassButtonProgress()
                Text(if (isCalculating) "Ricalcolo percorso…" else "Scegli")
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
    onFuelStop: (FuelType) -> Unit,
    reserveFuel: FuelType? = null,
    liquidNotice: String? = null,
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
    val fuel = LocalPlanningFuel.current
    LaunchedEffect(editingStopId) {
        if (editingStopId != null) {
            addControlsExpanded = true
            listState.animateScrollToItem(stops.size + 1)
        }
    }
    CompassMapSheetLayout(
        map = { mapModifier ->
            RouteMap(
                route = route,
                intermediateStops = stops.map { it.location },
                modifier = mapModifier,
            )
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = CompassScreenPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (stops.isNotEmpty()) {
                item {
                    CompassTitleBlock(
                        "Tappe del viaggio",
                        "Tieni premuta una tappa e trascinala per cambiarne l’ordine.",
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
            }
            itemsIndexed(stops, key = { _, stop -> stop.id }) { index, stop ->
                var accumulatedDrag by remember(stop.id) { mutableStateOf(0f) }
                var isDragging by remember(stop.id) { mutableStateOf(false) }
                val cardColor by animateColorAsState(
                    targetValue = if (isDragging || stop.id == editingStopId) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    label = "stop-card-color",
                )
                val elevation by animateDpAsState(
                    targetValue = if (isDragging) 8.dp else 0.dp,
                    label = "stop-card-elevation",
                )
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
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
                    shape = MaterialTheme.shapes.large,
                    color = cardColor,
                    shadowElevation = elevation,
                ) {
                    CompassCardRow(
                        title = stop.fuelType(fuel)?.let { "Sosta ${it.abbreviation} ${index + 1}" } ?: "Tappa ${index + 1}",
                        supportingText = listOfNotNull(
                            stop.privateDisplayName,
                            stop.cngStop?.let { "Sosta prevista ${it.dwellTimeSeconds / 60} min" },
                        ).joinToString("\n"),
                        leading = {
                            CompassNumberBadge(
                                "${index + 1}",
                                container = if (stop.isCng) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.secondaryContainer
                                },
                                content = if (stop.isCng) {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                            )
                        },
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { onEdit(stop.id) }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "Modifica")
                                }
                                IconButton(onClick = { onDelete(stop.id) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Elimina")
                                }
                                Icon(
                                    Icons.Rounded.DragIndicator,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                    )
                }
            }
            item {
                Column(
                    modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AnimatedVisibility(visible = editingStop != null) {
                        CompassNotice(
                            "Modifica ${editingStop?.privateDisplayName.orEmpty()}: scegli il nuovo punto.",
                            icon = Icons.Rounded.Edit,
                        )
                    }
                    if (editingStop != null) {
                        CompassTextButton(onClick = onCancelEdit, modifier = Modifier.align(Alignment.End)) {
                            Text("Annulla")
                        }
                    }
                    if (editingStop == null) {
                        if (stops.isNotEmpty()) {
                            Surface(
                                onClick = {
                                    if (addControlsExpanded) {
                                        addControlsExpanded = false
                                    } else {
                                        onStartAdding()
                                        addControlsExpanded = true
                                    }
                                },
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Icon(Icons.Rounded.AddLocationAlt, contentDescription = null)
                                    Text(
                                        "Aggiungi tappa",
                                        style = MaterialTheme.typography.labelLarge,
                                        modifier = Modifier.weight(1f),
                                    )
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
                            }
                        } else {
                            CompassSectionHeader("Aggiungi tappa", "Scegli da dove prendere il punto.")
                        }
                    }
                    AnimatedVisibility(
                        visible = editingStop != null || stops.isEmpty() || addControlsExpanded,
                    ) {
                        val actions = intermediateStopActionRows(
                            mode = mode,
                            supportsCng = route.travelMode == RouteTravelMode.DRIVING,
                            hasReserveFuel = reserveFuel != null,
                        ).flatten()
                        val stopFuels = actions.mapNotNull { it.stopFuel(fuel, reserveFuel) }
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CompassTileGrid(actions) { action, tileModifier ->
                            val stopFuel = action.stopFuel(fuel, reserveFuel)
                            val onClick = when (action) {
                                IntermediateStopAddAction.FAVORITES -> onFavorites
                                IntermediateStopAddAction.SEARCH -> onSearch
                                IntermediateStopAddAction.MAP -> onMapSelection
                                IntermediateStopAddAction.CNG,
                                IntermediateStopAddAction.RESERVE_FUEL,
                                -> ({ onFuelStop(requireNotNull(stopFuel)) })
                            }
                            CompassChoiceTile(
                                label = stopFuel?.let { stringResource(R.string.fuel_stop, it.abbreviation) }
                                    ?: action.label,
                                icon = when (action) {
                                    IntermediateStopAddAction.FAVORITES -> Icons.Rounded.BookmarkBorder
                                    IntermediateStopAddAction.SEARCH -> Icons.Rounded.Search
                                    IntermediateStopAddAction.MAP -> Icons.Rounded.Map
                                    IntermediateStopAddAction.CNG,
                                    IntermediateStopAddAction.RESERVE_FUEL,
                                    -> Icons.Rounded.LocalGasStation
                                },
                                enabled = when {
                                    stopFuel != null -> if (stopFuel.isGas) cngAvailable else liquidNotice == null
                                    action == IntermediateStopAddAction.SEARCH -> searchAvailable
                                    else -> true
                                },
                                onClick = onClick,
                                modifier = tileModifier,
                            )
                        }
                        if (stopFuels.any { !it.isGas }) liquidNotice?.let { CompassNotice(it) }
                        }
                    }
                }
            }
        }
        CompassSheetActions {
            message?.let { InlineError(it) }
            CompassButton(
                onClick = onCalculate,
                enabled = (stops.isNotEmpty() || mode == IntermediateStopsMode.CNG_PLAN) &&
                    !isCalculating && (mode != IntermediateStopsMode.CNG_PLAN || predictiveAvailable),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isCalculating) CompassButtonProgress()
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
    onEditCngPlan: (NavigationFuelStop) -> Unit,
    onDeleteCngStop: (NavigationFuelStop) -> Unit,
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
    val fuel = LocalPlanningFuel.current
    CompassMapSheetLayout(
        maxSheetFraction = 0.64f,
        map = { mapModifier ->
            RouteMap(
                route = preview,
                cngStops = route.fuelStops.map { it.location },
                intermediateStops = route.intermediateStops.map { it.location },
                modifier = mapModifier,
            )
        },
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(start = CompassScreenPadding, end = CompassScreenPadding, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "summary") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompassIconBadge(
                            Icons.Rounded.LocationOn,
                            container = MaterialTheme.colorScheme.primaryContainer,
                            content = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Destinazione",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                destinationLabel,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    CompassStatStrip(
                        buildList {
                            add(CompassStat("Distanza", formatDistance(route.totalDistanceMeters)))
                            if (route.travelMode != RouteTravelMode.DRIVING) {
                                add(
                                    CompassStat(
                                        if (route.travelMode == RouteTravelMode.WALKING) "Cammino" else "Pedalata",
                                        formatDuration(route.drivingDurationSeconds),
                                    ),
                                )
                            }
                            add(CompassStat("Totale", formatDuration(route.totalTripDurationSeconds)))
                        },
                    )
                    if (route.travelMode != RouteTravelMode.DRIVING) {
                        CompassTag("Percorso ${route.travelMode.navigationLabel}")
                    }
                    if (totalStopCount > 0) {
                        Text(
                            formatTripStopSummary(
                                totalStopCount = totalStopCount,
                                cngStopCount = route.fuelStops.size,
                                ordinaryStopCount = route.intermediateStops.size,
                                fuel = route.fuelStops.map(route::fuelOf).distinct().singleOrNull(),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (
                        route.fuelStops.isNotEmpty() &&
                        state.routeSource == NavigationRouteSource.CACHE
                    ) {
                        CompassNotice(
                            "Prezzi e orari dei distributori potrebbero non essere aggiornati.",
                            tone = CompassNoticeTone.WARNING,
                        )
                    }
                    route.fuelPlan?.reserveTank?.let { tank ->
                        val last = route.legs.last()
                        CompassNotice(
                            "Piano ${route.fuelType.abbreviation} + ${tank.fuelType.abbreviation} · " +
                                "all'arrivo, oltre le riserve: ${route.fuelType.abbreviation} " +
                                formatKilometers((last.reserveMarginAtArrivalKm ?: 0.0).coerceAtLeast(0.0)) +
                                ", ${tank.fuelType.abbreviation} " +
                                formatKilometers(
                                    ((last.reserveFuelRangeAtArrivalKm ?: 0.0) - tank.reserveRangeKm)
                                        .coerceAtLeast(0.0),
                                ),
                            tone = CompassNoticeTone.SUCCESS,
                            icon = Icons.Rounded.LocalGasStation,
                        )
                    }
                    route.gasolineFallback?.let { fallback ->
                        CompassNotice(
                            "Fallback benzina · uso stimato fino a " +
                                formatKilometers(fallback.requiredGasolineRangeKm) +
                                " · margine " +
                                formatKilometers(fallback.gasolineMarginAtDestinationKm),
                            tone = CompassNoticeTone.SUCCESS,
                            icon = Icons.Rounded.LocalGasStation,
                        )
                    }
                }
            }
            if (route.fuelStops.isNotEmpty()) {
                item(key = "fuel-stops") {
                    CompassSection(
                        route.fuelStops.map(route::fuelOf).distinct().singleOrNull()
                            ?.let { "Tappe ${it.abbreviation}" } ?: "Tappe carburante",
                    ) {
                        CompassCard {
                            route.fuelStops.forEachIndexed { index, stop ->
                                if (index > 0) CompassCardDivider()
                                CompassCardRow(
                                    title = stop.name ?: "MIMIT ${stop.mimitStationId}",
                                    supportingText = listOf(
                                        listOfNotNull(stop.municipality, stop.province).joinToString(" · "),
                                        "Sosta prevista ${formatDuration(stop.dwellTimeSeconds.toDouble())}",
                                    ).filter(String::isNotBlank).joinToString("\n"),
                                    leading = {
                                        CompassNumberBadge(
                                            "${index + 1}",
                                            container = MaterialTheme.colorScheme.tertiaryContainer,
                                            content = MaterialTheme.colorScheme.onTertiaryContainer,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (route.intermediateStops.isNotEmpty()) {
                item(key = "ordinary-stops") {
                    CompassSection("Tappe del viaggio") {
                        CompassCard {
                            route.intermediateStops.forEachIndexed { index, stop ->
                                val label = stop.mapLabel.takeIf(String::isNotBlank)
                                    ?: ordinaryPlannedStops.getOrNull(index)
                                        ?.privateDisplayName
                                        ?.takeIf(String::isNotBlank)
                                    ?: "Tappa intermedia ${index + 1}"
                                if (index > 0) CompassCardDivider()
                                CompassCardRow(
                                    title = label,
                                    supportingText = "Nessun tempo di sosta",
                                    leading = { CompassNumberBadge("${index + 1}") },
                                )
                            }
                        }
                    }
                }
            }
            if (editSummary) {
                item(key = "edit") {
                    CompassSection("Modifica") {
                        CompassCard {
                            CompassCardRow(
                                title = "Partenza o destinazione",
                                leading = { CompassIconBadge(Icons.AutoMirrored.Rounded.AltRoute) },
                                onClick = onEditEndpoints,
                            )
                            ordinaryPlannedStops.forEachIndexed { index, stop ->
                                val itemKey = "ordinary:${stop.id}"
                                CompassCardDivider()
                                SummaryEditRow(
                                    title = "Tappa ${index + 1} · " +
                                        stop.privateDisplayName.ifBlank { "Tappa intermedia" },
                                    expanded = selectedEditItem == itemKey,
                                    onToggle = {
                                        selectedEditItem = if (selectedEditItem == itemKey) null else itemKey
                                    },
                                    onEdit = { onEditIntermediateStop(stop.id) },
                                    onDelete = { onDeleteIntermediateStop(stop.id) },
                                )
                            }
                            route.fuelStops.forEachIndexed { index, stop ->
                                val itemKey = "cng:${stop.sequence}:${stop.mimitStationId}"
                                CompassCardDivider()
                                SummaryEditRow(
                                    title = "Sosta ${route.fuelOf(stop).abbreviation} ${index + 1} · ${stop.name ?: stop.mimitStationId}",
                                    expanded = selectedEditItem == itemKey,
                                    onToggle = {
                                        selectedEditItem = if (selectedEditItem == itemKey) null else itemKey
                                    },
                                    onEdit = { onEditCngPlan(stop) },
                                    editEnabled = cngAvailable,
                                    onDelete = { onDeleteCngStop(stop) },
                                    deleteEnabled = cngAvailable || route.fuelStops.size == 1,
                                )
                            }
                        }
                    }
                }
            }
            if (message != null) {
                item(key = "message") { InlineError(message = message) }
            }
            if (BuildConfig.DEBUG) {
                item(key = "developer") {
                    Column {
                        CompassTextButton(
                            onClick = { showDeveloperTools = !showDeveloperTools },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Strumenti sviluppatore")
                        }
                        AnimatedVisibility(visible = showDeveloperTools) {
                            CompassOutlinedButton(
                                onClick = onStartNavigationReplay,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Riproduci percorso demo")
                            }
                        }
                    }
                }
            }
        }
        CompassSheetActions {
            CompassButtonRow {
                CompassOutlinedButton(
                    onClick = { editSummary = !editSummary },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(if (editSummary) Icons.Rounded.ExpandLess else Icons.Rounded.Edit, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (editSummary) "Chiudi" else "Modifica")
                }
                CompassButton(
                    onClick = onStartNavigation,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Navigation, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Avvia")
                }
            }
        }
    }
}

@Composable
private fun SummaryEditRow(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    editEnabled: Boolean = true,
    deleteEnabled: Boolean = true,
) {
    Column {
        CompassCardRow(
            title = title,
            onClick = onToggle,
            trailing = {
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Comprimi" else "Espandi",
                )
            },
        )
        AnimatedVisibility(visible = expanded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CompassButton(
                    onClick = onEdit,
                    enabled = editEnabled,
                    modifier = Modifier.weight(1f),
                ) { Text("Modifica") }
                CompassOutlinedButton(
                    onClick = onDelete,
                    enabled = deleteEnabled,
                    modifier = Modifier.weight(1f),
                ) { Text("Elimina") }
            }
        }
    }
}
