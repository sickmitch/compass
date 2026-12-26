package org.compass.cng.ui.route

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.AddLocationAlt
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.LocalGasStation
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.ui.settings.displayName
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.OpeningState
import org.compass.cng.domain.model.PredictiveCngStation
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveItineraryStop
import org.compass.cng.domain.model.RankedCngStation
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteTravelMode
import org.compass.cng.domain.vehicle.VehicleProfile
import org.compass.cng.domain.vehicle.VehicleProfiles
import org.compass.cng.ui.map.RouteMap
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
import org.compass.cng.ui.theme.CompassPaddedCard
import org.compass.cng.ui.theme.CompassScreenPadding
import org.compass.cng.ui.theme.CompassSection
import org.compass.cng.ui.theme.CompassSheetActions
import org.compass.cng.ui.theme.CompassSheetBody
import org.compass.cng.ui.theme.CompassStat
import org.compass.cng.ui.theme.CompassStatStrip
import org.compass.cng.ui.theme.CompassTag
import org.compass.cng.ui.theme.CompassTextButton
import org.compass.cng.ui.theme.CompassTitleBlock
import org.compass.cng.ui.theme.compassSemanticColors

@Composable
internal fun ConfigurePredictiveContent(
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
    vehicleProfileReserveFuel: FuelType,
    onVehicleProfileReserveFuel: (FuelType) -> Unit,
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
    liquidNotice: String? = null,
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
    LaunchedEffect(message, vehicleProfileNameInput) {
        if (
            vehiclePanel == VehiclePanel.FORM &&
            vehicleProfileNameInput.isBlank() &&
            message?.startsWith("Profilo ") == true
        ) {
            vehiclePanel = VehiclePanel.PROFILES
        }
    }
    CompassMapSheetLayout(
        maxSheetFraction = 0.7f,
        map = { mapModifier -> RouteMap(route = route, modifier = mapModifier) },
    ) {
        CompassSheetBody(modifier = Modifier.weight(1f, fill = false)) {
            CompassTitleBlock(
                "Rifornimento predittivo",
                "Inserisci una stima reale dell'autonomia residua. Compass non legge ancora il livello del veicolo e non inventa questo dato.",
            )
            when (vehiclePanel) {
                VehiclePanel.PARAMETERS -> {
                    CompassSection("Profilo veicolo") {
                        CompassCard {
                            CompassCardRow(
                                title = selectedVehicleName ?: "Nessun profilo",
                                supportingText = selectedVehicleName?.let { "Mezzo: $it" } ?: "Carica o crea profilo",
                                leading = { CompassIconBadge(Icons.Rounded.DirectionsCar) },
                                onClick = { vehiclePanel = VehiclePanel.PROFILES },
                                trailing = {
                                    Text(
                                        "Cambia",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                },
                            )
                        }
                        CompassTextButton(
                            onClick = onUseCustomVehicleValues,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Continua senza profilo") }
                    }
                    CompassSection("Autonomia e deviazione") {
                        CompassPaddedCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CompactPlanField(
                                    value = remainingRangeInput,
                                    onValueChange = onRemainingRangeChanged,
                                    label = if (effectiveFuel.isGas) "${effectiveFuel.abbreviation} residuo (km)" else "Autonomia residua (km)",
                                    modifier = Modifier.weight(1f),
                                )
                                CompactPlanField(
                                    value = reserveRangeInput,
                                    onValueChange = onReserveRangeChanged,
                                    label = "Riserva (km)",
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CompactPlanField(
                                    value = effectiveRangeInput,
                                    onValueChange = onEffectiveRangeChanged,
                                    label = "Autonomia piena (km)",
                                    modifier = Modifier.weight(1f),
                                )
                                CompactPlanField(
                                    value = detourInput,
                                    onValueChange = onDetourChanged,
                                    label = "Deviazione max (min)",
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    CompassChoiceTile(
                        label = "Inserisci tappa intermedia",
                        icon = Icons.Rounded.AddLocationAlt,
                        onClick = onAddIntermediateStop,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    message?.let { InlineError(it) }
                }
                VehiclePanel.PROFILES -> {
                    CompassSection("Scegli un mezzo") {
                        if (vehicleProfiles.profiles.isEmpty()) {
                            CompassNotice("Nessun profilo salvato.")
                        } else {
                            CompassCard {
                                vehicleProfiles.profiles.forEachIndexed { index, profile ->
                                    if (index > 0) CompassCardDivider()
                                    VehicleProfileRow(
                                        profile = profile,
                                        selected = vehicleProfiles.selectedProfileId == profile.id,
                                        summary = "${if (profile.fuelType.isGas) profile.fuelType.abbreviation else profile.fuelType.displayName()} " +
                                            "${formatKilometers(profile.effectiveCngRangeKm)} · " +
                                            "riserva ${formatKilometers(profile.cngReserveKm)}",
                                        primaryActionLabel = "Usa",
                                        onPrimaryAction = {
                                            onSelectVehicleProfile(profile.id)
                                            vehiclePanel = VehiclePanel.PARAMETERS
                                        },
                                        onEdit = {
                                            onEditVehicleProfile(profile)
                                            vehiclePanel = VehiclePanel.FORM
                                        },
                                        onDelete = { deletingVehicle = profile.id },
                                    )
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
                VehiclePanel.FORM -> {
                    CompassSection("Dati del mezzo") {
                        CompassPaddedCard {
                            VehicleProfileFields(
                                vehicleProfileNameInput, onVehicleProfileNameChanged,
                                vehicleProfileFuel, onVehicleProfileFuel,
                                vehicleProfileCngRangeInput, onVehicleProfileCngRangeChanged,
                                vehicleProfileCngReserveInput, onVehicleProfileCngReserveChanged,
                                vehicleProfileReserveFuel, onVehicleProfileReserveFuel,
                                vehicleProfileGasolineRangeInput, onVehicleProfileGasolineRangeChanged,
                                vehicleProfileGasolineReserveInput, onVehicleProfileGasolineReserveChanged,
                                liquidNotice = liquidNotice,
                            )
                        }
                    }
                    message?.let { InlineError(it) }
                    CompassButtonRow {
                        CompassOutlinedButton(
                            onClick = { vehiclePanel = VehiclePanel.PROFILES },
                            modifier = Modifier.weight(1f),
                        ) { Text("Annulla") }
                        CompassButton(
                            onClick = onSaveVehicleProfile,
                            modifier = Modifier.weight(1f),
                        ) { Text("Salva modifiche", maxLines = 1) }
                    }
                }
            }
        }
        if (vehiclePanel == VehiclePanel.PARAMETERS) {
            CompassSheetActions {
                CompassButton(
                    onClick = onEvaluate,
                    enabled = cngAvailable,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Conferma e calcola piano")
                }
            }
        }
    }
}

@Composable
internal fun CompactPlanField(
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
        shape = MaterialTheme.shapes.medium,
        modifier = modifier,
    )
}

@Composable
internal fun ConfigureCngContent(
    cngAvailable: Boolean,
    route: RoutePreview,
    rangeInput: String,
    detourInput: String,
    message: String?,
    onRangeChanged: (String) -> Unit,
    onDetourChanged: (String) -> Unit,
    onSearch: () -> Unit,
    /** False for a fuel other than the primary one, whose range is not known. */
    showRange: Boolean = true,
) {
    val fuel = LocalPlanningFuel.current
    CompassMapSheetLayout(
        map = { mapModifier -> RouteMap(route = route, modifier = mapModifier) },
    ) {
        CompassSheetBody(modifier = Modifier.weight(1f, fill = false)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompassIconBadge(
                    Icons.Rounded.LocalGasStation,
                    container = MaterialTheme.colorScheme.tertiaryContainer,
                    content = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Tipo di tappa",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(fuel.displayName(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "Le stazioni chiuse all'orario di arrivo vengono escluse; gli orari mancanti restano sconosciuti.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = detourInput,
                onValueChange = onDetourChanged,
                label = { Text("Deviazione massima (minuti)") },
                supportingText = { Text("Sono ammessi solo i risultati entro questo limite.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!showRange) Text(
                "Compass non conosce la tua autonomia ${fuel.abbreviation}: la raggiungibilità delle stazioni non è verificata.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            ) else OutlinedTextField(
                value = rangeInput,
                onValueChange = onRangeChanged,
                label = { Text("Autonomia ${fuel.abbreviation} residua (km)") },
                supportingText = {
                    Text(
                        if (fuel.isGas) "Usata per costruire il corridoio di ricerca."
                        else "Facoltativa: senza, la raggiungibilità delle stazioni non è verificata.",
                    )
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            )
            message?.let { InlineError(it) }
        }
        CompassSheetActions {
            CompassButton(onClick = onSearch, enabled = cngAvailable, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Search, contentDescription = null)
                Spacer(modifier = Modifier.width(10.dp))
                Text("Cerca stazioni ${fuel.stationLabel}")
            }
        }
    }
}

@Composable
internal fun CandidateContent(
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
    CompassMapSheetLayout(
        maxSheetFraction = 0.66f,
        map = { mapModifier ->
            RouteMap(
                route = rankedStations.baseRoute,
                candidateStations = orderedCandidates,
                selectedCandidateStationId = selectedStationId,
                modifier = mapModifier,
            )
        },
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(start = CompassScreenPadding, end = CompassScreenPadding, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "candidate-header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompassTitleBlock(
                        if (predictiveSuggestion == null) {
                            "${rankedStations.candidates.size} stazioni idonee"
                        } else {
                            "${rankedStations.candidates.size} stazioni raggiungibili"
                        },
                        listOfNotNull(
                            rankedStationsLimits(rankedStations),
                            predictiveSuggestion?.let { suggestion ->
                                "Utilizzabili ${formatKilometers(suggestion.rangeBasis.usableRangeBeforeReserveKm)} prima della riserva"
                            },
                        ).joinToString("\n"),
                    )
                    message?.let { InlineError(message = it) }
                    if (rankedStations.candidates.isEmpty()) {
                        CompassNotice("Nessuna stazione rispetta il limite impostato.")
                    }
                }
            }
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
                    highlighted = selectedStationId == station.mimitStationId,
                    enabled = cngAvailable && pendingStation == null,
                    onHighlight = { selectedStationId = station.mimitStationId },
                    onChoose = { onSelect(station) },
                )
            }
        }
    }
}

@Composable
internal fun CandidateCard(
    station: RankedCngStation,
    displayRank: Int,
    priceTier: CandidatePriceTier?,
    predictiveStation: PredictiveCngStation?,
    selecting: Boolean,
    enabled: Boolean,
    onHighlight: () -> Unit,
    onChoose: () -> Unit,
    highlighted: Boolean = false,
) {
    val uriHandler = LocalUriHandler.current
    Surface(
        onClick = onHighlight,
        enabled = enabled,
        shape = MaterialTheme.shapes.large,
        color = if (highlighted) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                RankingBadge(displayRank)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        station.name ?: "Stazione MIMIT ${station.mimitStationId}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        listOfNotNull(station.municipality, station.province).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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

            CompassStatStrip(
                listOf(
                    CompassStat("Deviazione", formatDetour(station.detourMinutes)),
                    CompassStat("Da partenza", formatDistance(station.distanceFromPreviousWaypointMeters)),
                    CompassStat("Arrivo", formatTime(station.stationEta)),
                ),
            )

            DetailLine(Icons.Rounded.Schedule, station.opening.openingHours ?: "Orari non disponibili")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                            Icon(Icons.Rounded.Call, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Chiama")
                        }
                    }
                    CompassButton(onClick = onChoose, enabled = enabled) {
                        if (selecting) {
                            CompassButtonProgress(MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun DetailLine(icon: ImageVector, text: String, highlighted: Boolean = false) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (highlighted) FontWeight.SemiBold else null,
            color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun PredictiveItineraryContent(
    cngAvailable: Boolean,
    suggestion: PredictiveCngSuggestion,
    calculating: Boolean,
    message: String?,
    onCalculateRoute: () -> Unit,
) {
    val itinerary = requireNotNull(suggestion.itinerary)
    CompassMapSheetLayout(
        maxSheetFraction = 0.64f,
        map = { mapModifier ->
            RouteMap(
                route = suggestion.baseRoute,
                cngStops = itinerary.stops.map { it.station.location },
                modifier = mapModifier,
            )
        },
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(start = CompassScreenPadding, end = CompassScreenPadding, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "plan-summary") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompassTitleBlock(
                        "${itinerary.stops.size} rifornimenti pianificati",
                        "Ogni tappa presume un pieno fino a ${formatKilometers(suggestion.rangeBasis.effectiveCngRangeKm)}; tutte le tratte conservano ${formatKilometers(suggestion.rangeBasis.reserveCngRangeKm)} di riserva.",
                    )
                    CompassTag(
                        "Distanze stradali · deviazione per stazione ≤ ${formatMinutesLimit(suggestion.maximumDetourMinutes)}",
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
                CompassPaddedCard(spacing = 8.dp) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompassIconBadge(
                            Icons.Rounded.Flag,
                            container = MaterialTheme.colorScheme.primaryContainer,
                            content = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            "Ultima tratta · destinazione",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        "${formatDistance(itinerary.destinationLeg.distanceMeters)} · arrivo ${formatTime(itinerary.destinationLeg.destinationEta)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    DetailLine(
                        Icons.Rounded.LocalGasStation,
                        "Autonomia stimata all'arrivo ${formatKilometers(itinerary.destinationLeg.estimatedRemainingRangeAtArrivalKm)} · ${formatSignedKilometers(itinerary.destinationLeg.reserveMarginAtArrivalKm)} sulla riserva",
                        highlighted = true,
                    )
                }
            }
        }
        CompassSheetActions {
            CompassButton(
                onClick = onCalculateRoute,
                enabled = cngAvailable && !calculating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (calculating) {
                    CompassButtonProgress(MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Verifico tutte le tratte…")
                } else {
                    Text("Calcola percorso con ${itinerary.stops.size} soste")
                }
            }
        }
    }
}

@Composable
internal fun PredictiveItineraryStopCard(stop: PredictiveItineraryStop) {
    val uriHandler = LocalUriHandler.current
    CompassPaddedCard(spacing = 8.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            CompassNumberBadge(
                "${stop.sequence}",
                container = MaterialTheme.colorScheme.tertiaryContainer,
                content = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Rifornimento ${stop.sequence} · ${stop.station.name ?: "MIMIT ${stop.station.mimitStationId}"}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    listOfNotNull(
                        stop.station.municipality,
                        stop.station.province,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OpeningBadge(stop.opening.state)
        }
        Text(
            "Tratta precedente ${formatDistance(stop.legDistanceMeters)} · arrivo ${formatTime(stop.arrivalAt)}",
            style = MaterialTheme.typography.bodyMedium,
        )
        DetailLine(
            Icons.Rounded.LocalGasStation,
            "Autonomia all'arrivo ${formatKilometers(stop.estimatedRemainingRangeAtArrivalKm)} · ${formatSignedKilometers(stop.reserveMarginAtArrivalKm)} sulla riserva",
            highlighted = true,
        )
        DetailLine(Icons.Rounded.Schedule, stop.opening.openingHours ?: "Orari non disponibili")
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
                Icon(Icons.Rounded.Call, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Chiama")
            }
        }
    }
}

@Composable
internal fun PredictiveStatusContent(
    suggestion: PredictiveCngSuggestion,
    onChangeInputs: () -> Unit,
    onUseGasolineFallback: () -> Unit,
) {
    val status = predictiveStatusCopy(suggestion.state, LocalPlanningFuel.current, suggestion.reserveFuel?.fuelType)
    val tone = when (suggestion.state) {
        org.compass.cng.domain.model.PredictiveSuggestionState.NOT_NEEDED -> CompassNoticeTone.SUCCESS
        org.compass.cng.domain.model.PredictiveSuggestionState.GASOLINE_FALLBACK -> CompassNoticeTone.INFO
        else -> CompassNoticeTone.WARNING
    }
    CompassMapSheetLayout(
        map = { mapModifier -> RouteMap(route = suggestion.baseRoute, modifier = mapModifier) },
    ) {
        CompassSheetBody(modifier = Modifier.weight(1f, fill = false)) {
            CompassTitleBlock(status.first)
            CompassNotice(status.second, tone = tone)
            CompassStatStrip(
                listOf(
                    CompassStat("Residua stimata", formatKilometers(suggestion.rangeBasis.estimatedRemainingCngRangeKm)),
                    CompassStat("Riserva", formatKilometers(suggestion.rangeBasis.reserveCngRangeKm)),
                ),
            )
            CompassStatStrip(
                listOf(
                    CompassStat("Percorso rimanente", formatKilometers(suggestion.rangeBasis.remainingRouteDistanceKm)),
                    CompassStat("Utilizzabile", formatKilometers(suggestion.rangeBasis.usableRangeBeforeReserveKm)),
                ),
            )
            Text(
                "Stima fornita dal conducente",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            suggestion.gasolineFallback?.let { fallback ->
                DetailLine(
                    Icons.Rounded.LocalGasStation,
                    "Benzina necessaria stimata " +
                        "${formatKilometers(fallback.requiredGasolineRangeKm)} · " +
                        "margine sulla riserva " +
                        formatKilometers(fallback.gasolineMarginAtDestinationKm),
                    highlighted = true,
                )
            }
        }
        CompassSheetActions {
            if (suggestion.gasolineFallback != null) {
                CompassButton(
                    onClick = onUseGasolineFallback,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Continua con fallback benzina")
                }
                CompassOutlinedButton(onClick = onChangeInputs, modifier = Modifier.fillMaxWidth()) {
                    Text("Modifica autonomia")
                }
            } else {
                CompassButton(onClick = onChangeInputs, modifier = Modifier.fillMaxWidth()) {
                    Text("Modifica autonomia")
                }
            }
        }
    }
}

internal val RouteTravelMode.label: String
    get() = when (this) {
        RouteTravelMode.DRIVING -> "Auto"
        RouteTravelMode.WALKING -> "A piedi"
        RouteTravelMode.CYCLING -> "Bici"
    }

internal val RouteTravelMode.navigationLabel: String
    get() = when (this) {
        RouteTravelMode.DRIVING -> "in auto"
        RouteTravelMode.WALKING -> "a piedi"
        RouteTravelMode.CYCLING -> "in bici"
    }

internal val RouteTravelMode.icon: ImageVector
    get() = when (this) {
        RouteTravelMode.DRIVING -> Icons.Rounded.Navigation
        RouteTravelMode.WALKING -> Icons.AutoMirrored.Rounded.DirectionsWalk
        RouteTravelMode.CYCLING -> Icons.AutoMirrored.Rounded.DirectionsBike
    }

@Composable
internal fun RouteSummary(route: RoutePreview, modifier: Modifier = Modifier) {
    CompassStatStrip(
        stats = buildList {
            add(CompassStat("Distanza", formatDistance(route.distanceMeters)))
            add(CompassStat("Durata", formatDuration(route.durationSeconds)))
            if (route.travelMode != RouteTravelMode.DRIVING) {
                add(CompassStat("Modalità", route.travelMode.label))
            }
        },
        modifier = modifier,
    )
}

@Composable
internal fun RankingBadge(rank: Int) {
    CompassNumberBadge(
        "#$rank",
        container = MaterialTheme.colorScheme.primaryContainer,
        content = MaterialTheme.colorScheme.onPrimaryContainer,
    )
}

@Composable
internal fun OpeningBadge(state: OpeningState) {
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
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    CompassTag(label, container = containerColor, content = contentColor)
}

@Composable
internal fun CandidatePrice(price: CngPrice, tier: CandidatePriceTier) {
    val semanticColors = MaterialTheme.compassSemanticColors
    val (containerColor, contentColor) = when (tier) {
        CandidatePriceTier.CHEAPEST ->
            semanticColors.successContainer to semanticColors.onSuccessContainer
        CandidatePriceTier.SECOND_CHEAPEST ->
            semanticColors.warningContainer to semanticColors.onWarningContainer
        CandidatePriceTier.OTHER ->
            MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "Prezzo ${LocalPlanningFuel.current.stationLabel}",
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

/** Error or status message shown inline in planner screens. */
@Composable
internal fun InlineError(message: String, modifier: Modifier = Modifier) {
    CompassNotice(message = message, modifier = modifier, tone = CompassNoticeTone.ERROR)
}

internal fun rankedStationsLimits(rankedStations: RankedCngStations): String =
    "Deviazione ≤ ${formatMinutesLimit(rankedStations.maximumDetourMinutes)}" +
        rankedStations.effectiveCngRangeKm?.let { " · Autonomia ${formatKilometers(it)}" }.orEmpty()
