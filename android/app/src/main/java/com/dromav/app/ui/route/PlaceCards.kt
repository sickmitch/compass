package com.dromav.app.ui.route

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.fragment.compose.AndroidFragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.dromav.app.DromavApplication
import com.dromav.app.R
import com.dromav.app.domain.model.DestinationSuggestion
import com.dromav.app.ui.theme.DromavButton
import com.dromav.app.ui.theme.DromavOutlinedButton
import com.google.android.gms.common.api.ApiException
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.widget.AdvancedPlaceDetailsCompactFragment
import com.google.android.libraries.places.widget.PlaceLoadListener
import com.google.android.libraries.places.widget.model.Orientation
import com.google.android.libraries.places.widget.model.PlaceActionProvider
import kotlinx.coroutines.launch

/** Google bills every card that loads, so the rest wait for the user's request. */
private const val PLACE_CARD_STEP = 5

/** Leaves the card at least 180 dp, the least that Google recommends, next to the button. */
private val BUTTON_BESIDE_CARD_MIN_WIDTH = 290.dp

/**
 * Results in the order of the server. Google's component shows name and address; distance and added time
 * are Dromav data and stay outside it.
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
                    PlaceCardResult(
                        placeId = result.providerRef,
                        details = resultDetails(result, target).joinToString(" · "),
                        position = index + 1,
                        enabled = enabled,
                        onSelect = { onSelect(result) },
                    )
                }
            }
        }
        if (results.size > visible || canLoadMore) {
            DromavOutlinedButton(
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

/** The button sits beside the card, or below it where the card would become too narrow for Google's component. */
@Composable
private fun PlaceCardResult(
    placeId: String,
    details: String,
    position: Int,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val selectButton: @Composable () -> Unit = {
        DromavButton(
            onClick = onSelect,
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = "Scegli il risultato $position" },
        ) {
            Text("Scegli")
        }
    }
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
        val beside = maxWidth >= BUTTON_BESIDE_CARD_MIN_WIDTH * LocalDensity.current.fontScale
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Same place in both layouts: a card that moves would load, and be billed, again.
                Box(modifier = Modifier.weight(1f)) { PlaceCard(placeId) }
                if (beside) selectButton()
            }
            if (details.isNotEmpty() || !beside) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(details, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    if (!beside) selectButton()
                }
            }
        }
    }
}

/** The inherited empty lists remove Google's "Open in Google Maps" button; without a provider it is shown. */
private object NoPlaceActions : PlaceActionProvider {
    override fun addPlaceActionsChangedListener(listener: PlaceActionProvider.OnChangedListener) = Unit

    override fun removePlaceActionsChangedListener(listener: PlaceActionProvider.OnChangedListener) = Unit
}

@Composable
private fun PlaceCard(placeId: String) {
    val arguments = remember {
        AdvancedPlaceDetailsCompactFragment.newInstance(
            listOf(
                AdvancedPlaceDetailsCompactFragment.Content.ADDRESS,
                AdvancedPlaceDetailsCompactFragment.Content.TYPE,
                AdvancedPlaceDetailsCompactFragment.Content.OPEN_NOW_STATUS,
            ),
            Orientation.HORIZONTAL,
            R.style.Theme_Dromav_PlaceCard,
        ).requireArguments()
    }
    AndroidFragment<AdvancedPlaceDetailsCompactFragment>(
        modifier = Modifier.fillMaxWidth().widthIn(max = 500.dp),
        arguments = arguments,
    ) { fragment ->
        fragment.setPlaceActionProvider(NoPlaceActions)
        val diagnostics = (fragment.requireContext().applicationContext as? DromavApplication)?.container?.diagnostics
        fragment.setPlaceLoadListener(object : PlaceLoadListener {
            override fun onSuccess(place: Place) = Unit

            override fun onFailure(e: Exception) {
                Log.w("DromavPlaceCard", "place card failed", e)
                diagnostics?.record("place_card_failed ${placeCardFailure(e)}")
            }
        })
        fragment.lifecycleScope.launch { fragment.withStarted { fragment.loadWithPlaceId(placeId) } }
    }
}

private val RPC_CODES = listOf(
    "permission_denied", "invalid_argument", "unauthenticated", "failed_precondition", "not_found",
    "resource_exhausted", "unimplemented", "deadline_exceeded", "unavailable", "internal",
)

/** Link, API key, other long identifiers and project numbers in Google's message. */
private val PRIVATE_DETAILS = Regex("""https?://\S+|AIza[\w-]*|[\w-]{24,}|\d{5,}""")

/** Labels for the app log, and the text of Google without keys, links or project numbers. */
internal fun placeCardFailure(error: Exception): String {
    val original = generateSequence<Throwable>(error) { it.cause }.take(8)
        .mapNotNull { it.message }.distinct().joinToString(" ")
    val message = original.lowercase()
    val google = PRIVATE_DETAILS.replace(original, "#").replace(Regex("""\s+"""), " ").trim().take(130)
    val reason = when {
        "android client application" in message -> "android_app_blocked"
        "requests to this api" in message || "not authorized to use this service" in message -> "api_not_allowed_for_key"
        "has not been used" in message || "is disabled" in message -> "api_not_enabled"
        "billing" in message -> "billing"
        "quota" in message || "resource_exhausted" in message -> "quota"
        "api key not valid" in message || "api key expired" in message -> "key_invalid"
        "unavailable" in message || "unable to resolve host" in message -> "network"
        else -> "other"
    }
    val status = (error as? ApiException)?.statusCode?.toString() ?: "none"
    val rpc = RPC_CODES.firstOrNull { it in message } ?: "none"
    return "class=${error.javaClass.simpleName} status=$status rpc=$rpc reason=$reason google=\"$google\""
}
