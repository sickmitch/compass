package org.compass.cng.ui.route

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.LocalParking
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import org.compass.cng.ui.theme.CompassBlockSpacing
import org.compass.cng.ui.theme.CompassButtonRow
import org.compass.cng.ui.theme.CompassCard
import org.compass.cng.ui.theme.CompassCardDivider
import org.compass.cng.ui.theme.CompassEmptyState
import org.compass.cng.ui.theme.CompassIconBadge
import org.compass.cng.ui.theme.CompassLoadingState
import org.compass.cng.ui.theme.CompassMapSheetLayout
import org.compass.cng.ui.theme.CompassOutlinedButton
import org.compass.cng.ui.theme.CompassPaddedCard
import org.compass.cng.ui.theme.CompassSection
import org.compass.cng.ui.theme.CompassSheetBody
import org.compass.cng.ui.theme.CompassTitleBlock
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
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
import org.compass.cng.ui.settings.SettingsPage
import org.compass.cng.ui.settings.SettingsBody
import org.compass.cng.ui.settings.SettingsList
import org.compass.cng.ui.settings.SettingsNote
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassDialogActions

internal val LocalPlanningFuel = staticCompositionLocalOf { FuelType.CNG }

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
    var settingsPageName by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsOpenedDirectly by rememberSaveable { mutableStateOf(false) }
    var licensesExpanded by rememberSaveable { mutableStateOf(false) }
    var exitConfirmationVisible by rememberSaveable { mutableStateOf(false) }
    val settingsPage = settingsPageName?.let { name -> SettingsPage.entries.firstOrNull { it.name == name } }
    val openSettings: () -> Unit = {
        settingsPageName = null
        settingsOpenedDirectly = false
        viewModel.openOptions()
    }
    LaunchedEffect(state.stage) {
        if (state.stage != PlannerStage.OPTIONS) {
            settingsPageName = null
            settingsOpenedDirectly = false
        }
    }
    val leaveTrip: () -> Unit = {
        exitConfirmationVisible = false
        onStopNavigation()
    }
    val onBack: () -> Unit = {
        when {
            state.stage == PlannerStage.OPTIONS && settingsPage != null && !settingsOpenedDirectly ->
                settingsPageName = null
            shouldStopNavigationOnBack(state.stage, viewModel.navigationState.value.phase) ->
                onStopNavigation()
            viewModel.backLeavesTrip() -> leaveTrip()
            else -> viewModel.navigateBack()
        }
    }
    val onClose: () -> Unit = {
        if (viewModel.uiState.value.baseRoute != null) exitConfirmationVisible = true else leaveTrip()
    }
    if (exitConfirmationVisible) {
        AlertDialog(
            onDismissRequest = { exitConfirmationVisible = false },
            title = { Text("Annullare il viaggio?") },
            text = { Text("Il percorso calcolato verrà chiuso e tornerai alla mappa. Partenza e destinazione restano impostate.") },
            confirmButton = {
                CompassDialogActions(
                    "Torna alla mappa", leaveTrip,
                    "Continua a modificare", { exitConfirmationVisible = false },
                )
            },
        )
    }
    val cngAvailable by viewModel.cngAvailable.collectAsStateWithLifecycle()
    val searchAvailable by viewModel.placeSearchAvailable.collectAsStateWithLifecycle()
    val offlineSearch by viewModel.offlinePlaceSearchActive.collectAsStateWithLifecycle()
    val navigationState by viewModel.navigationState.collectAsStateWithLifecycle()
    val offlineStatus by viewModel.offlinePackageStatus.collectAsStateWithLifecycle()
    val manualFuelAvailable = cngAvailable || offlineStatus.ready
    val currentFuel = if (state.stage == PlannerStage.NAVIGATION_PREVIEW) {
        navigationState.route?.fuelType ?: state.effectiveFuelType
    } else if (state.stage in setOf(PlannerStage.CONFIGURE_CNG, PlannerStage.CNG_CANDIDATES)) {
        state.activeStopFuel
    } else state.effectiveFuelType
    val liquidNotice = liquidFuelNotice(cngAvailable, state.backendSystemInfo, offlineStatus.hasLiquidFuels)
    val stopFuelAvailable = if (state.activeStopFuel.isGas) manualFuelAvailable else liquidNotice == null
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
                CompassDialogActions(
                    "Ricalcola", { viewModel.confirmActiveFuelChange(full, remaining) },
                    "Annulla", viewModel::cancelActiveFuelChange,
                    confirmEnabled = !state.isBusy && remaining.isNotBlank() &&
                        (change.fullRangeKm != null || full.isNotBlank()),
                    dismissEnabled = !state.isBusy,
                )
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
    if (state.pendingParking != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissParkingDialog,
            title = { Text("Sostituire il parcheggio?") },
            text = { Text("Il parcheggio già salvato verrà sostituito con questa posizione.") },
            confirmButton = {
                CompassDialogActions(
                    "Sostituisci", viewModel::confirmReplaceParking,
                    "Annulla", viewModel::dismissParkingDialog,
                )
            },
        )
    }
    state.parkingNotice?.let { notice ->
        AlertDialog(
            onDismissRequest = viewModel::dismissParkingDialog,
            text = { Text(notice) },
            confirmButton = { CompassButton(onClick = viewModel::dismissParkingDialog) { Text("OK") } },
        )
    }
    BackHandler(
        enabled = state.stage != PlannerStage.FOLLOW,
        onBack = onBack,
    )
    if (state.gasolineFallbackPromptVisible) {
        ReserveFuelDialog(
            gas = LocalPlanningFuel.current,
            reserveFuel = state.reserveFuelType ?: FuelType.GASOLINE,
            remainingInput = state.estimatedRemainingGasolineRangeKmInput,
            hasProfile = state.vehicleProfiles.selectedProfile != null,
            plansStops = state.mixedFuelSupported,
            online = cngAvailable,
            message = state.message,
            onRemainingChanged = viewModel::updateEstimatedRemainingGasolineRange,
            onConfirm = viewModel::evaluatePredictiveRangeWithGasolineFallback,
            onDismiss = viewModel::dismissGasolineFallbackPrompt,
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
                CompassDialogActions(
                    "Usa autostrada", viewModel::confirmHighwayRoute,
                    "Ricalcola senza", viewModel::recalculateWithoutHighways,
                    dismissEnabled = cngAvailable || (state.selectedItineraryRoute == null &&
                        (state.selectedRoute == null || manualFuelAvailable)),
                )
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
            NearbyFuelStationsDialog(
                search = search,
                fuel = currentFuel,
                onSelect = viewModel::useNearbyFuelStation,
                onDismiss = viewModel::closeNearbyFuelSearch,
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
                onSearchFuel = viewModel::searchNearbyFuel,
                destinationReachedNoticeVisible = state.destinationReachedNotice,
                onDismissDestinationReachedNotice = viewModel::dismissArrivalNotice,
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
                    settingsPage = settingsPage,
                    navigationPhase = navigationState.phase,
                    offline = !searchAvailable || offlineSearch,
                    onOpenOptions = openSettings,
                    onNavigateBack = onBack,
                    onClose = onClose,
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
                    page = settingsPage,
                    onOpenPage = { page -> settingsPageName = page.name },
                    licensesExpanded = licensesExpanded,
                    onToggleLicenses = { licensesExpanded = !licensesExpanded },
                    state = state,
                    onTheme = viewModel::updateAppTheme,
                    onVoice = viewModel::updateVoiceGuidanceDefault,
                    onHighways = viewModel::updateHighwaysEnabled,
                    onObjective = viewModel::updateRouteObjective,
                    onFuels = viewModel::updateManualFuels,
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
                    offlineSearch = offlineSearch,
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
                            settingsPageName = SettingsPage.VOICE_SEARCH.name
                            settingsOpenedDirectly = true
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
                        nameInput = state.intermediateStopNameInput,
                        onNameChanged = viewModel::updateIntermediateStopName,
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
                    message = "Cerco e valuto le stazioni ${currentFuel.stationLabel}…",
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
                        predictiveAvailable = cngAvailable && (currentFuel.isGas || liquidNotice == null),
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
                        onFuelStop = viewModel::addCngIntermediateStop,
                        reserveFuel = state.reserveFuelType,
                        liquidNotice = liquidNotice,
                        onMove = viewModel::moveIntermediateStop,
                        onEdit = viewModel::editIntermediateStop,
                        onCancelEdit = viewModel::cancelIntermediateStopEdit,
                        onStartAdding = viewModel::beginAddingIntermediateStop,
                        onDelete = viewModel::deleteIntermediateStop,
                        onCalculate = viewModel::calculateIntermediateStopsRoute,
                    )
                    PlannerStage.PREVIEW -> PreviewContent(
                        cngAvailable = cngAvailable,
                        planNotice = liquidNotice.takeUnless { currentFuel.isGas },
                        message = state.message,
                        route = baseRoute,
                        onObjectiveChanged = (viewModel::updateRouteObjective)
                            .takeIf { state.plannedIntermediateStops.isEmpty() },
                        onStartNavigation = viewModel::requestDirectNavigation,
                        onEditRoute = viewModel::openRouteConfiguration,
                        onExtendedPlanning = viewModel::openPredictiveRange,
                        onAddIntermediateStops = viewModel::addIntermediateStop,
                    )
                    PlannerStage.CONFIGURE_CNG -> ConfigureCngContent(
                        cngAvailable = stopFuelAvailable,
                        showRange = state.activeStopFuel == state.effectiveFuelType,
                        route = state.intermediateStopsRoute?.asRoutePreview() ?: baseRoute,
                        rangeInput = state.effectiveRangeKmInput,
                        detourInput = state.maximumDetourMinutesInput,
                        message = state.message,
                        onRangeChanged = viewModel::updateEffectiveRange,
                        onDetourChanged = viewModel::updateMaximumDetour,
                        onSearch = viewModel::searchCngStations,
                    )
                    PlannerStage.CONFIGURE_PREDICTIVE -> ConfigurePredictiveContent(
                        cngAvailable = cngAvailable && (currentFuel.isGas || liquidNotice == null),
                        liquidNotice = state.liquidFuelSelectionNotice,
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
                        vehicleProfileReserveFuel = state.vehicleProfileReserveFuel,
                        onVehicleProfileReserveFuel = viewModel::updateVehicleProfileReserveFuel,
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
                    PlannerStage.VEHICLE_PROFILES -> SettingsList { VehicleProfilesContent(state, viewModel) }
                    PlannerStage.SERVER_CONNECTION -> Unit
                    PlannerStage.OPTIONS -> Unit
                    PlannerStage.CNG_CANDIDATES -> CandidateContent(
                        cngAvailable = stopFuelAvailable,
                        rankedStations = requireNotNull(state.rankedStations),
                        predictiveSuggestion = state.predictiveSuggestion,
                        pendingStation = state.pendingStation,
                        message = state.message,
                        onSelect = viewModel::selectStation,
                    )
                    PlannerStage.PREDICTIVE_ITINERARY -> if (state.predictiveSuggestion?.mixedFuelPlan != null) {
                        MixedFuelPlanContent(
                            online = cngAvailable,
                            suggestion = state.predictiveSuggestion,
                            calculating = state.operation == PlannerOperation.SELECTED_ROUTE,
                            message = state.message,
                            onAccept = viewModel::acceptMixedFuelPlan,
                            onEdit = viewModel::navigateBack,
                            onCancel = viewModel::discardMixedFuelPlan,
                        )
                    } else PredictiveItineraryContent(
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
                            onEditCngPlan = viewModel::editFuelStopFromSummary,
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
    settingsPage: SettingsPage?,
    navigationPhase: NavigationPhase,
    offline: Boolean,
    onOpenOptions: () -> Unit,
    onNavigateBack: () -> Unit,
    onClose: () -> Unit,
) {
    val creationStep = stage.creationStep(searchTarget)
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
        PlannerStage.VEHICLE_PROFILES -> "I miei veicoli"
        PlannerStage.SERVER_CONNECTION -> "Connessione al server"
        PlannerStage.OPTIONS -> settingsPage?.title ?: "Impostazioni"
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
    val subtitle = when {
        creationStep != null ->
            "Passaggio $creationStep di 3 · ${TRIP_CREATION_STEPS[creationStep - 1]}"
        stage == PlannerStage.CONFIGURE_ROUTE -> "Imposta partenza e destinazione"
        stage == PlannerStage.OPTIONS && settingsPage != null -> "Impostazioni"
        else -> null
    }
    val showsClose = stage.isTripCreationStage(creationStep)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onNavigateBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Indietro")
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 4.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    subtitle?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (offline && stage != PlannerStage.MAP_POINT_PICKER && stage != PlannerStage.OPTIONS) {
                    OfflineConnectionIcon()
                }
                if (stage != PlannerStage.OPTIONS) {
                    IconButton(onClick = onOpenOptions) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Opzioni")
                    }
                }
                if (showsClose) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Rounded.Close, contentDescription = "Chiudi e torna alla mappa")
                    }
                }
            }
            if (creationStep != null) {
                TripStepIndicator(
                    step = creationStep,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

private val TRIP_CREATION_STEPS = listOf("Destinazione", "Percorso", "Riepilogo")

@Composable
private fun TripStepIndicator(step: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = "Passaggio $step di ${TRIP_CREATION_STEPS.size}"
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TRIP_CREATION_STEPS.forEachIndexed { index, _ ->
            val color by animateColorAsState(
                targetValue = if (index < step) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                label = "passaggio-viaggio-$index",
            )
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp),
                shape = MaterialTheme.shapes.extraSmall,
                color = color,
            ) {}
        }
    }
}

private fun PlannerStage.isTripCreationStage(creationStep: Int?): Boolean =
    creationStep != null || this == PlannerStage.CONFIGURE_ROUTE || this == PlannerStage.VEHICLE_PROFILES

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
    state.favoriteOriginQuestion?.let { place ->
        FavoriteOriginDialog(
            placeName = place.name,
            onFromSearch = { viewModel.answerFavoriteOrigin(fromSearch = true) },
            onOwnPoint = { viewModel.answerFavoriteOrigin(fromSearch = false) },
            onDismiss = viewModel::dismissFavoriteOrigin,
        )
    }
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
    SettingsBody(verticalSpacing = CompassBlockSpacing) {
        if (selectionEnabled) {
            CompassTitleBlock(
                "Scegli la $targetLabel",
                "Tocca un luogo salvato per usarlo nel viaggio.",
            )
        }
        CompassSection("Luoghi salvati") {
            if (places.isEmpty()) {
                CompassPaddedCard {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompassIconBadge(Icons.Rounded.BookmarkBorder)
                        Text(
                            "Non hai ancora salvato alcun luogo preferito.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                CompassCard {
                    places.forEachIndexed { index, place ->
                        key(place.id) {
                            if (index > 0) CompassCardDivider()
                            FavoritePlaceRow(
                                place = place,
                                selectionEnabled = selectionEnabled,
                                editing = place.id == editingPlaceId,
                                onSelect = { onSelect(place.id) },
                                onEdit = { onEdit(place.id) },
                                onDelete = { onDelete(place.id) },
                            )
                        }
                    }
                }
            }
        }
        CompassSection(if (editingPlaceId == null) "Salva posizione" else "Modifica luogo preferito") {
            CompassPaddedCard {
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
                        supportingText = {
                            Text(
                                "%.6f, %.6f".format(
                                    Locale.US,
                                    draftCoordinate.latitude,
                                    draftCoordinate.longitude,
                                ),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    CompassButtonRow {
                        if (editingPlaceId != null) {
                            CompassOutlinedButton(onClick = onCancelEdit, modifier = Modifier.weight(1f)) {
                                Text("Annulla")
                            }
                        }
                        CompassButton(
                            onClick = onSave,
                            enabled = nameInput.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (editingPlaceId == null) "Salva" else "Aggiorna")
                        }
                    }
                }
                Text(
                    "Sul telefono vengono salvati il nome scelto e le coordinate. Se il luogo viene da una ricerca " +
                        "Google, le coordinate si cancellano entro 30 giorni e si aggiornano quando lo usi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        message?.let { text -> InlineError(text) }
    }
}

@Composable
private fun FavoritePlaceRow(
    place: FavoritePlace,
    selectionEnabled: Boolean,
    editing: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    ListItem(
        modifier = if (selectionEnabled) Modifier.clickable(role = Role.Button, onClick = onSelect) else Modifier,
        colors = ListItemDefaults.colors(
            containerColor = if (editing) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        ),
        leadingContent = {
            CompassIconBadge(
                if (place.isParking) Icons.Rounded.LocalParking else Icons.Rounded.BookmarkBorder,
            )
        },
        headlineContent = { Text(place.name, fontWeight = FontWeight.SemiBold) },
        supportingContent = {
            Text(
                place.location?.let { "%.6f, %.6f".format(Locale.US, it.latitude, it.longitude) }
                    ?: "Posizione da aggiornare",
            )
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selectionEnabled) {
                    FilledTonalButton(onClick = onSelect) { Text("Usa") }
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Altre azioni per ${place.name}")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (!place.isParking) {
                            DropdownMenuItem(
                                text = { Text("Modifica") },
                                leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    onEdit()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Elimina") },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun LoadingState(message: String) {
    CompassLoadingState(message)
}

@Composable
private fun LoadingRouteState(route: RoutePreview, message: String) {
    CompassMapSheetLayout(
        map = { mapModifier -> RouteMap(route = route, modifier = mapModifier) },
    ) {
        CompassSheetBody(scrollable = false) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(32.dp), strokeWidth = 3.dp)
                CompassTitleBlock(message, "Il calcolo usa distanze e tempi della rete stradale.")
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
    CompassEmptyState(
        icon = Icons.Rounded.ErrorOutline,
        title = title,
        message = message,
        action = { CompassButton(onClick = onAction) { Text(actionLabel) } },
    )
}
