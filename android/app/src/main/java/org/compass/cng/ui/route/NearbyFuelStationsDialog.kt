package org.compass.cng.ui.route

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.LocalGasStation
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import org.compass.cng.R
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.CngPrice
import org.compass.cng.domain.model.NearbyFuelStation
import org.compass.cng.domain.model.PriceFreshness
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.compassSemanticColors

/** Driving time and local arrival clock, or null while the time is unknown. */
internal fun nearbyFuelEta(station: NearbyFuelStation, computedAtEpochMillis: Long?): String? {
    val seconds = station.durationSeconds ?: return null
    val arrival = computedAtEpochMillis?.let {
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(it).plusSeconds(seconds.toLong()), ZoneOffset.UTC)
    }
    return listOfNotNull(formatDuration(seconds), arrival?.let { "arrivo ${formatTime(it)}" })
        .joinToString(" · ")
}

/** MIMIT registers municipalities in capitals; show them as place names. */
internal fun displayMunicipality(value: String): String =
    value.trim().lowercase(Locale.ITALY).split(Regex("\\s+")).mapIndexed { index, word ->
        if (index > 0 && word in MUNICIPALITY_PARTICLES) word
        else word.split('\'').joinToString("'") { part -> part.replaceFirstChar { it.titlecase(Locale.ITALY) } }
    }.joinToString(" ")

private val MUNICIPALITY_PARTICLES = setOf(
    "di", "de", "del", "della", "delle", "dei", "degli", "d'", "da", "in", "sul", "sulla", "al", "alla", "e",
)

internal fun formatStationPrice(price: CngPrice): String = String.format(
    Locale.ITALY, "%.3f %s/%s", price.unitPrice,
    if (price.currency == "EUR") "€" else price.currency, price.unit,
)

@Composable
internal fun NearbyFuelStationsDialog(
    search: NearbyFuelSearch,
    fuel: FuelType,
    onSelect: (NearbyFuelStation) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().testTag("nearest_fuel_stations"),
                    contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item {
                        NearbyStationsHeader(search, fuel)
                    }
                    search.message?.let { item { InlineError(it) } }
                    if (!search.loading && search.message == null && search.stations.isEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.fuel_search_empty, fuel.abbreviation),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    itemsIndexed(search.stations, key = { _, station -> station.id }) { index, station ->
                        NearbyStationCard(
                            station = station,
                            fuel = fuel,
                            nearest = index == 0,
                            showPrice = !search.offline,
                            eta = nearbyFuelEta(station, search.computedAtEpochMillis),
                            etaLoading = search.etaLoading,
                            onClick = { onSelect(station) },
                        )
                    }
                }
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.96f),
                ) {
                    CompassButton(
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                        contentPadding = TRIP_COMPACT_BUTTON_PADDING,
                    ) {
                        Text(stringResource(R.string.action_close))
                    }
                }
            }
        }
    }
}

@Composable
private fun NearbyStationsHeader(search: NearbyFuelSearch, fuel: FuelType) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.LocalGasStation, contentDescription = null)
                }
            }
            Text(
                stringResource(R.string.fuel_nearest_title, fuel.abbreviation),
                style = MaterialTheme.typography.headlineSmall,
            )
        }
        Text(
            stringResource(R.string.fuel_nearest_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (search.offline && search.stations.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    Icons.Rounded.CloudOff, contentDescription = null, modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.fuel_nearest_offline_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (search.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun NearbyStationCard(
    station: NearbyFuelStation,
    fuel: FuelType,
    nearest: Boolean,
    showPrice: Boolean,
    eta: String?,
    etaLoading: Boolean,
    onClick: () -> Unit,
) {
    val distance = formatDistance(station.roadDistanceMeters ?: station.distanceMeters)
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = Color.Transparent,
        border = BorderStroke(
            if (nearest) 2.dp else 1.dp,
            if (nearest) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        station.name ?: station.municipality?.let(::displayMunicipality) ?: fuel.abbreviation,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(station.municipality?.let(::displayMunicipality), distance).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (showPrice) StationPrice(station.price)
            }
            EtaPill(eta, etaLoading)
        }
    }
}

@Composable
private fun StationPrice(price: CngPrice?) {
    Column(horizontalAlignment = Alignment.End) {
        if (price == null) {
            Text(
                stringResource(R.string.fuel_nearest_price_unknown),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        val fresh = price.freshness == PriceFreshness.FRESH
        Text(
            formatStationPrice(price),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (fresh) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!fresh) {
            Text(
                stringResource(R.string.fuel_nearest_price_stale_short, formatDateTime(price.observedAt)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun EtaPill(eta: String?, loading: Boolean) {
    val semantic = MaterialTheme.compassSemanticColors
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = if (eta != null) semantic.successContainer else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (eta != null) semantic.onSuccessContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (eta == null && loading) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Rounded.Schedule, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                eta ?: stringResource(
                    if (loading) R.string.fuel_nearest_eta_pending else R.string.fuel_nearest_eta_unknown,
                ),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
