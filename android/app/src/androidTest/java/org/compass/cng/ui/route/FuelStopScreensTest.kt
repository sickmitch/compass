package org.compass.cng.ui.route

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.time.OffsetDateTime
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.fuel.FuelPair
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.PredictiveCngSuggestion
import org.compass.cng.domain.model.RankedCngStations
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.RouteWithCngItinerary
import org.compass.cng.domain.model.RouteWithCngStop
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.domain.system.InMemoryBackendSystemInfoRepository
import org.compass.cng.offline.BackendAvailability
import org.compass.cng.ui.theme.CompassTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class FuelStopScreensTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val availability = BackendAvailability()
    private lateinit var planner: RoutePlannerViewModel

    @Test
    fun gasVehicleOffersTheLiquidStopOfItsPairWithoutTheGasRange() {
        show(version = "0.8.0")
        compose.runOnIdle {
            planner.updateManualFuels(FuelPair(FuelType.DIESEL, FuelType.CNG))
            planner.addIntermediateStop()
        }
        for (label in listOf("Sosta CNG", "Sosta gasolio")) {
            button(label).performScrollTo().assertIsDisplayed().assertIsEnabled()
        }
        compose.onNodeWithText("Sosta benzina").assertDoesNotExist()
        button("Sosta gasolio").performClick()
        compose.onNodeWithText("Cerca stazioni gasolio").assertIsDisplayed()
        compose.onNodeWithText("Autonomia CNG residua (km)").assertDoesNotExist()
        compose.onNodeWithText("la raggiungibilità delle stazioni non è verificata", substring = true)
            .performScrollTo().assertIsDisplayed()
    }

    @Test
    fun unavailableFuelsStayVisibleWithTheReason() {
        show(version = "0.7.1")
        compose.runOnIdle { planner.addIntermediateStop() }
        button("Sosta CNG").performScrollTo().assertIsEnabled()
        button("Sosta benzina").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("versione 0.8.0", substring = true).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { availability.networkChanged(false) }
        compose.onNodeWithText("richiedono il collegamento", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun dieselVehicleSettingsShowOneRangeAndOnlyItsOwnStop() {
        show(version = "0.8.0")
        compose.runOnIdle { planner.openOptions() }
        button("Carburante").performScrollTo().performClick()
        for (label in listOf("Benzina", "Gasolio", "GPL", "Metano (CNG)", "Nessuno")) {
            compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Gasolio").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(FuelPair(FuelType.DIESEL, FuelType.CNG), planner.uiState.value.effectiveFuels)
        }
        compose.onNodeWithText("Nessuno").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(FuelType.DIESEL, planner.uiState.value.effectiveFuelType) }
        compose.onNodeWithText("benzina e gasolio si cercano", substring = true).performScrollTo().assertIsDisplayed()

        compose.runOnIdle { planner.openVehicleProfiles() }
        button("Aggiungi veicolo").performScrollTo().performClick()
        // A new vehicle starts from the liquid fuel in use.
        compose.onNodeWithText("Autonomia gasolio piena (km)").performScrollTo().assertIsDisplayed()
        button("GPL").performScrollTo().performClick()
        compose.onNodeWithText("Autonomia GPL piena (km)").performScrollTo().assertIsDisplayed()
        button("Nessuno").performScrollTo().performClick()
        compose.onNodeWithText("Autonomia GPL piena (km)").assertDoesNotExist()
        compose.onNodeWithText("Autonomia gasolio piena (km)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Riserva gasolio (km)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Autonomia benzina piena (km)").assertDoesNotExist()

        compose.runOnIdle {
            planner.openTripOptions()
            planner.addIntermediateStop()
        }
        button("Sosta gasolio").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Sosta benzina").assertDoesNotExist()
        compose.onNodeWithText("Sosta CNG").assertDoesNotExist()
    }

    private fun button(label: String): SemanticsNodeInteraction =
        compose.onNode(hasText(label) and hasClickAction())

    private fun show(version: String) {
        compose.runOnIdle {
            planner = RoutePlannerViewModel(
                routingRepository = DirectRoutes,
                backendSystemInfoRepository = InMemoryBackendSystemInfoRepository(
                    BackendSystemInfo("compass-api", version, "ok"),
                ),
                backendAvailability = availability,
            )
        }
        compose.setContent {
            val state by planner.uiState.collectAsState()
            CompassTheme(themePreference = state.appTheme) {
                RoutePlannerScreen(
                    viewModel = planner,
                    onStartNavigation = {},
                    onStartNavigationReplay = {},
                    onRequestRouteUpdate = {},
                    onRemoveNextStop = {},
                    onPauseNavigationForRouteEditing = {},
                    onSimulateOffRoute = {},
                    onReplaceUnavailableFuelStop = {},
                    onVoiceGuidanceEnabledChange = {},
                    onCompleteFuelStop = {},
                    onCompleteIntermediateStop = {},
                    onUseCurrentLocation = {},
                    onStopNavigation = {},
                )
            }
        }
        compose.waitUntil(5_000) {
            planner.uiState.value.baseRoute != null && planner.uiState.value.backendSystemInfo != null
        }
    }

    private object DirectRoutes : RoutingRepository {
        override suspend fun previewRoute(
            origin: Coordinate, destination: Coordinate, originDirection: RouteOriginDirection?,
        ) = RoutePreview(
            origin, destination, 100_000.0, 3_600.0, listOf(origin, destination), emptyList(), "valhalla",
        )

        override suspend fun rankedCngStations(
            origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double,
            maximumDetourMinutes: Double, departureAt: OffsetDateTime,
        ): RankedCngStations = error("not requested")

        override suspend fun routeWithCngStop(
            origin: Coordinate, destination: Coordinate, mimitStationId: String,
            originDirection: RouteOriginDirection?,
        ): RouteWithCngStop = error("not requested")

        override suspend fun predictiveCngStations(
            origin: Coordinate, destination: Coordinate, effectiveCngRangeKm: Double,
            estimatedRemainingCngRangeKm: Double, reserveCngRangeKm: Double, maximumDetourMinutes: Double,
            departureAt: OffsetDateTime, excludedMimitStationIds: Set<String>,
            estimatedRemainingGasolineRangeKm: Double?, reserveGasolineRangeKm: Double?,
            originDirection: RouteOriginDirection?,
        ): PredictiveCngSuggestion = error("not requested")

        override suspend fun routeWithCngItinerary(
            origin: Coordinate, destination: Coordinate, mimitStationIds: List<String>,
            effectiveCngRangeKm: Double, estimatedRemainingCngRangeKm: Double, reserveCngRangeKm: Double,
            originDirection: RouteOriginDirection?,
        ): RouteWithCngItinerary = error("not requested")
    }
}
