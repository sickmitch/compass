package org.compass.cng.ui.route

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import java.time.OffsetDateTime
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.MixedFuelLeg
import org.compass.cng.domain.model.MixedFuelPlan
import org.compass.cng.domain.model.MixedFuelStop
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.PredictiveRangeBasis
import org.compass.cng.domain.model.PredictiveSuggestionState
import org.compass.cng.domain.model.ReserveFuelRequest
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.SelectedCngStop
import org.compass.cng.ui.theme.CompassTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MixedFuelScreensTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun residualDialogAcceptsZeroAndNeedsAnAnswer() {
        var confirmed = 0
        compose.setContent {
            var remaining by remember { mutableStateOf("") }
            CompassTheme {
                ReserveFuelDialog(
                    gas = FuelType.LPG, reserveFuel = FuelType.DIESEL, remainingInput = remaining,
                    hasProfile = true, plansStops = true, online = true, message = null,
                    onRemainingChanged = { remaining = it }, onConfirm = { confirmed += 1 }, onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("Il solo GPL non basta").assertIsDisplayed()
        compose.onNodeWithText("Cerca un piano").assertIsNotEnabled()
        // The two answers share a row with the same size, dismiss first.
        val confirm = compose.onNodeWithText("Cerca un piano").fetchSemanticsNode().boundsInRoot
        val dismiss = compose.onNodeWithText("Modifica").fetchSemanticsNode().boundsInRoot
        assertEquals(dismiss.top, confirm.top, 1f)
        assertEquals(dismiss.size.width, confirm.size.width, 1f)
        assertEquals(dismiss.size.height, confirm.size.height, 1f)
        assertTrue(dismiss.right < confirm.left)
        compose.onNodeWithText("Autonomia gasolio residua (km)").performTextInput("0")
        compose.onNodeWithText("Cerca un piano").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, confirmed) }
    }

    @Test
    fun proposalShowsTheFuelOfEveryStopAndItsThreeChoices() {
        val actions = mutableListOf<String>()
        compose.setContent {
            CompassTheme {
                CompositionLocalProvider(LocalPlanningFuel provides FuelType.CNG) {
                    MixedFuelPlanContent(
                        online = true, suggestion = proposal(), calculating = false, message = null,
                        onAccept = { actions += "accept" }, onEdit = { actions += "edit" },
                        onCancel = { actions += "cancel" },
                    )
                }
            }
        }
        compose.onNodeWithText("Proposta CNG + gasolio").assertIsDisplayed()
        for (label in listOf("Sosta CNG", "Sosta gasolio", "Ultima tratta · destinazione")) {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(label))
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        for (label in listOf("Accetta il piano", "Modifica", "Annulla")) compose.onNodeWithText(label).performClick()
        compose.runOnIdle { assertEquals(listOf("accept", "edit", "cancel"), actions) }
    }

    private fun proposal(): PredictiveCngSuggestion {
        val origin = Coordinate(45.0, 9.0)
        val destination = Coordinate(40.0, 9.0)
        val time = OffsetDateTime.parse("2026-12-26T12:00:00+01:00")
        val reserve = ReserveFuelRequest(FuelType.DIESEL, 0.0, 30.0, 280.0)
        fun stop(sequence: Int, id: String, fuel: FuelType, gasKm: Double) = MixedFuelStop(
            sequence,
            SelectedCngStop(id, "Stazione $id", "Lodi", "LO", Coordinate(44.0 - sequence, 9.0), time, fuelType = fuel),
            MixedFuelLeg(100_000.0, 4_000.0, 0.0, 150.0, gasKm, 0.0, 0.0), 0,
        )
        return PredictiveCngSuggestion(
            state = PredictiveSuggestionState.MIXED_FUEL, departureAt = time, maximumDetourMinutes = 10.0,
            baseRoute = RoutePreview(origin, destination, 500_000.0, 20_000.0, listOf(origin, destination),
                emptyList(), "valhalla"),
            rangeBasis = PredictiveRangeBasis(230.0, 150.0, 30.0, 120.0, 500.0, 380.0, false,
                "caller_estimated_remaining_range"),
            candidates = emptyList(), itinerary = null, reserveFuel = reserve,
            mixedFuelPlan = MixedFuelPlan(
                reserve, listOf(stop(1, "1", FuelType.CNG, 50.0), stop(2, "9", FuelType.DIESEL, 80.0)),
                MixedFuelLeg(250_000.0, 10_000.0, 200_000.0, 80.0, 30.0, 280.0, 80.0), time.plusHours(5),
                200_000.0, 450_000.0, 18_000.0, 20_400.0,
            ),
        )
    }
}
