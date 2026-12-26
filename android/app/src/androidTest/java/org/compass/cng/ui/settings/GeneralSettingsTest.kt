package org.compass.cng.ui.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import java.util.UUID
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.compass.cng.data.api.CompassApiClient
import org.compass.cng.data.preferences.SharedPreferencesAppPreferencesRepository
import org.compass.cng.data.repository.HttpRoutingRepository
import org.compass.cng.domain.fuel.FuelPair
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.preferences.AppPreferences
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.domain.system.InMemoryBackendSystemInfoRepository
import org.compass.cng.navigation.NavigationLocation
import org.compass.cng.offline.BackendAvailability
import org.compass.cng.ui.route.RouteEndpoint
import org.compass.cng.ui.route.RoutePlannerScreen
import org.compass.cng.ui.route.RoutePlannerViewModel
import org.compass.cng.ui.theme.CompassTheme
import org.compass.cng.ui.theme.LocalCompassDarkTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class GeneralSettingsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun settingsApplyBothThemesAndPersistExistingPreferences() {
        val storage = "settings-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(compose.activity.applicationContext) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(storage, mode)
        }
        try {
            val availability = BackendAvailability()
            lateinit var planner: RoutePlannerViewModel
            compose.runOnIdle {
                val client = CompassApiClient("https://example.invalid/", OkHttpClient(), Json)
                val preferences = SharedPreferencesAppPreferencesRepository(context)
                preferences.save(AppPreferences())
                planner = RoutePlannerViewModel(
                    routingRepository = HttpRoutingRepository(client),
                    appPreferencesRepository = preferences,
                    backendSystemInfoRepository = InMemoryBackendSystemInfoRepository(
                        BackendSystemInfo("compass-api", "0.2.1", "ok"),
                    ),
                    startInFollowMode = true,
                    backendAvailability = availability,
                )
                planner.updateFollowLocation(NavigationLocation(
                    Coordinate(45.44, 10.99), 5.0, null, null, 0,
                ))
                planner.openOptions()
            }
            var isDark = false
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                val state by planner.uiState.collectAsState()
                CompassTheme(themePreference = state.appTheme) {
                    val dark = LocalCompassDarkTheme.current
                    SideEffect { isDark = dark }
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

            compose.onNodeWithText("Aspetto e guida").assertIsDisplayed()
            select("Tema")
            select("Chiaro")
            compose.runOnIdle { assertEquals(false, isDark) }
            back()
            select("Percorso")
            select("Autostrade")
            select("Indicazioni vocali")
            back()
            select("Tema")
            select("Scuro")
            compose.runOnIdle { assertEquals(true, isDark) }
            back()
            compose.onNodeWithText("Automatico").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    AppPreferences(AppThemePreference.DARK, voiceGuidanceDefault = false, highwaysEnabled = false),
                    SharedPreferencesAppPreferencesRepository(context).load(),
                )
            }

            select("Ricerca vocale")
            select("Licenze")
            header("Licenze").assert(hasStateDescription("Espansa"))
            back()
            compose.onNodeWithText("Microfono").assertDoesNotExist()
            select("Ricerca vocale")
            header("Licenze").assert(hasStateDescription("Espansa"))
            select("Licenze")
            back()

            select("Luoghi preferiti")
            compose.onNodeWithText("Nome").performScrollTo().performTextInput("Casa")
            select("Salva")
            compose.onNodeWithText("Casa").performScrollTo().assertIsDisplayed()
            back()
            select("Connessione al server")
            val connectionControl = if (org.compass.cng.BuildConfig.COMPASS_OIDC_ENABLED) {
                "Accedi con il browser"
            } else {
                "Salva e connetti"
            }
            compose.onNodeWithText(connectionControl).performScrollTo().assertIsDisplayed()
            back()

            select("Info")
            compose.onNodeWithText("0.2.1").performScrollTo().assertIsDisplayed()
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("0.2.1").assertIsDisplayed()
            back()
            select("Debug")
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Copia log").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodesWithText("Copia log")[0].performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Log copiato").fetchSemanticsNodes().isNotEmpty()
            }
            back()
            compose.onNodeWithText("Impostazioni").assertIsDisplayed()
            back()
            compose.onNodeWithText("Impostazioni").assertDoesNotExist()
            compose.runOnIdle {
                planner.navigateBack()
                availability.networkChanged(false)
            }
            compose.onNodeWithContentDescription("Crea viaggio").assertIsDisplayed()
            compose.onNodeWithContentDescription("Modalità offline").assertDoesNotExist()
            compose.onNodeWithContentDescription("Crea viaggio").performClick()
            compose.onNodeWithContentDescription("Modalità offline").assertIsDisplayed()
            compose.runOnIdle { planner.openMapPointPicker(RouteEndpoint.ORIGIN) }
            compose.onNodeWithText("Scegli sulla mappa").assertIsDisplayed()
            compose.onNodeWithContentDescription("Modalità offline").assertDoesNotExist()
            compose.runOnIdle { planner.openRouteConfiguration() }
            compose.onNodeWithContentDescription("Modalità offline").assertIsDisplayed()
            compose.runOnIdle {
                availability.networkChanged(true)
                availability.serverResponded(true)
            }
            compose.onNodeWithContentDescription("Modalità offline").assertDoesNotExist()
        } finally {
            compose.activity.deleteSharedPreferences(storage)
        }
    }

    @Test
    fun onboardingRequiresAChoiceBeforeContinuingWithCng() = verifyFuelOnboarding(
        "Metano (CNG)", FuelPair(FuelType.GASOLINE, FuelType.CNG),
    )

    @Test
    fun onboardingRequiresAChoiceBeforeContinuingWithLpg() = verifyFuelOnboarding(
        "GPL", FuelPair(FuelType.GASOLINE, FuelType.LPG),
    )

    @Test
    fun onboardingAcceptsAVehicleWithoutGas() = verifyFuelOnboarding("Nessuno", FuelPair(FuelType.GASOLINE))

    @Test
    fun onboardingOnAnOlderServerAsksForAGasBesideTheLiquidFuel() {
        val notice = "Il server non supporta ancora benzina e gasolio"
        var older by mutableStateOf(false)
        compose.setContent {
            CompassTheme { FuelOnboarding(error = null, liquidNotice = notice.takeIf { older }, onComplete = {}) }
        }
        compose.onNodeWithText("Nessuno").assertIsEnabled()
        compose.runOnIdle { older = true }
        compose.onNodeWithText("Nessuno").assertIsNotEnabled()
        compose.onNodeWithText(notice).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Gasolio").assertIsEnabled()
        compose.onNodeWithText("GPL").assertIsEnabled()
    }

    private fun verifyFuelOnboarding(label: String, expected: FuelPair) {
        var selected: FuelPair? = null
        compose.setContent {
            CompassTheme { FuelOnboarding(error = null, onComplete = { selected = it }) }
        }
        compose.onNodeWithText("Continua").assertIsNotEnabled()
        compose.onNodeWithText(label).performScrollTo().performClick()
        compose.onNodeWithText("Continua").assertIsNotEnabled()
        compose.onNodeWithText("Benzina").performScrollTo().performClick()
        compose.onNodeWithText("Continua").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(expected, selected) }
    }

    private fun back() {
        compose.onNodeWithContentDescription("Indietro").performClick()
    }

    private fun header(label: String) = compose.onNode(hasText(label) and hasClickAction())

    private fun select(label: String) {
        header(label).performScrollTo().performClick()
    }
}
