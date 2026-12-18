package org.compass.cng.ui.route

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.AddLocationAlt
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.compass.cng.BuildConfig
import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.DestinationKind
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.domain.model.ResolvedDestination
import org.compass.cng.domain.model.OpeningState
import org.compass.cng.domain.model.PredictiveCngStation
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveItineraryStop
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RankedCngStation
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.vehicle.VehicleProfile
import org.compass.cng.domain.vehicle.VehicleProfiles
import org.compass.cng.navigation.NavigationRoute
import org.compass.cng.navigation.NavigationPhase
import org.compass.cng.navigation.NavigationRouteSource
import org.compass.cng.navigation.NavigationState
import org.compass.cng.ui.map.RouteMap
import org.compass.cng.ui.map.RoutePointPickerMap
import org.compass.cng.R
import org.compass.cng.ui.settings.FuelOptions
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.ui.settings.GeneralSettings
import org.compass.cng.ui.settings.SettingsSection
import org.compass.cng.ui.settings.SettingsBody
import org.compass.cng.ui.settings.SettingsList
import org.compass.cng.ui.settings.SettingsNote
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassTextButton
import org.compass.cng.ui.theme.compassSemanticColors

private val LocalPlanningFuel = staticCompositionLocalOf { FuelType.CNG }

private val INTERMEDIATE_STOP_ACTION_HEIGHT = 56.dp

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

@Composable
private fun PreviewContent(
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
private fun IntermediateStopPreviewContent(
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
private fun MapPointPickerContent(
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
private fun IntermediateStopsContent(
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
private fun NavigationPreviewContent(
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

@Composable
private fun ConfigureRouteContent(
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
private fun RouteEndpointSelector(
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
            displayName != "Non selezionata" &&
            selectedMethod != RouteLocationMethod.CURRENT_LOCATION
        ) {
            Text(
                displayName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (selectedMethod == RouteLocationMethod.SEARCH && attributions.isNotEmpty()) {
                Text(
                    "Risultato fornito da ${attributions.joinToString()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val methods = listOf(
            RouteLocationMethod.CURRENT_LOCATION,
            RouteLocationMethod.FAVORITES,
            RouteLocationMethod.SEARCH,
            RouteLocationMethod.COORDINATES,
        )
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
                    }
                    val icon = when (method) {
                        RouteLocationMethod.CURRENT_LOCATION -> Icons.Rounded.MyLocation
                        RouteLocationMethod.FAVORITES -> Icons.Rounded.BookmarkBorder
                        RouteLocationMethod.SEARCH -> Icons.Rounded.Search
                        RouteLocationMethod.COORDINATES -> Icons.Rounded.Map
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
                            onClick = {
                                when (method) {
                                    RouteLocationMethod.CURRENT_LOCATION ->
                                        onUseCurrentLocation(endpoint)
                                    RouteLocationMethod.SEARCH -> onSearch(endpoint)
                                    RouteLocationMethod.COORDINATES -> onCoordinates(endpoint)
                                    RouteLocationMethod.FAVORITES -> onFavorites(endpoint)
                                }
                            },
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
                            onClick = {
                                when (method) {
                                    RouteLocationMethod.CURRENT_LOCATION ->
                                        onUseCurrentLocation(endpoint)
                                    RouteLocationMethod.SEARCH -> onSearch(endpoint)
                                    RouteLocationMethod.COORDINATES -> onCoordinates(endpoint)
                                    RouteLocationMethod.FAVORITES -> onFavorites(endpoint)
                                }
                            },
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
private fun CurrentLocationChoiceButton(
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

@Composable
private fun DestinationSearchContent(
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

@Composable
private fun ServerConnectionContent(
    baseUrl: String,
    username: String,
    password: String,
    allowInsecureHttp: Boolean,
    message: String?,
    onBaseUrlChanged: (String) -> Unit,
    onUsernameChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onAllowInsecureHttpChanged: (Boolean) -> Unit,
    onSave: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    if (BuildConfig.COMPASS_OIDC_ENABLED) {
        org.compass.cng.auth.OidcConnectionContent(onContinue = onSave)
        return
    }
    val usesHttp = baseUrl.trim().startsWith("http://", ignoreCase = true)
    SettingsBody {
        SettingsNote("Usa HTTPS. La password è protetta da Android Keystore.")
        OutlinedTextField(
            value = baseUrl,
            onValueChange = onBaseUrlChanged,
            label = { Text("Endpoint API") },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
            ),
            keyboardActions = KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Down) },
            ),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = username,
            onValueChange = onUsernameChanged,
            label = { Text("Nome utente") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Down) },
            ),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChanged,
            label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onDone = { focusManager.clearFocus() },
            ),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (usesHttp && BuildConfig.DEBUG) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = allowInsecureHttp,
                        onCheckedChange = onAllowInsecureHttpChanged,
                    )
                    Column(modifier = Modifier.padding(start = 8.dp)) {
                        Text("Consenti HTTP non cifrato", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Le credenziali possono essere intercettate. Usalo solo come fallback.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.compassSemanticColors.onWarningContainer,
                        )
                    }
                }
            }
        }
        message?.let { error -> InlineError(error) }
        CompassButton(onClick = onSave, modifier = Modifier.fillMaxWidth()) {
            Text("Salva e connetti")
        }
    }
}

@Composable
private fun VehicleProfilesContent(state: RoutePlannerUiState, viewModel: RoutePlannerViewModel) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    val profiles = state.vehicleProfiles
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CompassTextButton(
            onClick = viewModel::clearVehicleProfileSelection,
            enabled = profiles.selectedProfileId != null,
        ) { Text(stringResource(R.string.fuel_no_vehicle)) }
        profiles.profiles.forEach { profile ->
            Text(profile.name, style = MaterialTheme.typography.titleSmall)
            Text(
                "${profile.fuelType.abbreviation} ${formatKilometers(profile.effectiveCngRangeKm)} · " +
                    "benzina ${formatKilometers(profile.effectiveGasolineRangeKm)}",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val selected = profiles.selectedProfileId == profile.id
                CompassTextButton(
                    onClick = { viewModel.selectVehicleProfile(profile.id) },
                    enabled = !selected,
                ) { Text(if (selected) "Selezionato" else "Seleziona") }
                CompassTextButton(onClick = { viewModel.editVehicleProfile(profile); editing = true }) {
                    Text("Modifica")
                }
                CompassTextButton(onClick = { deleting = profile.id }) { Text("Elimina") }
            }
        }
        if (editing) {
            VehicleProfileFields(
                state.vehicleProfileNameInput, viewModel::updateVehicleProfileName,
                state.vehicleProfileFuel, viewModel::updateVehicleProfileFuel,
                state.vehicleProfileCngRangeInput, viewModel::updateVehicleProfileCngRange,
                state.vehicleProfileCngReserveInput, viewModel::updateVehicleProfileCngReserve,
                state.vehicleProfileGasolineRangeInput, viewModel::updateVehicleProfileGasolineRange,
                state.vehicleProfileGasolineReserveInput, viewModel::updateVehicleProfileGasolineReserve,
            )
            state.message?.let { InlineError(it) }
            Row {
                CompassButton(onClick = { if (viewModel.saveVehicleProfile()) editing = false }) {
                    Text("Salva")
                }
                CompassTextButton(onClick = { editing = false; viewModel.editVehicleProfile(null) }) {
                    Text("Annulla")
                }
            }
        } else {
            CompassTextButton(onClick = { viewModel.editVehicleProfile(null); editing = true }) {
                Text("Aggiungi veicolo")
            }
        }
    }
    deleting?.let { id ->
        ConfirmVehicleDeletion(onDismiss = { deleting = null }, onDelete = {
            viewModel.deleteVehicleProfile(id)
            deleting = null
        })
    }
}

@Composable
private fun ConfirmVehicleDeletion(onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Eliminare il veicolo?") },
        confirmButton = { CompassTextButton(onClick = onDelete) { Text("Elimina") } },
        dismissButton = { CompassTextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

@Composable
private fun VehicleProfileFields(
    name: String, onName: (String) -> Unit,
    fuel: FuelType?, onFuel: (FuelType) -> Unit,
    range: String, onRange: (String) -> Unit,
    reserve: String, onReserve: (String) -> Unit,
    gasolineRange: String, onGasolineRange: (String) -> Unit,
    gasolineReserve: String, onGasolineReserve: (String) -> Unit,
) {
    OutlinedTextField(
        value = name, onValueChange = onName, label = { Text("Nome del veicolo") },
        singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    FuelOptions(fuel, onSelect = onFuel)
    val product = fuel?.abbreviation.orEmpty()
    VehicleProfileNumberField(range, onRange, stringResource(R.string.fuel_range_full, product))
    VehicleProfileNumberField(reserve, onReserve, stringResource(R.string.fuel_range_reserve, product))
    VehicleProfileNumberField(gasolineRange, onGasolineRange, "Autonomia benzina piena (km)")
    VehicleProfileNumberField(gasolineReserve, onGasolineReserve, "Riserva benzina (km)")
}

@Composable
private fun VehicleProfileNumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

private enum class VehiclePanel { PARAMETERS, PROFILES, FORM }

@Composable
private fun ConfigurePredictiveContent(
    cngAvailable: Boolean,
    route: RoutePreview,
    effectiveRangeInput: String,
    remainingRangeInput: String,
    reserveRangeInput: String,
    remainingGasolineRangeInput: String,
    effectiveGasolineRangeInput: String,
    gasolineReserveRangeInput: String,
    vehicleProfiles: VehicleProfiles,
    detourInput: String,
    message: String?,
    onEffectiveRangeChanged: (String) -> Unit,
    onRemainingRangeChanged: (String) -> Unit,
    onReserveRangeChanged: (String) -> Unit,
    onRemainingGasolineRangeChanged: (String) -> Unit,
    onSelectVehicleProfile: (String) -> Unit,
    onUseCustomVehicleValues: () -> Unit,
    onEditVehicleProfile: (VehicleProfile?) -> Unit,
    onDeleteVehicleProfile: (String) -> Unit,
    vehicleProfileNameInput: String,
    effectiveFuel: FuelType,
    vehicleProfileFuel: FuelType?,
    onVehicleProfileFuel: (FuelType) -> Unit,
    vehicleProfileCngRangeInput: String,
    vehicleProfileCngReserveInput: String,
    vehicleProfileGasolineRangeInput: String,
    vehicleProfileGasolineReserveInput: String,
    onVehicleProfileNameChanged: (String) -> Unit,
    onVehicleProfileCngRangeChanged: (String) -> Unit,
    onVehicleProfileCngReserveChanged: (String) -> Unit,
    onVehicleProfileGasolineRangeChanged: (String) -> Unit,
    onVehicleProfileGasolineReserveChanged: (String) -> Unit,
    onSaveVehicleProfile: () -> Unit,
    onDetourChanged: (String) -> Unit,
    onAddIntermediateStop: () -> Unit,
    onEvaluate: () -> Unit,
) {
    val selectedVehicleName = vehicleProfiles.selectedProfile?.name
    var deletingVehicle by rememberSaveable { mutableStateOf<String?>(null) }
    deletingVehicle?.let { id ->
        ConfirmVehicleDeletion(onDismiss = { deletingVehicle = null }, onDelete = {
            onDeleteVehicleProfile(id)
            deletingVehicle = null
        })
    }
    var vehiclePanel by rememberSaveable { mutableStateOf(VehiclePanel.PARAMETERS) }
    val reserveFocus = remember { FocusRequester() }
    val effectiveRangeFocus = remember { FocusRequester() }
    val detourFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(message, vehicleProfileNameInput) {
        if (
            vehiclePanel == VehiclePanel.FORM &&
            vehicleProfileNameInput.isBlank() &&
            message?.startsWith("Profilo ") == true
        ) {
            vehiclePanel = VehiclePanel.PROFILES
        }
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            RouteMap(
                route = route,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp),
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
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Rifornimento predittivo",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Inserisci una stima reale dell'autonomia residua. Compass non legge ancora il livello del veicolo e non inventa questo dato.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (vehiclePanel == VehiclePanel.PARAMETERS) item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Profilo veicolo",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                CompassOutlinedButton(
                    onClick = { vehiclePanel = VehiclePanel.PROFILES },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(selectedVehicleName?.let { "Mezzo: $it" } ?: "Carica o crea profilo")
                }
                CompassTextButton(
                    onClick = onUseCustomVehicleValues,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Continua senza profilo") }
            }
        }
        if (vehiclePanel == VehiclePanel.PROFILES) item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Scegli un mezzo",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                if (vehicleProfiles.profiles.isEmpty()) {
                    Text(
                        "Nessun profilo salvato.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                vehicleProfiles.profiles.forEach { profile ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(profile.name, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${profile.fuelType.abbreviation} ${formatKilometers(profile.effectiveCngRangeKm)} · " +
                                    "riserva ${formatKilometers(profile.cngReserveKm)}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CompassButton(
                                    onClick = {
                                        onSelectVehicleProfile(profile.id)
                                        vehiclePanel = VehiclePanel.PARAMETERS
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("Usa") }
                                CompassOutlinedButton(
                                    onClick = {
                                        onEditVehicleProfile(profile)
                                        vehiclePanel = VehiclePanel.FORM
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("Modifica") }
                                CompassTextButton(onClick = { deletingVehicle = profile.id }) {
                                    Text("Elimina")
                                }
                            }
                        }
                    }
                }
                CompassButton(
                    onClick = {
                        onEditVehicleProfile(null)
                        vehiclePanel = VehiclePanel.FORM
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Aggiungi veicolo") }
                CompassTextButton(
                    onClick = { vehiclePanel = VehiclePanel.PARAMETERS },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Torna ai parametri") }
            }
        }
        if (vehiclePanel == VehiclePanel.FORM) item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Dati del mezzo",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                VehicleProfileFields(
                    vehicleProfileNameInput, onVehicleProfileNameChanged,
                    vehicleProfileFuel, onVehicleProfileFuel,
                    vehicleProfileCngRangeInput, onVehicleProfileCngRangeChanged,
                    vehicleProfileCngReserveInput, onVehicleProfileCngReserveChanged,
                    vehicleProfileGasolineRangeInput, onVehicleProfileGasolineRangeChanged,
                    vehicleProfileGasolineReserveInput, onVehicleProfileGasolineReserveChanged,
                )
                message?.let { InlineError(it) }
                CompassButton(
                    onClick = onSaveVehicleProfile,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Salva modifiche") }
                CompassTextButton(
                    onClick = { vehiclePanel = VehiclePanel.PROFILES },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Annulla") }
            }
        }
        if (vehiclePanel == VehiclePanel.PARAMETERS) item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactPlanField(
                        value = remainingRangeInput,
                        onValueChange = onRemainingRangeChanged,
                        label = "${effectiveFuel.abbreviation} residuo (km)",
                        modifier = Modifier.weight(1f),
                    )
                    CompactPlanField(
                        value = reserveRangeInput,
                        onValueChange = onReserveRangeChanged,
                        label = "Riserva (km)",
                        modifier = Modifier.weight(1f).focusRequester(reserveFocus),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactPlanField(
                        value = effectiveRangeInput,
                        onValueChange = onEffectiveRangeChanged,
                        label = "Autonomia piena (km)",
                        modifier = Modifier.weight(1f).focusRequester(effectiveRangeFocus),
                    )
                    CompactPlanField(
                        value = detourInput,
                        onValueChange = onDetourChanged,
                        label = "Deviazione max (min)",
                        modifier = Modifier.weight(1f).focusRequester(detourFocus),
                    )
                }
                message?.let { InlineError(it) }
                CompassOutlinedButton(
                    onClick = onAddIntermediateStop,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.AddLocationAlt, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Inserisci tappa intermedia")
                }
                CompassButton(
                    onClick = onEvaluate,
                    enabled = cngAvailable,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Conferma e calcola piano")
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun CompactPlanField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        modifier = modifier,
    )
}

@Composable
private fun ConfigureCngContent(
    cngAvailable: Boolean,
    route: RoutePreview,
    rangeInput: String,
    detourInput: String,
    message: String?,
    onRangeChanged: (String) -> Unit,
    onDetourChanged: (String) -> Unit,
    onSearch: () -> Unit,
) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            RouteMap(
                route = route,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
            )
        }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Tipo di tappa", style = MaterialTheme.typography.labelLarge)
                    Text(
                        "${LocalPlanningFuel.current.abbreviation}",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Le stazioni chiuse all'orario di arrivo vengono escluse; gli orari mancanti restano sconosciuti.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = detourInput,
                    onValueChange = onDetourChanged,
                    label = { Text("Deviazione massima (minuti)") },
                    supportingText = { Text("Sono ammessi solo i risultati entro questo limite.") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = rangeInput,
                    onValueChange = onRangeChanged,
                    label = { Text("Autonomia ${LocalPlanningFuel.current.abbreviation} residua (km)") },
                    supportingText = { Text("Usata per costruire il corridoio di ricerca.") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                message?.let { InlineError(it) }
                CompassButton(onClick = onSearch, enabled = cngAvailable, modifier = Modifier.fillMaxWidth()) {
                    Text("Cerca stazioni Metano")
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun CandidateContent(
    cngAvailable: Boolean,
    rankedStations: RankedCngStations,
    predictiveSuggestion: PredictiveCngSuggestion?,
    pendingStation: RankedCngStation?,
    message: String?,
    onSelect: (RankedCngStation) -> Unit,
) {
    var selectedStationId by remember(rankedStations) { mutableStateOf<String?>(null) }
    val orderedCandidates = remember(rankedStations.candidates) {
        orderCngCandidatesForSelection(rankedStations.candidates)
    }
    val priceTiers = remember(rankedStations.candidates) {
        rankVisibleCngPrices(rankedStations.candidates)
    }
    LaunchedEffect(orderedCandidates, priceTiers) {
        Log.i(
            CNG_CANDIDATE_UI_LOG_TAG,
            "candidate_order detour_minutes=" +
                orderedCandidates.joinToString(",") {
                    "%.3f".format(Locale.ROOT, it.detourMinutes)
                } +
                " monotonic=" + orderedCandidates.zipWithNext().all { (first, second) ->
                    first.detourMinutes <= second.detourMinutes
                } +
                " price_tiers=" + CandidatePriceTier.entries.joinToString(",") { tier ->
                    "${tier.name.lowercase(Locale.ROOT)}:${priceTiers.values.count { it == tier }}"
                },
        )
    }
    Column(modifier = Modifier.fillMaxSize()) {
        RouteMap(
            route = rankedStations.baseRoute,
            candidateStations = orderedCandidates,
            selectedCandidateStationId = selectedStationId,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.38f),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    if (predictiveSuggestion == null) {
                        "${rankedStations.candidates.size} stazioni idonee"
                    } else {
                        "${rankedStations.candidates.size} stazioni raggiungibili"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Deviazione ≤ ${formatMinutesLimit(rankedStations.maximumDetourMinutes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                predictiveSuggestion?.let { suggestion ->
                    Text(
                        "Utilizzabili ${formatKilometers(suggestion.rangeBasis.usableRangeBeforeReserveKm)} prima della riserva",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        message?.let {
            InlineError(
                message = it,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (rankedStations.candidates.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.62f),
                contentAlignment = Alignment.Center,
            ) {
                Text("Nessuna stazione rispetta il limite impostato.")
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.62f),
            ) {
                itemsIndexed(
                    items = orderedCandidates,
                    key = { _, station -> station.mimitStationId },
                ) { index, station ->
                    CandidateCard(
                        station = station,
                        displayRank = index + 1,
                        priceTier = priceTiers[station.mimitStationId],
                        predictiveStation = predictiveSuggestion
                            ?.candidates
                            ?.firstOrNull {
                                it.station.mimitStationId == station.mimitStationId
                            },
                        selecting = pendingStation?.mimitStationId == station.mimitStationId,
                        enabled = cngAvailable && pendingStation == null,
                        onHighlight = { selectedStationId = station.mimitStationId },
                        onChoose = { onSelect(station) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CandidateCard(
    station: RankedCngStation,
    displayRank: Int,
    priceTier: CandidatePriceTier?,
    predictiveStation: PredictiveCngStation?,
    selecting: Boolean,
    enabled: Boolean,
    onHighlight: () -> Unit,
    onChoose: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    Card(
        onClick = onHighlight,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Row(modifier = Modifier.weight(1f)) {
                    RankingBadge(displayRank)
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            station.name ?: "Stazione MIMIT ${station.mimitStationId}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            listOfNotNull(station.municipality, station.province).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                OpeningBadge(station.opening.state)
            }

            predictiveStation?.let { predictive ->
                Text(
                    "All'arrivo: ${formatKilometers(predictive.estimatedRemainingRangeAtArrivalKm)} di autonomia · ${formatSignedKilometers(predictive.reserveMarginAtArrivalKm)} sulla riserva",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                CandidateMetric("Deviazione", formatDetour(station.detourMinutes))
                CandidateMetric("Da partenza", formatDistance(station.distanceFromPreviousWaypointMeters))
                CandidateMetric("Arrivo", formatTime(station.stationEta))
            }

            Text(
                station.opening.openingHours ?: "Orari non disponibili",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    station.price?.let { price ->
                        CandidatePrice(
                            price = price,
                            tier = priceTier ?: CandidatePriceTier.OTHER,
                        )
                        Text(
                            "Rilevato ${formatDateTime(price.observedAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } ?: Text(
                        "Prezzo ${LocalPlanningFuel.current.abbreviation} non disponibile",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    station.phone?.let { phone ->
                        CompassTextButton(
                            onClick = {
                                uriHandler.openUri("tel:${phone.filterPhoneCharacters()}")
                            },
                        ) {
                            Text("Chiama")
                        }
                    }
                    CompassButton(onClick = onChoose, enabled = enabled) {
                        if (selecting) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .width(18.dp)
                                    .height(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Calcolo…")
                        } else {
                            Text("Scegli")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PredictiveItineraryContent(
    cngAvailable: Boolean,
    suggestion: PredictiveCngSuggestion,
    calculating: Boolean,
    message: String?,
    onCalculateRoute: () -> Unit,
) {
    val itinerary = requireNotNull(suggestion.itinerary)
    Column(modifier = Modifier.fillMaxSize()) {
        RouteMap(
            route = suggestion.baseRoute,
            cngStops = itinerary.stops.map { it.station.location },
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.36f),
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.64f),
        ) {
            item(key = "plan-summary") {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "${itinerary.stops.size} rifornimenti pianificati",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Ogni tappa presume un pieno fino a ${formatKilometers(suggestion.rangeBasis.effectiveCngRangeKm)}; tutte le tratte conservano ${formatKilometers(suggestion.rangeBasis.reserveCngRangeKm)} di riserva.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Distanze stradali · deviazione per stazione ≤ ${formatMinutesLimit(suggestion.maximumDetourMinutes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    message?.let { InlineError(it) }
                }
            }
            itemsIndexed(
                items = itinerary.stops,
                key = { _, stop -> stop.station.mimitStationId },
            ) { _, stop ->
                PredictiveItineraryStopCard(stop)
            }
            item(key = "destination-leg") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "Ultima tratta · destinazione",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "${formatDistance(itinerary.destinationLeg.distanceMeters)} · arrivo ${formatTime(itinerary.destinationLeg.destinationEta)}",
                        )
                        Text(
                            "Autonomia stimata all'arrivo ${formatKilometers(itinerary.destinationLeg.estimatedRemainingRangeAtArrivalKm)} · ${formatSignedKilometers(itinerary.destinationLeg.reserveMarginAtArrivalKm)} sulla riserva",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            item(key = "calculate-route") {
                CompassButton(
                    onClick = onCalculateRoute,
                    enabled = cngAvailable && !calculating,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    if (calculating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Verifico tutte le tratte…")
                    } else {
                        Text("Calcola percorso con ${itinerary.stops.size} soste")
                    }
                }
            }
        }
    }
}

@Composable
private fun PredictiveItineraryStopCard(stop: PredictiveItineraryStop) {
    val uriHandler = LocalUriHandler.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Rifornimento ${stop.sequence} · ${stop.station.name ?: "MIMIT ${stop.station.mimitStationId}"}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        listOfNotNull(
                            stop.station.municipality,
                            stop.station.province,
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OpeningBadge(stop.opening.state)
            }
            Text(
                "Tratta precedente ${formatDistance(stop.legDistanceMeters)} · arrivo ${formatTime(stop.arrivalAt)}",
            )
            Text(
                "Autonomia all'arrivo ${formatKilometers(stop.estimatedRemainingRangeAtArrivalKm)} · ${formatSignedKilometers(stop.reserveMarginAtArrivalKm)} sulla riserva",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                stop.opening.openingHours ?: "Orari non disponibili",
                style = MaterialTheme.typography.bodySmall,
            )
            stop.price?.let { price ->
                Text(
                    "${formatPrice(price)} · rilevato ${formatDateTime(price.observedAt)}",
                    style = MaterialTheme.typography.bodySmall,
                )
            } ?: Text(
                "Prezzo ${LocalPlanningFuel.current.abbreviation} non disponibile",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            stop.phone?.let { phone ->
                CompassTextButton(
                    onClick = { uriHandler.openUri("tel:${phone.filterPhoneCharacters()}") },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Chiama")
                }
            }
        }
    }
}

@Composable
private fun PredictiveStatusContent(
    suggestion: PredictiveCngSuggestion,
    onChangeInputs: () -> Unit,
    onUseGasolineFallback: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        RouteMap(
            route = suggestion.baseRoute,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.48f),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.52f)
                .padding(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val status = predictiveStatusCopy(suggestion.state, LocalPlanningFuel.current)
                    Text(
                        status.first,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(status.second)
                    Text(
                        "Residua stimata ${formatKilometers(suggestion.rangeBasis.estimatedRemainingCngRangeKm)} · riserva ${formatKilometers(suggestion.rangeBasis.reserveCngRangeKm)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Percorso rimanente ${formatKilometers(suggestion.rangeBasis.remainingRouteDistanceKm)} · intervallo utilizzabile ${formatKilometers(suggestion.rangeBasis.usableRangeBeforeReserveKm)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Stima fornita dal conducente",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    suggestion.gasolineFallback?.let { fallback ->
                        Text(
                            "Benzina necessaria stimata " +
                                "${formatKilometers(fallback.requiredGasolineRangeKm)} · " +
                                "margine sulla riserva " +
                                formatKilometers(fallback.gasolineMarginAtDestinationKm),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        CompassButton(
                            onClick = onUseGasolineFallback,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Continua con fallback benzina")
                        }
                    }
                    CompassButton(onClick = onChangeInputs, modifier = Modifier.fillMaxWidth()) {
                        Text("Modifica autonomia")
                    }
                }
            }
        }
    }
}

private val RouteTravelMode.label: String
    get() = when (this) {
        RouteTravelMode.DRIVING -> "Auto"
        RouteTravelMode.WALKING -> "A piedi"
        RouteTravelMode.CYCLING -> "Bici"
    }

private val RouteTravelMode.navigationLabel: String
    get() = when (this) {
        RouteTravelMode.DRIVING -> "in auto"
        RouteTravelMode.WALKING -> "a piedi"
        RouteTravelMode.CYCLING -> "in bici"
    }

private val RouteTravelMode.icon: ImageVector
    get() = when (this) {
        RouteTravelMode.DRIVING -> Icons.Rounded.Navigation
        RouteTravelMode.WALKING -> Icons.AutoMirrored.Rounded.DirectionsWalk
        RouteTravelMode.CYCLING -> Icons.AutoMirrored.Rounded.DirectionsBike
    }

@Composable
private fun RouteSummary(route: RoutePreview, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SummaryValue(label = "Distanza", value = formatDistance(route.distanceMeters))
            SummaryValue(label = "Durata", value = formatDuration(route.durationSeconds))
            if (route.travelMode != RouteTravelMode.DRIVING) {
                SummaryValue(label = "Modalità", value = route.travelMode.label)
            }
        }
    }
}

@Composable
private fun SummaryValue(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RankingBadge(rank: Int) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            "#$rank",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

@Composable
private fun OpeningBadge(state: OpeningState) {
    val semanticColors = MaterialTheme.compassSemanticColors
    val (label, containerColor, contentColor) = when (state) {
        OpeningState.OPEN -> Triple(
            "Aperto all'arrivo",
            semanticColors.successContainer,
            semanticColors.onSuccessContainer,
        )
        OpeningState.CLOSED -> Triple(
            "Chiuso all'arrivo",
            semanticColors.warningContainer,
            semanticColors.onWarningContainer,
        )
        OpeningState.UNKNOWN -> Triple(
            "Orario sconosciuto",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Surface(color = containerColor, shape = MaterialTheme.shapes.small) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun CandidatePrice(price: CngPrice, tier: CandidatePriceTier) {
    val semanticColors = MaterialTheme.compassSemanticColors
    val (containerColor, contentColor) = when (tier) {
        CandidatePriceTier.CHEAPEST ->
            semanticColors.successContainer to semanticColors.onSuccessContainer
        CandidatePriceTier.SECOND_CHEAPEST ->
            semanticColors.warningContainer to semanticColors.onWarningContainer
        CandidatePriceTier.OTHER ->
            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.wrapContentWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "Prezzo Metano",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                formatPrice(price),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun CandidateMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun InlineError(message: String, modifier: Modifier = Modifier) {
    Text(
        message,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        modifier = modifier,
    )
}

internal fun formatDistance(distanceMeters: Double): String = if (distanceMeters >= 1_000) {
    String.format(Locale.ITALY, "%.1f km", distanceMeters / 1_000)
} else {
    "${distanceMeters.toInt()} m"
}

internal fun formatDuration(durationSeconds: Double): String {
    val totalMinutes = (durationSeconds / 60).toInt()
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (hours > 0) "${hours} h ${minutes} min" else "$minutes min"
}

internal fun formatAddedDuration(durationSeconds: Double): String =
    if (durationSeconds > 0.0 && durationSeconds < 60.0) {
        "<1 min"
    } else if (durationSeconds <= 0.0) {
        "0 min"
    } else {
        "+${formatDuration(durationSeconds)}"
    }

internal fun formatTripStopSummary(
    totalStopCount: Int,
    cngStopCount: Int,
    ordinaryStopCount: Int,
    fuel: FuelType = FuelType.CNG,
): String = buildList {
    add("$totalStopCount ${if (totalStopCount == 1) "tappa totale" else "tappe totali"}")
    if (cngStopCount > 0) {
        add("$cngStopCount ${if (cngStopCount == 1) "rifornimento" else "rifornimenti"} ${fuel.abbreviation}")
    }
    if (ordinaryStopCount > 0) {
        add(
            "$ordinaryStopCount " +
                if (ordinaryStopCount == 1) "tappa del viaggio" else "tappe del viaggio",
        )
    }
}.joinToString(" · ")

internal fun ordinaryStopsForSummary(
    stops: List<PlannedIntermediateStop>,
): List<PlannedIntermediateStop> = stops.filterNot { it.isCng }

internal enum class IntermediateStopAddAction(val label: String) {
    FAVORITES("Preferiti"),
    SEARCH("Cerca"),
    MAP("Mappa"),
    CNG("Sosta CNG"),
}

internal fun intermediateStopActionRows(
    mode: IntermediateStopsMode,
    supportsCng: Boolean = true,
): List<List<IntermediateStopAddAction>> = when (mode) {
    IntermediateStopsMode.ROUTE -> if (supportsCng) listOf(
        listOf(
            IntermediateStopAddAction.FAVORITES,
            IntermediateStopAddAction.SEARCH,
        ),
        listOf(
            IntermediateStopAddAction.MAP,
            IntermediateStopAddAction.CNG,
        ),
    ) else listOf(
        listOf(IntermediateStopAddAction.FAVORITES, IntermediateStopAddAction.SEARCH),
        listOf(IntermediateStopAddAction.MAP),
    )
    IntermediateStopsMode.CNG_PLAN -> listOf(
        listOf(
            IntermediateStopAddAction.FAVORITES,
            IntermediateStopAddAction.SEARCH,
        ),
        listOf(
            IntermediateStopAddAction.MAP,
        ),
    )
}

private fun formatDetour(minutes: Double): String = String.format(Locale.ITALY, "+%.1f min", minutes)

private fun formatMinutesLimit(minutes: Double): String = String.format(Locale.ITALY, "%.0f min", minutes)

private fun formatKilometers(kilometers: Double): String = String.format(
    Locale.ITALY,
    "%.1f km",
    kilometers,
)

private fun formatSignedKilometers(kilometers: Double): String = String.format(
    Locale.ITALY,
    "%+.1f km",
    kilometers,
)

private fun formatTime(value: OffsetDateTime): String = DateTimeFormatter.ofPattern("HH:mm")
    .format(value.atZoneSameInstant(ZoneId.systemDefault()))

private fun formatDateTime(value: OffsetDateTime): String =
    DateTimeFormatter.ofPattern("dd/MM HH:mm")
        .format(value.atZoneSameInstant(ZoneId.systemDefault()))

private fun formatPrice(price: CngPrice): String = String.format(
    Locale.ITALY,
    "%.3f %s/%s",
    price.unitPrice,
    price.currency,
    price.unit,
)


private fun predictiveStatusCopy(state: PredictiveSuggestionState, fuel: FuelType): Pair<String, String> = when (state) {
    PredictiveSuggestionState.NOT_NEEDED -> Pair(
        "Rifornimento non necessario",
        "La destinazione è raggiungibile conservando la riserva impostata.",
    )
    PredictiveSuggestionState.NO_REACHABLE_STATION -> Pair(
        "Nessuna stazione raggiungibile",
        "Con questa stima non risulta una stazione raggiungibile prima della riserva. Non proseguire facendo affidamento su questo itinerario.",
    )
    PredictiveSuggestionState.NO_ELIGIBLE_STATION -> Pair(
        "Nessuna stazione idonea",
        "Esistono stazioni raggiungibili, ma nessuna rispetta disponibilità e deviazione massima.",
    )
    PredictiveSuggestionState.NO_COMPLETE_ITINERARY -> Pair(
        "Viaggio ${fuel.abbreviation} non completabile",
        "Esiste una prima stazione raggiungibile, ma non una catena completa di rifornimenti che conservi la riserva fino alla destinazione. Non fare affidamento su questo itinerario.",
    )
    PredictiveSuggestionState.SUGGESTED -> error("suggested results use the itinerary screen")
    PredictiveSuggestionState.GASOLINE_FALLBACK -> Pair(
        "Fallback benzina disponibile",
        "Non esiste un itinerario completo con il carburante selezionato, ma la rotta diretta è stimata percorribile usando la benzina e conservando entrambe le riserve.",
    )
}

private fun String.filterPhoneCharacters(): String = filter { it.isDigit() || it == '+' }

private val TRIP_LOCATION_OPTION_HEIGHT = 56.dp
private val TRIP_COMPACT_BUTTON_PADDING = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
private const val CNG_CANDIDATE_UI_LOG_TAG = "CompassCngCandidates"
