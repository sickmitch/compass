package com.dromav.app.di

import android.content.Context
import android.util.Log
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import com.dromav.app.BuildConfig
import com.dromav.app.data.api.DromavApiClient
import com.dromav.app.data.repository.HttpRoutingRepository
import com.dromav.app.data.favorite.SharedPreferencesFavoritePlaceRepository
import com.dromav.app.data.navigation.SharedPreferencesNavigationRouteStore
import com.dromav.app.data.preferences.SharedPreferencesAppPreferencesRepository
import com.dromav.app.data.server.SharedPreferencesServerConnectionRepository
import com.dromav.app.data.system.HttpBackendSystemInfoRepository
import com.dromav.app.data.vehicle.SharedPreferencesVehicleProfileRepository
import com.dromav.app.domain.RoutingRepository
import com.dromav.app.domain.server.ServerConnection
import com.dromav.app.navigation.NavigationSession
import com.dromav.app.navigation.DromavNavigationRouteRecalculator
import com.dromav.app.navigation.NavigationRouteRecalculator

class AppContainer(context: Context) {
    internal val diagnostics = com.dromav.app.diagnostics.AppSessionLogs(
        java.io.File(context.noBackupFilesDir, "session-logs"), BuildConfig.VERSION_NAME,
    )
    val backendAvailability = com.dromav.app.offline.BackendAvailability()
    val offlineRouting = com.dromav.app.offline.OfflineRoutingController(context.applicationContext, diagnostics::record)
    val voiceSearch by lazy {
        com.dromav.app.voice.VoiceSearchController(context.applicationContext,
            com.dromav.app.voice.VoiceModels(java.io.File(context.noBackupFilesDir, "voice-models")))
    }
    val plannerEventLogger: (String) -> Unit = { event ->
        Log.i(DROMAV_PLANNER_LOG_TAG, event)
    }
    val oidcSession = com.dromav.app.auth.OidcSession(context)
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

    val serverConnectionRepository = object : com.dromav.app.domain.server.ServerConnectionRepository {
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

    val offlineAssets = com.dromav.app.offline.OfflineAssetManager(context.applicationContext,
        offlineRouting, serverConnectionRepository::load, com.dromav.app.offline.OfflineAssetClient(), diagnostics::record)

    private val apiClient = DromavApiClient(
            connectionProvider = serverConnectionRepository::load,
            httpClient = httpClient,
            json = json,
            routingAvailability = backendAvailability::serverResponded,
            eventLogger = { event -> Log.i(DROMAV_API_LOG_TAG, event) },
        )
    val enforcementRepository = com.dromav.app.enforcement.EnforcementRepository(
        owner = {
            val connection = serverConnectionRepository.load()
            com.dromav.app.enforcement.EnforcementRepository.ownerKey(
                connection.baseUrl, connection.accountKey,
            )
        },
        fetch = apiClient::getEnforcementPackage,
        cache = com.dromav.app.enforcement.FileEnforcementCache(
            java.io.File(context.noBackupFilesDir, "enforcement-map.json"), json,
        ),
    )
    private val remoteRoutingRepository: RoutingRepository = HttpRoutingRepository(
        apiClient,
        eventLogger = { event -> Log.i(DROMAV_API_LOG_TAG, event) },
        placeNames = com.dromav.app.BuildConfig.PLACES_UI_KIT_KEY.isEmpty(),
    )
    val routingRepository: RoutingRepository = com.dromav.app.offline.OfflinePlanningRepository(
        remoteRoutingRepository, offlineRouting, backendAvailability, diagnostics::record,
    )
    val backendAvailabilityMonitor = com.dromav.app.offline.BackendAvailabilityMonitor(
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
        eventLogger = { event -> Log.i(DROMAV_NAVIGATION_LOG_TAG, event) },
    )
    val enforcementApproach = com.dromav.app.enforcement.ApproachCoordinator(
        repository = enforcementRepository,
        fetch = apiClient::checkEnforcementApproach,
        owner = {
            val connection = serverConnectionRepository.load()
            com.dromav.app.enforcement.EnforcementRepository.ownerKey(connection.baseUrl, connection.accountKey)
        },
        navigation = { navigationSession.state.value },
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() +
            kotlinx.coroutines.Dispatchers.Main.immediate),
    )
    val navigationRouteRecalculator: NavigationRouteRecalculator =
        DromavNavigationRouteRecalculator(remoteRoutingRepository, offlineRouter = offlineRouting)

    private companion object {
        const val DROMAV_API_LOG_TAG = "DromavApi"
        const val DROMAV_NAVIGATION_LOG_TAG = "DromavNavigation"
        const val DROMAV_PLANNER_LOG_TAG = "DromavPlanner"
    }
}
