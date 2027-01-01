package org.compass.cng.di

import android.content.Context
import android.util.Log
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.compass.cng.BuildConfig
import org.compass.cng.data.api.CompassApiClient
import org.compass.cng.data.repository.HttpRoutingRepository
import org.compass.cng.data.favorite.SharedPreferencesFavoritePlaceRepository
import org.compass.cng.data.navigation.SharedPreferencesNavigationRouteStore
import org.compass.cng.data.preferences.SharedPreferencesAppPreferencesRepository
import org.compass.cng.data.server.SharedPreferencesServerConnectionRepository
import org.compass.cng.data.system.HttpBackendSystemInfoRepository
import org.compass.cng.data.vehicle.SharedPreferencesVehicleProfileRepository
import org.compass.cng.domain.RoutingRepository
import org.compass.cng.domain.server.ServerConnection
import org.compass.cng.navigation.NavigationSession
import org.compass.cng.navigation.CompassNavigationRouteRecalculator
import org.compass.cng.navigation.NavigationRouteRecalculator

class AppContainer(context: Context) {
    internal val diagnostics = org.compass.cng.diagnostics.AppSessionLogs(
        java.io.File(context.noBackupFilesDir, "session-logs"), BuildConfig.VERSION_NAME,
    )
    val backendAvailability = org.compass.cng.offline.BackendAvailability()
    val offlineRouting = org.compass.cng.offline.OfflineRoutingController(context.applicationContext, diagnostics::record)
    val voiceSearch by lazy {
        org.compass.cng.voice.VoiceSearchController(context.applicationContext,
            org.compass.cng.voice.VoiceModels(java.io.File(context.noBackupFilesDir, "voice-models")))
    }
    val plannerEventLogger: (String) -> Unit = { event ->
        Log.i(COMPASS_PLANNER_LOG_TAG, event)
    }
    val oidcSession = org.compass.cng.auth.OidcSession(context)
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(oidcSession.interceptor())
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = false
        explicitNulls = true
    }

    private val savedServerConnectionRepository = SharedPreferencesServerConnectionRepository(
        context = context,
        defaultConnection = ServerConnection.create(
            baseUrl = BuildConfig.COMPASS_API_BASE_URL,
            allowInsecureHttp = BuildConfig.COMPASS_API_BASE_URL.startsWith(
                "http://",
                ignoreCase = true,
            ),
        ),
    )

    val serverConnectionRepository = object : org.compass.cng.domain.server.ServerConnectionRepository {
        override fun load(): ServerConnection = if (oidcSession.enabled) {
            ServerConnection.create(BuildConfig.COMPASS_API_BASE_URL, oidcSubject = oidcSession.subject())
        } else savedServerConnectionRepository.load()

        override fun save(connection: ServerConnection): ServerConnection {
            if (oidcSession.enabled) {
                require(connection.baseUrl.trimEnd('/') == BuildConfig.COMPASS_API_BASE_URL.trimEnd('/'))
                return load()
            }
            require(BuildConfig.DEBUG || connection.usesHttps)
            return savedServerConnectionRepository.save(connection)
        }
    }

    val offlineAssets = org.compass.cng.offline.OfflineAssetManager(context.applicationContext,
        offlineRouting, serverConnectionRepository::load, org.compass.cng.offline.OfflineAssetClient(), diagnostics::record)

    private val apiClient = CompassApiClient(
            connectionProvider = serverConnectionRepository::load,
            httpClient = httpClient,
            json = json,
            routingAvailability = backendAvailability::serverResponded,
            eventLogger = { event -> Log.i(COMPASS_API_LOG_TAG, event) },
        )
    val enforcementRepository = org.compass.cng.enforcement.EnforcementRepository(
        owner = {
            val connection = serverConnectionRepository.load()
            org.compass.cng.enforcement.EnforcementRepository.ownerKey(
                connection.baseUrl, connection.accountKey,
            )
        },
        fetch = apiClient::getEnforcementPackage,
        cache = org.compass.cng.enforcement.FileEnforcementCache(
            java.io.File(context.noBackupFilesDir, "enforcement-map.json"), json,
        ),
    )
    private val remoteRoutingRepository: RoutingRepository = HttpRoutingRepository(
        apiClient,
        eventLogger = { event -> Log.i(COMPASS_API_LOG_TAG, event) },
        placeNames = org.compass.cng.BuildConfig.PLACES_UI_KIT_KEY.isEmpty(),
    )
    val routingRepository: RoutingRepository = org.compass.cng.offline.OfflinePlanningRepository(
        remoteRoutingRepository, offlineRouting, backendAvailability, diagnostics::record,
    )
    val backendAvailabilityMonitor = org.compass.cng.offline.BackendAvailabilityMonitor(
        context.applicationContext, backendAvailability, { apiClient.isBackendReady(oidcSession.enabled) },
    )
    val vehicleProfileRepository = SharedPreferencesVehicleProfileRepository(context)
    val favoritePlaceRepository = SharedPreferencesFavoritePlaceRepository(context)
    val appPreferencesRepository = SharedPreferencesAppPreferencesRepository(context)
    val backendSystemInfoRepository = HttpBackendSystemInfoRepository(apiClient)

    private val navigationRouteStore = SharedPreferencesNavigationRouteStore(context)

    /** Both stores drop what has expired when they are read. */
    fun deleteExpiredProviderCoordinates() {
        favoritePlaceRepository.load()
        navigationRouteStore.load()
    }

    val navigationSession = NavigationSession(
        routeStore = navigationRouteStore,
        eventLogger = { event -> Log.i(COMPASS_NAVIGATION_LOG_TAG, event) },
    )
    val enforcementApproach = org.compass.cng.enforcement.ApproachCoordinator(
        repository = enforcementRepository,
        fetch = apiClient::checkEnforcementApproach,
        owner = {
            val connection = serverConnectionRepository.load()
            org.compass.cng.enforcement.EnforcementRepository.ownerKey(connection.baseUrl, connection.accountKey)
        },
        navigation = { navigationSession.state.value },
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() +
            kotlinx.coroutines.Dispatchers.Main.immediate),
    )
    val navigationRouteRecalculator: NavigationRouteRecalculator =
        CompassNavigationRouteRecalculator(remoteRoutingRepository, offlineRouter = offlineRouting)

    private companion object {
        const val COMPASS_API_LOG_TAG = "CompassApi"
        const val COMPASS_NAVIGATION_LOG_TAG = "CompassNavigation"
        const val COMPASS_PLANNER_LOG_TAG = "CompassPlanner"
    }
}
