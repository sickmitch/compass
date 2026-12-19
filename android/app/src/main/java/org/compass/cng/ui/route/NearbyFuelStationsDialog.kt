package org.compass.cng.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import org.compass.cng.R
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.NearbyFuelStation
import org.compass.cng.domain.model.PriceFreshness
import org.compass.cng.ui.theme.CompassTextButton

/** Driving time and local arrival clock, or null while the time is unknown. */
internal fun nearbyFuelEta(station: NearbyFuelStation, computedAtEpochMillis: Long?): String? {
    val seconds = station.durationSeconds ?: return null
    val arrival = computedAtEpochMillis?.let {
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(it).plusSeconds(seconds.toLong()), ZoneOffset.UTC)
    }
    return listOfNotNull(formatDuration(seconds), arrival?.let { "arrivo ${formatTime(it)}" })
        .joinToString(" · ")
}

@Composable
internal fun NearbyFuelStationsDialog(
    search: NearbyFuelSearch,
    fuel: FuelType,
    onSelect: (NearbyFuelStation) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fuel_nearest_title, fuel.abbreviation)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (search.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                search.message?.let { InlineError(it) }
                if (!search.loading && search.message == null && search.stations.isEmpty()) {
                    Text(stringResource(R.string.fuel_search_empty, fuel.abbreviation))
                }
                if (search.offline && search.stations.isNotEmpty()) {
                    Text(
                        stringResource(R.string.fuel_nearest_offline_note),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                LazyColumn(Modifier.heightIn(max = 360.dp).testTag("nearest_fuel_stations")) {
                    items(search.stations, key = { it.id }) { station ->
                        CompassTextButton(onClick = { onSelect(station) }) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(station.name ?: station.municipality ?: fuel.abbreviation)
                                val distance = formatDistance(station.roadDistanceMeters ?: station.distanceMeters)
                                Text(
                                    listOfNotNull(station.municipality, distance).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (!search.offline) {
                                    val price = station.price
                                    Text(
                                        when {
                                            price == null -> stringResource(R.string.fuel_nearest_price_unknown)
                                            price.freshness == PriceFreshness.FRESH -> formatPrice(price)
                                            else -> stringResource(
                                                R.string.fuel_nearest_price_stale,
                                                formatPrice(price), formatDateTime(price.observedAt),
                                            )
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Text(
                                    nearbyFuelEta(station, search.computedAtEpochMillis)
                                        ?: stringResource(
                                            if (search.etaLoading) R.string.fuel_nearest_eta_pending
                                            else R.string.fuel_nearest_eta_unknown,
                                        ),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            CompassTextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}
