package org.compass.cng.ui.route

import java.util.Locale


import org.compass.cng.domain.RoutePreviewFailure
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.geometry.Polyline6Encoder
import org.compass.cng.domain.model.AlongRouteContext
import org.compass.cng.domain.model.AlongRouteLeg
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.RouteWithIntermediateStops
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.domain.server.ServerConnection
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.navigation.NavigationState
import org.compass.cng.navigation.NavigationFuelStopLifecycle
import org.compass.cng.navigation.NavigationIntermediateStopLifecycle
import org.compass.cng.navigation.NavigationOrderedStop
import org.compass.cng.domain.vehicle.VehicleProfiles

internal fun String?.isGpsMessage(): Boolean = this?.let {
    it.startsWith("Segnale GPS") || it.startsWith("Impossibile ottenere la posizione")
} == true


internal fun RoutePreviewFailure.placeSearchMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Ricerca non disponibile: controlla la connessione."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.SERVER -> "Il servizio di ricerca non è disponibile."
    RoutePreviewFailure.ROUTE_REQUIRED -> "Calcola prima un percorso."
    RoutePreviewFailure.STALE_SEARCH_CONTEXT ->
        "Il percorso è cambiato. Riapri Aggiungi tappa."
    RoutePreviewFailure.RATE_LIMITED -> "Troppe ricerche. Attendi e riprova."
    else -> "La risposta del servizio di ricerca non è valida."
}

internal fun RoutePreviewFailure.requiresServerConfiguration(): Boolean =
    this == RoutePreviewFailure.NETWORK || this == RoutePreviewFailure.AUTHENTICATION

internal data class ParsedCoordinate(
    val coordinate: Coordinate?,
    val message: String?,
)

internal fun parseCoordinate(
    latitudeInput: String,
    longitudeInput: String,
    label: String,
): ParsedCoordinate {
    val latitude = latitudeInput.parseDecimal()
    val longitude = longitudeInput.parseDecimal()
    return when {
        latitude == null || latitude < -90 || latitude > 90 -> ParsedCoordinate(
            null,
            "Inserisci una latitudine valida per la $label, tra -90 e 90.",
        )
        longitude == null || longitude < -180 || longitude > 180 -> ParsedCoordinate(
            null,
            "Inserisci una longitudine valida per la $label, tra -180 e 180.",
        )
        else -> ParsedCoordinate(Coordinate(latitude, longitude), null)
    }
}

internal fun String.isDecimalInput(): Boolean = matches(Regex("^[0-9]{0,4}([.,][0-9]{0,2})?$"))

internal fun NavigationState.futurePlannerStops(): List<PlannedIntermediateStop> {
    val fuelProgress = if (fuelStopProgress.isNotEmpty()) {
        fuelStopProgress
    } else {
        listOfNotNull(nextFuelStop)
    }
    val intermediateProgress = if (intermediateStopProgress.isNotEmpty()) {
        intermediateStopProgress
    } else {
        listOfNotNull(nextIntermediateStop)
    }
    return buildList {
        fuelProgress
            .filter {
                it.lifecycle in setOf(
                    NavigationFuelStopLifecycle.PLANNED,
                    NavigationFuelStopLifecycle.APPROACHING,
                )
            }
            .forEach { progress ->
                val stop = progress.stop
                add(
                    stop.sequence to PlannedIntermediateStop(
                        id = "navigation-cng-${stop.sequence}-${stop.mimitStationId}",
                        location = stop.location,
                        locationMethod = RouteLocationMethod.SEARCH,
                        privateDisplayName = stop.name
                            ?: "Distributore ${route?.fuelOf(stop)?.abbreviation.orEmpty()} ${stop.mimitStationId}",
                        cngStop = SelectedCngStop(
                            mimitStationId = stop.mimitStationId,
                            name = stop.name,
                            municipality = stop.municipality,
                            province = stop.province,
                            location = stop.location,
                            expectedArrivalAt = stop.expectedArrivalAt,
                            dwellTimeSeconds = stop.dwellTimeSeconds,
                            opening = stop.opening,
                            phone = stop.phone,
                            brand = stop.brand,
                            operator = stop.operator,
                            price = stop.price,
                            fuelType = route?.fuelOf(stop),
                            chosenByDriver = stop.chosenByDriver,
                        ),
                        addedByFuelPlan = route?.fuelPlan?.reserveTank != null && !stop.chosenByDriver,
                    ),
                )
            }
        intermediateProgress
            .filter {
                it.lifecycle in setOf(
                    NavigationIntermediateStopLifecycle.PLANNED,
                    NavigationIntermediateStopLifecycle.APPROACHING,
                )
            }
            .forEach { progress ->
                val stop = progress.stop
                add(
                    stop.sequence to PlannedIntermediateStop(
                        id = "navigation-stop-${stop.sequence}",
                        location = stop.location,
                        locationMethod = RouteLocationMethod.COORDINATES,
                        privateDisplayName = stop.mapLabel,
                    ),
                )
            }
    }.sortedBy { it.first }.map { it.second }
}

internal fun String.isCoordinateInput(): Boolean = matches(Regex("^-?[0-9]{0,3}([.,][0-9]{0,6})?$"))

internal fun String.parseDecimal(): Double? = replace(',', '.').toDoubleOrNull()

internal fun Double.toCoordinateInput(): String = "%.6f".format(Locale.US, this)

internal fun Double.toOneDecimalInput(): String = "%.1f".format(Locale.ITALIAN, this)

internal fun intermediateStopAddedTimeMessage(
    extraDurationSeconds: Double,
    maximumAddedMinutes: Double,
): String = "La tappa aggiunge " +
    "${(extraDurationSeconds / 60.0).toOneDecimalInput()} min di guida, " +
    "oltre il limite di ${maximumAddedMinutes.toOneDecimalInput()} min."

internal fun RoutePlannerUiState.originCoordinateOrNull(): Coordinate? = parseCoordinate(
    originLatitudeInput,
    originLongitudeInput,
    "partenza",
).coordinate

internal fun RoutePlannerUiState.destinationCoordinateOrNull(): Coordinate? = parseCoordinate(
    destinationLatitudeInput,
    destinationLongitudeInput,
    "destinazione",
).coordinate

internal fun RoutePlannerUiState.favoriteCandidate(endpoint: RouteEndpoint): Coordinate? =
    when (endpoint) {
        RouteEndpoint.ORIGIN -> originCoordinateOrNull().takeIf { originLocationMethod != null }
        RouteEndpoint.DESTINATION -> destinationCoordinateOrNull().takeIf {
            destinationLocationMethod != null
        }
        RouteEndpoint.INTERMEDIATE_STOP -> editingIntermediateStopId?.let { id ->
            plannedIntermediateStops.firstOrNull { it.id == id }?.location
        }
    }

internal fun RoutePlannerUiState.alongRouteContext(): AlongRouteContext? {
    val direct = baseRoute ?: return null
    val multiLeg = intermediateStopsRoute?.takeIf {
        plannedIntermediateStops.isNotEmpty() &&
            it.legs.size == plannedIntermediateStops.size + 1
    }
    val activeLegs = multiLeg?.legs ?: listOf(direct)
    if (activeLegs.any { it.geometry.size < 2 }) return null
    val routeId = multiLeg?.navigation?.routeId ?: direct.navigation.routeId
    val encodedLegs = activeLegs.map { AlongRouteLeg(Polyline6Encoder.encode(it.geometry)) }
    val routeRevision = alongRouteRevision(routeId, encodedLegs)
    val maximumAddedMinutes = intermediateStopMaximumAddedMinutesInput.parseDecimal()
        ?.takeIf { it.isFinite() && it >= 0.0 }
        ?: return null
    return AlongRouteContext(
        routeId = routeId,
        routeRevision = routeRevision,
        origin = activeLegs.first().origin,
        finalDestination = activeLegs.last().destination,
        remainingWaypoints = multiLeg?.stops ?: emptyList(),
        legs = encodedLegs,
        allowHighways = activeLegs.all { it.allowsHighways },
        travelMode = direct.travelMode,
        objective = activeLegs.first().objective,
        baselineDurationSeconds = direct.durationSeconds,
        currentDurationSeconds = multiLeg?.durationSeconds ?: direct.durationSeconds,
        maximumTotalAddedDurationSeconds = maximumAddedMinutes * 60.0,
    )
}

internal fun alongRouteRevision(routeId: String, legs: List<AlongRouteLeg>): Int =
    legs.fold(routeId.hashCode()) { revision, leg ->
        31 * revision + leg.encodedPolyline6.hashCode()
    } and Int.MAX_VALUE

/** Why gasoline and diesel cannot be searched now, or null when they can. */
internal fun liquidFuelNotice(
    online: Boolean, backend: BackendSystemInfo?, offlineData: Boolean = false,
): String? = when {
    !online -> if (offlineData) null else
        "Benzina e gasolio richiedono il collegamento al server Compass o un’area offline aggiornata."
    // An unknown version is not a refusal: the server answers for itself.
    backend != null && !backend.supportsLiquidFuels ->
        "Il server non supporta ancora benzina e gasolio: aggiorna il backend alla versione 0.8.0."
    else -> null
}

/** True when stops, results or a running search use the vehicle's liquid fuel beside its gas. */
internal fun RoutePlannerUiState.dependsOnReserveFuel(keptStopCount: Int): Boolean =
    keptStopCount != plannedIntermediateStops.size ||
        manualStopFuel?.isGas == false ||
        predictiveSuggestion?.state in setOf(
            PredictiveSuggestionState.MIXED_FUEL, PredictiveSuggestionState.GASOLINE_FALLBACK,
        ) ||
        operation == PlannerOperation.PREDICTIVE_CANDIDATES

internal const val DEFAULT_INTERMEDIATE_STOP_TIME_DIVISOR = 3.0

internal fun Double.toInput(): String = if (this % 1.0 == 0.0) {
    toInt().toString()
} else {
    toString()
}

internal fun RoutePlannerUiState.withVehicleProfiles(
    profiles: VehicleProfiles,
): RoutePlannerUiState {
    val selected = profiles.selectedProfile
    return copy(
        vehicleProfiles = profiles,
        effectiveRangeKmInput = selected?.effectiveCngRangeKm?.toInput()
            ?: effectiveRangeKmInput,
        reserveRangeKmInput = selected?.cngReserveKm?.toInput() ?: reserveRangeKmInput,
        effectiveGasolineRangeKmInput = selected?.effectiveGasolineRangeKm?.toInput().orEmpty(),
        gasolineReserveRangeKmInput = selected?.gasolineReserveKm?.toInput().orEmpty(),
    )
}

internal fun RoutePlannerUiState.withServerConnection(
    connection: ServerConnection,
): RoutePlannerUiState = copy(
    serverBaseUrlInput = connection.baseUrl,
    serverUsernameInput = connection.username,
    serverPasswordInput = connection.password,
    serverAllowInsecureHttp = connection.allowInsecureHttp,
)

internal fun RoutePlannerUiState.withMapSafeSearchLabels(): RoutePlannerUiState = copy(
    originDisplayName = if (originLocationMethod == RouteLocationMethod.SEARCH) {
        "Partenza selezionata"
    } else {
        originDisplayName
    },
    destinationDisplayName = if (destinationLocationMethod == RouteLocationMethod.SEARCH) {
        "Destinazione selezionata"
    } else {
        destinationDisplayName
    },
    intermediateStopDisplayName = if (
        intermediateStopLocationMethod == RouteLocationMethod.SEARCH
    ) {
        "Tappa intermedia"
    } else {
        intermediateStopDisplayName
    },
    intermediateStopAttributions = if (
        intermediateStopLocationMethod == RouteLocationMethod.SEARCH
    ) {
        emptyList()
    } else {
        intermediateStopAttributions
    },
)

internal fun RoutePreviewFailure.baseRouteMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile contattare il server Compass."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile tra le coordinate impostate."
    RoutePreviewFailure.SERVER -> "Il servizio di routing non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito un percorso non valido."
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE ->
        "Il nuovo percorso non conserva le riserve di carburante. Riapri il piano carburante."
    RoutePreviewFailure.STATION_NOT_FOUND,
    RoutePreviewFailure.STATION_UNAVAILABLE,
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La risposta del server non è valida."
}

internal fun RoutePreviewFailure.candidateMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile cercare le stazioni: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile per la ricerca delle stazioni."
    RoutePreviewFailure.SERVER -> "La ricerca delle stazioni non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito stazioni non valide."
    RoutePreviewFailure.STATION_NOT_FOUND,
    RoutePreviewFailure.STATION_UNAVAILABLE,
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE,
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La ricerca delle stazioni non è più valida."
}

internal fun RoutePreviewFailure.selectedRouteMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile ricalcolare il percorso: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile attraverso questa stazione."
    RoutePreviewFailure.STATION_NOT_FOUND -> "La stazione selezionata non esiste più."
    RoutePreviewFailure.STATION_UNAVAILABLE -> "La stazione selezionata non è raggiungibile."
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE -> {
        "Il percorso non conserva la riserva richiesta."
    }
    RoutePreviewFailure.SERVER -> "Il ricalcolo del percorso non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito un percorso non valido."
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La richiesta di ricalcolo non è più valida."
}

internal fun RoutePreviewFailure.predictiveMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile valutare l'autonomia: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile per valutare l'autonomia."
    RoutePreviewFailure.SERVER -> "La valutazione predittiva non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito una previsione non valida."
    RoutePreviewFailure.STATION_NOT_FOUND,
    RoutePreviewFailure.STATION_UNAVAILABLE,
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE,
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La valutazione delle stazioni non è più valida."
}

internal fun RoutePreviewFailure.selectedItineraryRouteMessage(): String = when (this) {
    RoutePreviewFailure.OFFLINE_FUEL_DATA_REQUIRED -> "Aggiorna le aree offline per consultare i distributori lungo il percorso."
    RoutePreviewFailure.NETWORK -> "Impossibile calcolare l'itinerario: server non raggiungibile."
    RoutePreviewFailure.AUTHENTICATION -> "Accesso al server richiesto. Apri Server."
    RoutePreviewFailure.FORBIDDEN -> "Il server ha negato l’accesso. Verifica le autorizzazioni dell’account Compass."
    RoutePreviewFailure.NO_ROUTE -> "Nessun percorso disponibile attraverso tutte le stazioni."
    RoutePreviewFailure.STATION_NOT_FOUND -> "Una stazione del piano non esiste più."
    RoutePreviewFailure.STATION_UNAVAILABLE -> "Una stazione del piano non è raggiungibile."
    RoutePreviewFailure.CNG_ITINERARY_OUT_OF_RANGE -> {
        "Il percorso reale non conserva la riserva su tutte le tratte. Ricalcola il piano."
    }
    RoutePreviewFailure.SERVER -> "Il calcolo dell'itinerario carburante non è disponibile."
    RoutePreviewFailure.INVALID_RESPONSE -> "Il server ha restituito un itinerario non valido."
    RoutePreviewFailure.ROUTE_REQUIRED,
    RoutePreviewFailure.STALE_SEARCH_CONTEXT,
    RoutePreviewFailure.RATE_LIMITED,
    -> "La richiesta dell'itinerario non è più valida."
}

internal fun Coordinate.toStopCoordinateLabel(): String =
    "%.6f, %.6f".format(Locale.ROOT, latitude, longitude)

internal fun List<PlannedIntermediateStop>.toNavigationStops(): List<NavigationOrderedStop> =
    map { stop ->
        NavigationOrderedStop(
            label = stop.privateDisplayName,
            cngStop = stop.cngStop,
        )
    }

internal fun RouteWithIntermediateStops.preservesCngReserve(
    stops: List<PlannedIntermediateStop>,
    initialRangeKm: Double,
    fullRangeKm: Double,
    reserveKm: Double,
    primaryFuel: FuelType,
): Boolean {
    var availableRangeKm = initialRangeKm
    legs.forEachIndexed { index, leg ->
        availableRangeKm -= leg.distanceMeters / 1_000.0
        if (availableRangeKm < reserveKm) return false
        if (stops.getOrNull(index)?.refillsPrimary(primaryFuel) == true) availableRangeKm = fullRangeKm
    }
    return true
}
