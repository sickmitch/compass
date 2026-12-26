package org.compass.cng.ui.route

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.fuel.FuelType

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
    fuel: FuelType? = FuelType.CNG,
): String = buildList {
    add("$totalStopCount ${if (totalStopCount == 1) "tappa totale" else "tappe totali"}")
    if (cngStopCount > 0) {
        add(listOfNotNull(
            cngStopCount.toString(),
            if (cngStopCount == 1) "rifornimento" else "rifornimenti",
            fuel?.abbreviation,
        ).joinToString(" "))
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
    GASOLINE("Sosta benzina"),
    DIESEL("Sosta gasolio"),
}

/** Fuel searched by a stop action, or null for an ordinary waypoint. */
internal fun IntermediateStopAddAction.stopFuel(primary: FuelType): FuelType? = when (this) {
    IntermediateStopAddAction.CNG -> primary
    IntermediateStopAddAction.GASOLINE -> FuelType.GASOLINE
    IntermediateStopAddAction.DIESEL -> FuelType.DIESEL
    else -> null
}

internal fun intermediateStopActionRows(
    mode: IntermediateStopsMode,
    supportsCng: Boolean = true,
    primaryFuel: FuelType = FuelType.CNG,
): List<List<IntermediateStopAddAction>> = when (mode) {
    IntermediateStopsMode.ROUTE -> if (supportsCng) listOfNotNull(
        listOf(
            IntermediateStopAddAction.FAVORITES,
            IntermediateStopAddAction.SEARCH,
        ),
        listOf(
            IntermediateStopAddAction.MAP,
            IntermediateStopAddAction.CNG,
        ),
        listOf(
            IntermediateStopAddAction.GASOLINE,
            IntermediateStopAddAction.DIESEL,
        ).takeIf { primaryFuel.isGas },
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

/** Product name used for stations and prices. */
internal val FuelType.stationLabel: String get() = if (this == FuelType.CNG) "Metano" else abbreviation

internal fun formatDetour(minutes: Double): String = String.format(Locale.ITALY, "+%.1f min", minutes)

internal fun formatMinutesLimit(minutes: Double): String = String.format(Locale.ITALY, "%.0f min", minutes)

internal fun formatKilometers(kilometers: Double): String = String.format(
    Locale.ITALY,
    "%.1f km",
    kilometers,
)

internal fun formatSignedKilometers(kilometers: Double): String = String.format(
    Locale.ITALY,
    "%+.1f km",
    kilometers,
)

internal fun formatTime(value: OffsetDateTime): String = DateTimeFormatter.ofPattern("HH:mm")
    .format(value.atZoneSameInstant(ZoneId.systemDefault()))

internal fun formatDateTime(value: OffsetDateTime): String =
    DateTimeFormatter.ofPattern("dd/MM HH:mm")
        .format(value.atZoneSameInstant(ZoneId.systemDefault()))

internal fun formatPrice(price: CngPrice): String = String.format(
    Locale.ITALY,
    "%.3f %s/%s",
    price.unitPrice,
    price.currency,
    price.unit,
)


/** [reserveFuel] is set when the search also covered the reserve tank. */
internal fun predictiveStatusCopy(
    state: PredictiveSuggestionState,
    fuel: FuelType,
    reserveFuel: FuelType? = null,
): Pair<String, String> = if (reserveFuel != null && state in setOf(
        PredictiveSuggestionState.NO_REACHABLE_STATION,
        PredictiveSuggestionState.NO_ELIGIBLE_STATION,
        PredictiveSuggestionState.NO_COMPLETE_ITINERARY,
    )
) {
    "Viaggio non completabile" to
        "Nessun piano con ${fuel.abbreviation} e ${reserveFuel.abbreviation} arriva a destinazione " +
        "conservando entrambe le riserve con questa deviazione massima. Non fare affidamento su questo itinerario."
} else when (state) {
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
    PredictiveSuggestionState.SEARCH_INCOMPLETE -> Pair(
        "Ricerca interrotta",
        "La ricerca ha raggiunto il limite di calcolo prima di trovare un piano completo. " +
            "Il viaggio potrebbe essere possibile: riduci la deviazione massima, aggiungi una tappa o riprova.",
    )
    PredictiveSuggestionState.SUGGESTED,
    PredictiveSuggestionState.MIXED_FUEL,
    -> error("suggested results use the itinerary screen")
    PredictiveSuggestionState.GASOLINE_FALLBACK -> Pair(
        "Fallback benzina disponibile",
        "Non esiste un itinerario completo con il carburante selezionato, ma la rotta diretta è stimata percorribile usando la benzina e conservando entrambe le riserve.",
    )
}

internal fun String.filterPhoneCharacters(): String = filter { it.isDigit() || it == '+' }

internal val TRIP_COMPACT_BUTTON_PADDING = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
internal const val CNG_CANDIDATE_UI_LOG_TAG = "CompassCngCandidates"
