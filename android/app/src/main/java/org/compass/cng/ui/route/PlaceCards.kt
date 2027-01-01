package org.compass.cng.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.fragment.compose.AndroidFragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.google.android.libraries.places.widget.PlaceDetailsCompactFragment
import com.google.android.libraries.places.widget.model.Orientation
import kotlinx.coroutines.launch
import org.compass.cng.R
import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.ui.theme.CompassButton
import org.compass.cng.ui.theme.CompassOutlinedButton

/** Google bills every card that loads, so the rest wait for the user's request. */
private const val PLACE_CARD_STEP = 5

/**
 * Results in the order of the server. Google's component shows name and address; distance and added time
 * are Compass data and stay outside it.
 */
@Composable
internal fun PlaceCards(
    results: List<DestinationSuggestion>,
    target: RouteEndpoint,
    enabled: Boolean,
    canLoadMore: Boolean,
    onSelect: (DestinationSuggestion) -> Unit,
    onLoadMore: () -> Unit,
) {
    var visible by rememberSaveable(results.first().id) { mutableIntStateOf(PLACE_CARD_STEP) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        results.take(visible).forEachIndexed { index, result ->
            key(result.id) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PlaceCard(result.providerRef)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                resultDetails(result, target).joinToString(" · "),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            CompassButton(
                                onClick = { onSelect(result) },
                                enabled = enabled,
                                modifier = Modifier.semantics {
                                    contentDescription = "Scegli il risultato ${index + 1}"
                                },
                            ) {
                                Text("Scegli")
                            }
                        }
                    }
                }
            }
        }
        if (results.size > visible || canLoadMore) {
            CompassOutlinedButton(
                onClick = {
                    if (results.size <= visible) onLoadMore()
                    visible += PLACE_CARD_STEP
                },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Carica altri risultati")
            }
        }
    }
}

@Composable
private fun PlaceCard(placeId: String) {
    val arguments = remember {
        PlaceDetailsCompactFragment.newInstance(
            listOf(
                PlaceDetailsCompactFragment.Content.ADDRESS,
                PlaceDetailsCompactFragment.Content.TYPE,
                PlaceDetailsCompactFragment.Content.OPEN_NOW_STATUS,
            ),
            Orientation.HORIZONTAL,
            R.style.Theme_Compass_PlaceCard,
        ).requireArguments()
    }
    AndroidFragment<PlaceDetailsCompactFragment>(
        modifier = Modifier.fillMaxWidth().widthIn(max = 500.dp),
        arguments = arguments,
    ) { fragment ->
        fragment.lifecycleScope.launch { fragment.withStarted { fragment.loadWithPlaceId(placeId) } }
    }
}
