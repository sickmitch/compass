package org.compass.cng.ui.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.util.UUID
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.compass.cng.data.api.CompassApiClient
import org.compass.cng.data.preferences.SharedPreferencesAppPreferencesRepository
import org.compass.cng.data.repository.HttpRoutingRepository
import org.compass.cng.domain.preferences.AppPreferences
import org.compass.cng.domain.preferences.AppThemePreference
import org.compass.cng.domain.system.BackendSystemInfo
import org.compass.cng.domain.system.InMemoryBackendSystemInfoRepository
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
            lateinit var planner: RoutePlannerViewModel
            compose.runOnIdle {
                val client = CompassApiClient("https://example.invalid/", OkHttpClient(), Json)
                planner = RoutePlannerViewModel(
                    routingRepository = HttpRoutingRepository(client),
                    appPreferencesRepository = SharedPreferencesAppPreferencesRepository(context),
                    backendSystemInfoRepository = InMemoryBackendSystemInfoRepository(
                        BackendSystemInfo("compass-api", "0.2.1", "ok"),
                    ),
                    startInFollowMode = true,
                )
                planner.openOptions()
            }
            var isDark = false
            compose.setContent {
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

            select("Tema")
            select("Chiaro")
            compose.runOnIdle { assertEquals(false, isDark) }
            select("Scuro")
            compose.runOnIdle { assertEquals(true, isDark) }
            back()

            select("Percorso")
            select("Autostrade")
            select("Indicazioni vocali")
            compose.onNodeWithText("Routing offline").assertIsDisplayed()
            back()
            compose.runOnIdle {
                assertEquals(
                    AppPreferences(AppThemePreference.DARK, voiceGuidanceDefault = false, highwaysEnabled = false),
                    SharedPreferencesAppPreferencesRepository(context).load(),
                )
            }

            select("Ricerca vocale")
            select("Licenze")
            compose.onNodeWithText("Licenze ricerca vocale").assertIsDisplayed()
            back()
            compose.onNodeWithText("Microfono").assertIsDisplayed()
            back()

            select("Gestione")
            select("Luoghi preferiti")
            compose.onNodeWithText("Posizioni preferite").assertIsDisplayed()
            back()
            compose.onNodeWithText("Connessione al server").assertIsDisplayed()
            back()

            select("Info")
            compose.onNodeWithText("0.2.1").assertIsDisplayed()
            compose.onNodeWithText("Disponibile").assertIsDisplayed()
        } finally {
            compose.activity.deleteSharedPreferences(storage)
        }
    }

    private fun select(label: String) {
        compose.onNodeWithText(label).performClick()
    }

    private fun back() {
        compose.onNodeWithContentDescription("Indietro").performClick()
    }
}
