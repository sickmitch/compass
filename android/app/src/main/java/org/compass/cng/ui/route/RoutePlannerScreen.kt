package org.compass.cng.ui.route

import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.ui.map.RouteMap
import org.compass.cng.R
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.ui.settings.GeneralSettings
import org.compass.cng.ui.settings.SettingsSection
import org.compass.cng.ui.settings.SettingsBody
import org.compass.cng.ui.settings.SettingsList
import org.compass.cng.ui.settings.SettingsNote
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassTextButton

internal val LocalPlanningFuel = staticCompositionLocalOf { FuelType.CNG }

internal val INTERMEDIATE_STOP_ACTION_HEIGHT = 56.dp

@Composable
fun RoutePlannerScreen(
    viewModel: RoutePlannerViewModel,
    modifier: Modifier = Modifier,
    onStartNavigation: () -> Unit,
    onStartNavigationReplay: () -> Unit,
    onRequestRouteUpdate: () -> Unit,
    onRemoveNextStop: () -> Unit,
    onPauseNavigationForRouteEditing: () -> Unit,
    onSimulateOffRoute: () -> Unit,
    onReplaceUnavailableFuelStop: () -> Unit,
    onVoiceGuidanceEnabledChange: (Boolean) -> Unit,
    onCompleteFuelStop: () -> Unit,
    onCompleteIntermediateStop: () -> Unit,
    onUseCurrentLocation: (RouteEndpoint) -> Unit,
    onStopNavigation: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var expandedSettings by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var voiceSettingsRequest by remember { mutableIntStateOf(0) }
    val openSettings = viewModel::openOptions
    val onBack: () -> Unit = {
        if (shouldStopNavigationOnBack(state.stage, viewModel.navigationState.value.phase)) {
            onStopNavigation()
        } else {
            viewModel.navigateBack()
        }
    }
    val cngAvailable by viewModel.cngAvailable.collectAsStateWithLifecycle()
    val searchAvailable by viewModel.placeSearchAvailable.collectAsStateWithLifecycle()
    val navigationState by viewModel.navigationState.collectAsStateWithLifecycle()
    val offlineStatus by viewModel.offlinePackageStatus.collectAsStateWithLifecycle()
    val manualFuelAvailable = cngAvailable || offlineStatus.ready
    val currentFuel = if (state.stage == PlannerStage.NAVIGATION_PREVIEW) {
        navigationState.route?.fuelType ?: state.effectiveFuelType
    } else state.effectiveFuelType
    CompositionLocalProvider(LocalPlanningFuel provides currentFuel) {
    state.pendingActiveFuelChange?.let { change ->
        var full by rememberSaveable(change.fuelType) { mutableStateOf("") }
        var remaining by rememberSaveable(change.fuelType) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!state.isBusy) viewModel.cancelActiveFuelChange() },
            title = { Text("Cambiare carburante per il viaggio in corso?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Compass ricalcolerà le soste ${change.fuelType.abbreviation} mantenendo destinazione e tappe personali.")
                    if (change.fullRangeKm == null) VehicleProfileNumberField(full, { full = it }, "Autonomia piena (km)")
                    VehicleProfileNumberField(remaining, { remaining = it }, "Autonomia residua stimata (km)")
                    state.message?.let { InlineError(it) }
                    if (state.isBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                CompassButton(
                    onClick = { viewModel.confirmActiveFuelChange(full, remaining) },
                    enabled = !state.isBusy && remaining.isNotBlank() &&
                        (change.fullRangeKm != null || full.isNotBlank()),
                ) { Text("Ricalcola") }
            },
            dismissButton = {
                CompassTextButton(onClick = viewModel::cancelActiveFuelChange, enabled = !state.isBusy) {
                    Text("Annulla")
                }
            },
        )
    }
    LaunchedEffect(state.directNavigationRequested, state.isBusy, state.highwayConfirmationPromptVisible) {
        if (state.directNavigationRequested && !state.isBusy && !state.highwayConfirmationPromptVisible &&
            state.stage == PlannerStage.NAVIGATION_PREVIEW) {
            viewModel.consumeDirectNavigationRequest()
            onStartNavigation()
        }
    }
    LaunchedEffect(state.destinationReachedNotice) {
        if (state.destinationReachedNotice) {
            kotlinx.coroutines.delay(5_000)
            viewModel.dismissArrivalNotice()
        }
    }
    if (state.destinationReachedNotice) {
        AlertDialog(
            onDismissRequest = viewModel::dismissArrivalNotice,
            title = { Text("Destinazione raggiunta") },
            text = { Text("La navigazione è conclusa.") },
            confirmButton = {
                CompassButton(onClick = viewModel::dismissArrivalNotice) { Text("OK") }
            },
        )
    }
    if (state.pendingParking != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissParkingDialog,
            title = { Text("Sostituire il parcheggio?") },
            text = { Text("Il parcheggio già salvato verrà sostituito con questa posizione.") },
            confirmButton = { CompassButton(onClick = viewModel::confirmReplaceParking) { Text("Sostituisci") } },
            dismissButton = { CompassTextButton(onClick = viewModel::dismissParkingDialog) { Text("Annulla") } },
        )
    }
    state.parkingNotice?.let { notice ->
        AlertDialog(
            onDismissRequest = viewModel::dismissParkingDialog,
            text = { Text(notice) },
            confirmButton = { CompassButton(onClick = viewModel::dismissParkingDialog) { Text("OK") } },
        )
    }
    val systemUsesGestures = systemUsesGestureNavigation(LocalContext.current.resources)
    BackHandler(
        enabled = state.stage != PlannerStage.FOLLOW,
        onBack = onBack,
    )
    if (state.gasolineFallbackPromptVisible) {
        AlertDialog(
            onDismissRequest = viewModel::dismissGasolineFallbackPrompt,
            title = { Text("Piano ${LocalPlanningFuel.current.abbreviation} non disponibile") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Puoi correggere i parametri del carburante oppure verificare un percorso " +
                            "di emergenza usando la benzina residua.",
                    )
                    OutlinedTextField(
                        value = state.estimatedRemainingGasolineRangeKmInput,
                        onValueChange = viewModel::updateEstimatedRemainingGasolineRange,
                        label = { Text("Benzina residua stimata (km)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                    )
                    if (state.vehicleProfiles.selectedProfile == null) {
                        Text(
                            "Per il fallback serve un profilo veicolo con autonomia e riserva benzina.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                CompassButton(
                    onClick = viewModel::evaluatePredictiveRangeWithGasolineFallback,
                    enabled = cngAvailable && state.vehicleProfiles.selectedProfile != null &&
                        state.estimatedRemainingGasolineRangeKmInput.isNotBlank(),
                ) { Text("Usa fallback benzina") }
            },
            dismissButton = {
                CompassTextButton(onClick = viewModel::dismissGasolineFallbackPrompt) {
                    Text("Modifica parametri")
                }
            },
        )
    }
    if (state.highwayConfirmationPromptVisible) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Il percorso usa l'autostrada") },
            text = {
                Text(
                    "Vuoi mantenere il percorso calcolato oppure ricalcolarlo " +
                        "escludendo tutte le autostrade?",
                )
            },
            confirmButton = {
                CompassButton(onClick = viewModel::confirmHighwayRoute) {
                    Text("Usa autostrada")
                }
            },
            dismissButton = {
                CompassTextButton(
                    onClick = viewModel::recalculateWithoutHighways,
                    enabled = cngAvailable || (state.selectedItineraryRoute == null &&
                        (state.selectedRoute == null || manualFuelAvailable)),
                ) {
                    Text("Ricalcola senza")
                }
            },
        )
    }
    if (state.operation == PlannerOperation.HIGHWAY_RECALCULATION) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Ricalcolo del percorso") },
            text = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                    Text("Cerco un percorso senza autostrade…")
                }
            },
            confirmButton = {},
        )
    }
    val showDrivingSurface = state.stage == PlannerStage.NAVIGATION_PREVIEW &&
        navigationState.route != null &&
        navigationState.phase != NavigationPhase.ROUTE_PREVIEW
    if (showDrivingSurface) {
        Surface(modifier = modifier.fillMaxSize()) {
            ActiveNavigationScreen(
                cngAvailable = cngAvailable,
                state = navigationState,
                onRequestRouteUpdate = onRequestRouteUpdate,
                onRemoveNextStop = onRemoveNextStop,
                onAddStop = {
                    viewModel.openIntermediateStopsFromNavigation()
                    onPauseNavigationForRouteEditing()
                },
                onSimulateOffRoute = onSimulateOffRoute,
                onReplaceUnavailableFuelStop = onReplaceUnavailableFuelStop,
                onVoiceGuidanceEnabledChange = onVoiceGuidanceEnabledChange,
                onCompleteFuelStop = onCompleteFuelStop,
                onCompleteIntermediateStop = onCompleteIntermediateStop,
                onStopNavigation = onStopNavigation,
                onOpenOptions = openSettings,
                onSaveParking = viewModel::requestSaveParking,
            )
        }
        return@CompositionLocalProvider
    }
    if (state.stage == PlannerStage.FOLLOW) {
        state.nearbyFuelSearch?.let { search ->
            var query by rememberSaveable(currentFuel) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = viewModel::closeNearbyFuelSearch,
                title = { Text(stringResource(R.string.fuel_search_nearby, currentFuel.abbreviation)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it.take(100) },
                            label = { Text("Nome o comune") }, singleLine = true,
                        )
                        CompassTextButton(onClick = { viewModel.searchNearbyFuel(query) }) { Text("Cerca") }
                        if (search.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                        search.message?.let { InlineError(it) }
                        if (!search.loading && search.message == null && search.stations.isEmpty()) {
                            Text(stringResource(R.string.fuel_search_empty, currentFuel.abbreviation))
                        }
                        LazyColumn(Modifier.heightIn(max = 280.dp)) {
                            itemsIndexed(search.stations, key = { _, station -> station.id }) { _, station ->
                                CompassTextButton(onClick = { viewModel.useNearbyFuelStation(station) }) {
                                    Column(Modifier.fillMaxWidth()) {
                                        Text(station.name ?: station.municipality ?: currentFuel.abbreviation)
                                        val details = listOfNotNull(station.municipality, formatDistance(station.distanceMeters),
                                            station.price?.let { formatPrice(it) + " · " + formatDateTime(it.observedAt) })
                                        Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    CompassTextButton(onClick = viewModel::closeNearbyFuelSearch) { Text("Chiudi") }
                },
            )
        }
        Surface(modifier = modifier.fillMaxSize()) {
            RouteFreeFollowScreen(
                location = state.followLocation,
                statusMessage = state.message,
                onCreateTrip = viewModel::openRouteConfiguration,
                onSaveParking = viewModel::requestSaveParking,
                onOpenOptions = openSettings,
                fuelSearchLabel = stringResource(R.string.fuel_search_nearby, currentFuel.abbreviation),
                onSearchFuel = { viewModel.searchNearbyFuel() },
            )
        }
        return@CompositionLocalProvider
    }
    val voiceSnackbar = remember(state.stage, state.placeSearchTarget) { SnackbarHostState() }
    Surface(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Header(
                    stage = state.stage,
                    searchTarget = when (state.stage) {
                        PlannerStage.MAP_POINT_PICKER -> state.mapPickerTarget
                            ?: state.placeSearchTarget
                        PlannerStage.FAVORITE_PLACES -> state.favoritePlaceTarget
                        else -> state.placeSearchTarget
                    },
                    navigationPhase = navigationState.phase,
                    canNavigateBack = state.stage != PlannerStage.FOLLOW,
                    systemUsesGestures = systemUsesGestures,
                    offline = !searchAvailable,
                    onOpenOptions = openSettings,
                    onNavigateBack = onBack,
                )
            AnimatedContent(
                targetState = state,
                contentKey = { it.stage },
                transitionSpec = {
                    (fadeIn() + slideInHorizontally { it / 8 }) togetherWith
                        (fadeOut() + slideOutHorizontally { -it / 8 })
                },
                label = "creazione-viaggio",
                modifier = Modifier.weight(1f),
            ) { animatedState ->
                val isCurrentScreen = animatedState.stage == state.stage
                val state = animatedState
                val visibleStage = state.stage
                val baseRoute = state.baseRoute
                when {
                visibleStage == PlannerStage.SERVER_CONNECTION -> SettingsList {
                    PlannerConnection(state, viewModel)
                }
                visibleStage == PlannerStage.OPTIONS -> GeneralSettings(
                    expanded = expandedSettings,
                    voiceSettingsRequest = voiceSettingsRequest,
                    onVoiceSettingsShown = { voiceSettingsRequest = 0 },
                    onToggle = { section ->
                        expandedSettings = ArrayList(
                            if (section.name in expandedSettings) expandedSettings - section.name
                            else expandedSettings + section.name
                        )
                    },
                    state = state,
                    onTheme = viewModel::updateAppTheme,
                    onVoice = viewModel::updateVoiceGuidanceDefault,
                    onHighways = viewModel::updateHighwaysEnabled,
                    onFuel = viewModel::updateManualFuel,
                    vehicles = { VehicleProfilesContent(state, viewModel) },
                    favorites = { PlannerFavorites(state, viewModel, selectionEnabled = false) },
                    connection = { PlannerConnection(state, viewModel) },
                    onRefreshInfo = viewModel::refreshBackendSystemInfo,
                )
                visibleStage == PlannerStage.CONFIGURE_ROUTE -> ConfigureRouteContent(
                    searchAvailable = searchAvailable,
                    route = baseRoute,
                    travelMode = state.routeTravelMode,
                    originLatitudeInput = state.originLatitudeInput,
                    originLongitudeInput = state.originLongitudeInput,
                    destinationLatitudeInput = state.destinationLatitudeInput,
                    destinationLongitudeInput = state.destinationLongitudeInput,
                    originDisplayName = state.originDisplayName,
                    destinationDisplayName = state.destinationDisplayName,
                    originAttributions = state.originAttributions,
                    destinationAttributions = state.destinationAttributions,
                    originLocationMethod = state.originLocationMethod,
                    destinationLocationMethod = state.destinationLocationMethod,
                    originCurrentLocationStatus = state.originCurrentLocationStatus,
                    destinationCurrentLocationStatus = state.destinationCurrentLocationStatus,
                    routeInputsDirty = state.routeInputsDirty,
                    isCalculating = state.operation == PlannerOperation.BASE_ROUTE,
                    message = state.message,
                    onSearch = viewModel::openPlaceSearch,
                    onFavorites = viewModel::openFavoritePlaces,
                    onCoordinates = viewModel::openMapPointPicker,
                    onUseCurrentLocation = onUseCurrentLocation,
                    onTravelModeChanged = viewModel::updateRouteTravelMode,
                    onApply = viewModel::applyRouteInputs,
                )
                visibleStage == PlannerStage.FAVORITE_PLACES -> SettingsList {
                    PlannerFavorites(state, viewModel, selectionEnabled = true)
                }
                visibleStage == PlannerStage.DESTINATION_SEARCH -> DestinationSearchContent(
                    searchAvailable = searchAvailable,
                    target = state.placeSearchTarget,
                    query = state.placeSearchQuery,
                    results = state.destinationSuggestions,
                    isSearching = state.operation == PlannerOperation.PLACE_SEARCH,
                    isResolving = state.operation == PlannerOperation.PLACE_RESOLUTION ||
                        state.operation == PlannerOperation.INTERMEDIATE_STOP_ROUTE,
                    message = state.message,
                    pendingResolvedDestination = state.pendingResolvedDestination,
                    canLoadMore = state.alongRouteSearchResults?.nextPageCursor != null,
                    onQueryChanged = viewModel::updatePlaceSearchQuery,
                    onVoiceQuery = viewModel::acceptVoiceQuery,
                    showVoiceControl = isCurrentScreen,
                    voiceSnackbar = voiceSnackbar,
                    onOpenVoiceSettings = {
                        viewModel.openOptions()
                        if (viewModel.uiState.value.stage == PlannerStage.OPTIONS) {
                            if (SettingsSection.VOICE_SEARCH.name !in expandedSettings) {
                                expandedSettings = ArrayList(expandedSettings + SettingsSection.VOICE_SEARCH.name)
                            }
                            voiceSettingsRequest++
                        }
                    },
                    onSearch = viewModel::searchDestinations,
                    onSelect = viewModel::selectDestinationSuggestion,
                    onLoadMore = viewModel::loadMoreAlongRouteResults,
                    onConfirmCoordinateOnly = viewModel::confirmCoordinateOnlyDestination,
                )
                visibleStage == PlannerStage.MAP_POINT_PICKER -> MapPointPickerContent(
                    target = requireNotNull(state.mapPickerTarget),
                    coordinate = requireNotNull(state.mapPickerCoordinate),
                    isCalculating = state.operation == PlannerOperation.INTERMEDIATE_STOP_ROUTE,
                    message = state.message,
                    onCoordinateSelected = viewModel::updateMapPickerCoordinate,
                    onChoose = viewModel::confirmMapPointPicker,
                )
                visibleStage == PlannerStage.INTERMEDIATE_STOP_PREVIEW -> {
                    IntermediateStopPreviewContent(
                        directRoute = requireNotNull(state.baseRoute),
                        candidateRoute = requireNotNull(state.pendingIntermediateStopsRoute),
                        highlightedStop = requireNotNull(state.pendingIntermediateStopCoordinate),
                        onChoose = viewModel::chooseIntermediateStop,
                        onChange = viewModel::navigateBack,
                    )
                }
                baseRoute == null && state.operation == PlannerOperation.BASE_ROUTE -> {
                    LoadingState("Calcolo del percorso…")
                }
                baseRoute == null -> ErrorState(
                    title = "Percorso non disponibile",
                    message = state.message ?: "Il percorso non è disponibile.",
                    actionLabel = "Riprova",
                    onAction = viewModel::retryBaseRoute,
                )
                state.operation == PlannerOperation.CNG_CANDIDATES -> LoadingRouteState(
                    route = baseRoute,
                    message = "Cerco e valuto le stazioni Metano…",
                )
                state.operation == PlannerOperation.PREDICTIVE_CANDIDATES -> LoadingRouteState(
                    route = state.intermediateStopsRoute?.asRoutePreview() ?: baseRoute,
                    message = "Valuto autonomia e stazioni raggiungibili…",
                )
                else -> when (visibleStage) {
                    PlannerStage.FOLLOW,
                    PlannerStage.CONFIGURE_ROUTE,
                    PlannerStage.FAVORITE_PLACES,
                    PlannerStage.DESTINATION_SEARCH,
                    PlannerStage.MAP_POINT_PICKER,
                    PlannerStage.INTERMEDIATE_STOP_PREVIEW -> Unit
                    PlannerStage.INTERMEDIATE_STOPS -> IntermediateStopsContent(
                        searchAvailable = searchAvailable,
                        cngAvailable = manualFuelAvailable,
                        predictiveAvailable = cngAvailable,
                        route = state.intermediateStopsRoute?.asRoutePreview() ?: baseRoute,
                        stops = state.plannedIntermediateStops,
                        mode = state.intermediateStopsMode,
                        editingStopId = state.editingIntermediateStopId,
                        isCalculating = state.operation == PlannerOperation.INTERMEDIATE_STOP_ROUTE,
                        message = state.message,
                        onFavorites = {
                            viewModel.openFavoritePlaces(RouteEndpoint.INTERMEDIATE_STOP)
                        },
                        onSearch = {
                            viewModel.openPlaceSearch(RouteEndpoint.INTERMEDIATE_STOP)
                        },
                        onMapSelection = {
                            viewModel.openMapPointPicker(RouteEndpoint.INTERMEDIATE_STOP)
                        },
                        onCngStop = viewModel::addCngIntermediateStop,
                        onMove = viewModel::moveIntermediateStop,
                        onEdit = viewModel::editIntermediateStop,
                        onCancelEdit = viewModel::cancelIntermediateStopEdit,
                        onStartAdding = viewModel::beginAddingIntermediateStop,
                        onDelete = viewModel::deleteIntermediateStop,
                        onCalculate = viewModel::calculateIntermediateStopsRoute,
                    )
                    PlannerStage.PREVIEW -> PreviewContent(
                        cngAvailable = cngAvailable,
                        route = baseRoute,
                        onStartNavigation = viewModel::requestDirectNavigation,
                        onEditRoute = viewModel::openRouteConfiguration,
                        onExtendedPlanning = viewModel::openPredictiveRange,
                        onAddIntermediateStops = viewModel::addIntermediateStop,
                    )
                    PlannerStage.CONFIGURE_CNG -> ConfigureCngContent(
                        cngAvailable = manualFuelAvailable,
                        route = state.intermediateStopsRoute?.asRoutePreview() ?: baseRoute,
                        rangeInput = state.effectiveRangeKmInput,
                        detourInput = state.maximumDetourMinutesInput,
                        message = state.message,
                        onRangeChanged = viewModel::updateEffectiveRange,
                        onDetourChanged = viewModel::updateMaximumDetour,
                        onSearch = viewModel::searchCngStations,
                    )
                    PlannerStage.CONFIGURE_PREDICTIVE -> ConfigurePredictiveContent(
                        cngAvailable = cngAvailable,
                        route = state.intermediateStopsRoute?.asRoutePreview() ?: baseRoute,
                        effectiveRangeInput = state.effectiveRangeKmInput,
                        remainingRangeInput = state.estimatedRemainingRangeKmInput,
                        reserveRangeInput = state.reserveRangeKmInput,
                        remainingGasolineRangeInput = (
                            state.estimatedRemainingGasolineRangeKmInput
                        ),
                        effectiveGasolineRangeInput = state.effectiveGasolineRangeKmInput,
                        gasolineReserveRangeInput = state.gasolineReserveRangeKmInput,
                        vehicleProfiles = state.vehicleProfiles,
                        detourInput = state.maximumDetourMinutesInput,
                        message = state.message,
                        onEffectiveRangeChanged = viewModel::updateEffectiveRange,
                        onRemainingRangeChanged = viewModel::updateEstimatedRemainingRange,
                        onReserveRangeChanged = viewModel::updateReserveRange,
                        onRemainingGasolineRangeChanged = (
                            viewModel::updateEstimatedRemainingGasolineRange
                        ),
                        onSelectVehicleProfile = viewModel::selectVehicleProfile,
                        onUseCustomVehicleValues = viewModel::clearVehicleProfileSelection,
                        onEditVehicleProfile = viewModel::editVehicleProfile,
                        onDeleteVehicleProfile = viewModel::deleteVehicleProfile,
                        vehicleProfileNameInput = state.vehicleProfileNameInput,
                        effectiveFuel = state.effectiveFuelType,
                        vehicleProfileFuel = state.vehicleProfileFuel,
                        onVehicleProfileFuel = viewModel::updateVehicleProfileFuel,
                        vehicleProfileCngRangeInput = state.vehicleProfileCngRangeInput,
                        vehicleProfileCngReserveInput = state.vehicleProfileCngReserveInput,
                        vehicleProfileGasolineRangeInput = state.vehicleProfileGasolineRangeInput,
                        vehicleProfileGasolineReserveInput =
                            state.vehicleProfileGasolineReserveInput,
                        onVehicleProfileNameChanged = viewModel::updateVehicleProfileName,
                        onVehicleProfileCngRangeChanged =
                            viewModel::updateVehicleProfileCngRange,
                        onVehicleProfileCngReserveChanged =
                            viewModel::updateVehicleProfileCngReserve,
                        onVehicleProfileGasolineRangeChanged =
                            viewModel::updateVehicleProfileGasolineRange,
                        onVehicleProfileGasolineReserveChanged =
                            viewModel::updateVehicleProfileGasolineReserve,
                        onSaveVehicleProfile = { viewModel.saveVehicleProfile(select = true) },
                        onDetourChanged = viewModel::updateMaximumDetour,
                        onAddIntermediateStop = viewModel::addIntermediateStopForCngPlan,
                        onEvaluate = viewModel::evaluatePredictiveRange,
                    )
                    PlannerStage.VEHICLE_PROFILES -> Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    ) { VehicleProfilesContent(state, viewModel) }
                    PlannerStage.SERVER_CONNECTION -> Unit
                    PlannerStage.OPTIONS -> Unit
                    PlannerStage.CNG_CANDIDATES -> CandidateContent(
                        cngAvailable = manualFuelAvailable,
                        rankedStations = requireNotNull(state.rankedStations),
                        predictiveSuggestion = state.predictiveSuggestion,
                        pendingStation = state.pendingStation,
                        message = state.message,
                        onSelect = viewModel::selectStation,
                    )
                    PlannerStage.PREDICTIVE_ITINERARY -> PredictiveItineraryContent(
                        cngAvailable = cngAvailable,
                        suggestion = requireNotNull(state.predictiveSuggestion),
                        calculating = state.operation == PlannerOperation.SELECTED_ROUTE,
                        message = state.message,
                        onCalculateRoute = viewModel::acceptPredictiveItinerary,
                    )
                    PlannerStage.PREDICTIVE_STATUS -> PredictiveStatusContent(
                        suggestion = requireNotNull(state.predictiveSuggestion),
                        onChangeInputs = viewModel::navigateBack,
                        onUseGasolineFallback = viewModel::openGasolineFallbackNavigation,
                    )
                    PlannerStage.NAVIGATION_PREVIEW -> navigationState.route?.let { route ->
                        NavigationPreviewContent(
                        cngAvailable = cngAvailable,
                            route = route,
                            state = navigationState,
                            destinationLabel = state.destinationDisplayName,
                            plannedIntermediateStops = state.plannedIntermediateStops,
                            message = state.message,
                            onStartNavigation = onStartNavigation,
                            onStartNavigationReplay = onStartNavigationReplay,
                            onRequestRouteUpdate = onRequestRouteUpdate,
                            onRemoveNextStop = onRemoveNextStop,
                            onAddStop = {
                                viewModel.openIntermediateStopsFromNavigation()
                                onPauseNavigationForRouteEditing()
                            },
                            onSimulateOffRoute = onSimulateOffRoute,
                            onReplaceUnavailableFuelStop = onReplaceUnavailableFuelStop,
                            onVoiceGuidanceEnabledChange = onVoiceGuidanceEnabledChange,
                            onCompleteFuelStop = onCompleteFuelStop,
                            onCompleteIntermediateStop = onCompleteIntermediateStop,
                            onEditEndpoints = viewModel::openRouteConfiguration,
                            onEditIntermediateStop = viewModel::editIntermediateStop,
                            onDeleteIntermediateStop = viewModel::deleteIntermediateStop,
                            onEditCngPlan = viewModel::editCngPlan,
                            onDeleteCngStop = viewModel::deleteCngStopFromSummary,
                            onStopNavigation = onStopNavigation,
                            onOpenOptions = openSettings,
                            onSaveParking = viewModel::requestSaveParking,
                        )
                    }
                }
            }
            }
            if (state.stage == PlannerStage.DESTINATION_SEARCH) SnackbarHost(voiceSnackbar)
        }
    }
}
}

@Composable
private fun OfflineConnectionIcon() {
    Icon(
        Icons.Rounded.CloudOff,
        contentDescription = "Modalità offline",
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Header(
    stage: PlannerStage,
    searchTarget: RouteEndpoint,
    navigationPhase: NavigationPhase,
    canNavigateBack: Boolean,
    systemUsesGestures: Boolean,
    offline: Boolean,
    onOpenOptions: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    val creationStep = stage.creationStep(searchTarget)
    val animatedProgress by animateFloatAsState(
        targetValue = (creationStep ?: 0) / 3f,
        label = "avanzamento-creazione-viaggio",
    )
    val title = when (stage) {
        PlannerStage.FOLLOW -> "Segui posizione"
        PlannerStage.CONFIGURE_ROUTE -> "Crea viaggio"
        PlannerStage.FAVORITE_PLACES -> "Posizioni preferite"
        PlannerStage.DESTINATION_SEARCH -> if (searchTarget == RouteEndpoint.INTERMEDIATE_STOP) {
            "Aggiungi tappa"
        } else {
            "Cerca posizione"
        }
        PlannerStage.MAP_POINT_PICKER -> "Scegli sulla mappa"
        PlannerStage.INTERMEDIATE_STOP_PREVIEW -> "Verifica tappa"
        PlannerStage.INTERMEDIATE_STOPS -> "Organizza le tappe"
        PlannerStage.PREVIEW -> "Personalizza viaggio"
        PlannerStage.CONFIGURE_CNG -> "Imposta tappa ${LocalPlanningFuel.current.abbreviation}"
        PlannerStage.CONFIGURE_PREDICTIVE -> "Imposta piano ${LocalPlanningFuel.current.abbreviation}"
        PlannerStage.VEHICLE_PROFILES -> "Profili dei mezzi"
        PlannerStage.SERVER_CONNECTION -> "Connessione al server"
        PlannerStage.OPTIONS -> "Impostazioni"
        PlannerStage.CNG_CANDIDATES -> "Seleziona tappa ${LocalPlanningFuel.current.abbreviation}"
        PlannerStage.PREDICTIVE_ITINERARY -> "Piano rifornimenti"
        PlannerStage.PREDICTIVE_STATUS -> "Autonomia ${LocalPlanningFuel.current.abbreviation}"
        PlannerStage.NAVIGATION_PREVIEW -> when (navigationPhase) {
            NavigationPhase.ROUTE_PREVIEW -> "Riepilogo viaggio"
            NavigationPhase.REROUTING -> "Ricalcolo percorso"
            NavigationPhase.GPS_LOST -> "Segnale GPS perso"
            NavigationPhase.ARRIVED -> "Destinazione raggiunta"
            else -> "Navigazione attiva"
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = if (stage == PlannerStage.OPTIONS ||
                        stage == PlannerStage.SERVER_CONNECTION) 4.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (stage == PlannerStage.OPTIONS ||
                    shouldShowHeaderBackButton(canNavigateBack, systemUsesGestures)) {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Indietro")
                    }
                } else {
                    Spacer(modifier = Modifier.width(12.dp))
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                if (stage != PlannerStage.OPTIONS) {
                    if (offline && stage != PlannerStage.MAP_POINT_PICKER) OfflineConnectionIcon()
                    IconButton(onClick = onOpenOptions) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Opzioni")
                    }
                }
            }
            if (creationStep != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Passaggio $creationStep di 3",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        listOf("Destinazione", "Percorso", "Riepilogo")[creationStep - 1],
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp),
                )
            }
        }
    }
}

private fun PlannerStage.creationStep(searchTarget: RouteEndpoint): Int? = when (this) {
    PlannerStage.FAVORITE_PLACES -> if (searchTarget == RouteEndpoint.INTERMEDIATE_STOP) 2 else 1
    PlannerStage.DESTINATION_SEARCH -> if (searchTarget == RouteEndpoint.INTERMEDIATE_STOP) {
        2
    } else {
        1
    }
    PlannerStage.INTERMEDIATE_STOP_PREVIEW -> 2
    PlannerStage.MAP_POINT_PICKER -> if (searchTarget == RouteEndpoint.INTERMEDIATE_STOP) 2 else 1
    PlannerStage.INTERMEDIATE_STOPS -> 2
    PlannerStage.PREVIEW,
    PlannerStage.CONFIGURE_CNG,
    PlannerStage.CONFIGURE_PREDICTIVE,
    PlannerStage.CNG_CANDIDATES,
    PlannerStage.PREDICTIVE_ITINERARY,
    PlannerStage.PREDICTIVE_STATUS -> 2
    PlannerStage.NAVIGATION_PREVIEW -> 3
    PlannerStage.FOLLOW,
    PlannerStage.CONFIGURE_ROUTE,
    PlannerStage.VEHICLE_PROFILES,
    PlannerStage.SERVER_CONNECTION,
    PlannerStage.OPTIONS -> null
}

@Composable
private fun PlannerFavorites(
    state: RoutePlannerUiState,
    viewModel: RoutePlannerViewModel,
    selectionEnabled: Boolean,
) {
    FavoritePlacesContent(
        target = state.favoritePlaceTarget,
        places = state.favoritePlaces,
        nameInput = state.favoritePlaceNameInput,
        editingPlaceId = state.editingFavoritePlaceId,
        draftCoordinate = state.favoriteDraftCoordinate,
        message = state.favoritePlaceMessage ?: state.message.takeIf { selectionEnabled },
        onNameChanged = viewModel::updateFavoritePlaceName,
        onSave = viewModel::saveFavoritePlace,
        onCancelEdit = viewModel::cancelFavoritePlaceEdit,
        onSelect = viewModel::selectFavoritePlace,
        onEdit = viewModel::editFavoritePlace,
        onDelete = viewModel::deleteFavoritePlace,
        selectionEnabled = selectionEnabled,
    )
}

@Composable
private fun PlannerConnection(state: RoutePlannerUiState, viewModel: RoutePlannerViewModel) {
    ServerConnectionContent(
        baseUrl = state.serverBaseUrlInput,
        username = state.serverUsernameInput,
        password = state.serverPasswordInput,
        allowInsecureHttp = state.serverAllowInsecureHttp,
        message = state.serverConnectionMessage ?: state.message.takeIf { state.stage == PlannerStage.SERVER_CONNECTION },
        onBaseUrlChanged = viewModel::updateServerBaseUrl,
        onUsernameChanged = viewModel::updateServerUsername,
        onPasswordChanged = viewModel::updateServerPassword,
        onAllowInsecureHttpChanged = viewModel::updateServerAllowInsecureHttp,
        onSave = viewModel::saveServerConnection,
    )
}

@Composable
private fun FavoritePlacesContent(
    target: RouteEndpoint,
    places: List<FavoritePlace>,
    nameInput: String,
    editingPlaceId: String?,
    draftCoordinate: Coordinate?,
    message: String?,
    onNameChanged: (String) -> Unit,
    onSave: () -> Unit,
    onCancelEdit: () -> Unit,
    onSelect: (String) -> Unit,
    onEdit: (String) -> Unit,
    onDelete: (String) -> Unit,
    selectionEnabled: Boolean,
) {
    val targetLabel = when (target) {
        RouteEndpoint.ORIGIN -> "partenza"
        RouteEndpoint.INTERMEDIATE_STOP -> "tappa"
        RouteEndpoint.DESTINATION -> "destinazione"
    }
    SettingsBody {
        if (selectionEnabled) { Text("Scegli la $targetLabel", style = MaterialTheme.typography.titleMedium) }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    if (editingPlaceId == null) {
                        "Salva posizione"
                    } else {
                        "Modifica luogo preferito"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (draftCoordinate == null) {
                    Text(
                        "Scegli una posizione o attendi il GPS per salvare un luogo.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = onNameChanged,
                        label = { Text("Nome") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { onSave() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "%.6f, %.6f".format(
                            Locale.US,
                            draftCoordinate.latitude,
                            draftCoordinate.longitude,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        if (editingPlaceId != null) {
                            CompassTextButton(onClick = onCancelEdit) { Text("Annulla") }
                        }
                        CompassButton(
                            onClick = onSave,
                            enabled = nameInput.isNotBlank(),
                        ) {
                            Text(if (editingPlaceId == null) "Salva" else "Aggiorna")
                        }
                    }
                }
                SettingsNote("Sul telefono vengono salvati solo il nome scelto e le coordinate.")
            }
        }
        Text(
            "Luoghi salvati",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
        )
        if (places.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Non hai ancora salvato alcun luogo preferito.",
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            places.forEach { place ->
                key(place.id) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Surface(
                                    shape = MaterialTheme.shapes.extraLarge,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ) {
                                    Box(
                                        modifier = Modifier.size(36.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(Icons.Rounded.BookmarkBorder, contentDescription = null)
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(place.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "%.6f, %.6f".format(
                                            Locale.US,
                                            place.location.latitude,
                                            place.location.longitude,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (selectionEnabled) {
                                    CompassButton(onClick = { onSelect(place.id) }) {
                                        Text("Usa")
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                if (!place.isParking) CompassTextButton(onClick = { onEdit(place.id) }) {
                                    Text("Modifica")
                                }
                                CompassTextButton(onClick = { onDelete(place.id) }) {
                                    Text("Elimina")
                                }
                            }
                        }
                    }
                }
        }
        }
        message?.let { text -> InlineError(text) }
    }
}

@Composable
private fun LoadingState(message: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(modifier = Modifier.height(12.dp))
            Text(message)
        }
    }
}

@Composable
private fun LoadingRouteState(route: RoutePreview, message: String) {
    Column(modifier = Modifier.fillMaxSize()) {
        RouteMap(
            route = route,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.55f),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.45f),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(modifier = Modifier.height(12.dp))
                Text(message)
                Text(
                    "Il calcolo usa distanze e tempi della rete stradale.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ErrorState(
    title: String,
    message: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Card {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(8.dp))
                Text(message)
                Spacer(modifier = Modifier.height(16.dp))
                CompassButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}
