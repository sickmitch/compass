package org.compass.cng

import android.app.Application
import android.os.Build
import android.util.Log
import com.google.android.libraries.places.api.Places
import java.io.File
import java.util.Locale
import org.compass.cng.offline.OFFLINE_PROCESS_SUFFIX
import org.compass.cng.di.AppContainer
import org.maplibre.android.MapLibre
import org.maplibre.android.offline.OfflineManager

class CompassApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val processName = if (Build.VERSION.SDK_INT >= 28) getProcessName()
            else File("/proc/self/cmdline").inputStream().use { it.readBytes().decodeToString().substringBefore('\u0000') }
        if (processName == packageName + OFFLINE_PROCESS_SUFFIX) return
        MapLibre.getInstance(this)
        OfflineManager.getInstance(this).setMaximumAmbientCacheSize(
            BuildConfig.COMPASS_MAP_AMBIENT_CACHE_BYTES,
            object : OfflineManager.FileSourceCallback {
                override fun onSuccess() {
                    Log.i(MAP_CACHE_LOG_TAG, "ambient_cache_ready bytes=${BuildConfig.COMPASS_MAP_AMBIENT_CACHE_BYTES}")
                }

                override fun onError(message: String) {
                    Log.w(MAP_CACHE_LOG_TAG, "ambient_cache_configuration_failed message=$message")
                }
            },
        )
        if (BuildConfig.PLACES_UI_KIT_KEY.isNotEmpty()) {
            Places.initializeWithNewPlacesApiEnabled(this, BuildConfig.PLACES_UI_KIT_KEY, Locale.ITALY)
        }
        container = AppContainer(this)
        org.compass.cng.offline.OfflineUpdateJobService.schedule(this, container.offlineAssets)
        org.compass.cng.data.favorite.FavoriteExpiryJobService.schedule(this)
    }

    private companion object {
        const val MAP_CACHE_LOG_TAG = "CompassMapCache"
    }
}
