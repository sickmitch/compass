package org.compass.cng.data.preferences

import org.compass.cng.domain.fuel.FuelType

import android.content.Context
import org.compass.cng.domain.model.RouteObjective
import org.compass.cng.domain.preferences.AppPreferences
import org.compass.cng.domain.preferences.AppPreferencesRepository
import org.compass.cng.domain.preferences.AppThemePreference

class SharedPreferencesAppPreferencesRepository(context: Context) : AppPreferencesRepository {
    private val isUpgrade = context.packageManager.getPackageInfo(context.packageName, 0).let {
        it.lastUpdateTime > it.firstInstallTime
    }
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    private fun loadManualFuel(): FuelType? {
        val knownInstall = preferences.contains(FUEL_KEY)
        val previouslyConfigured = preferences.contains(THEME_KEY) ||
            preferences.contains(VOICE_DEFAULT_KEY) || preferences.contains(HIGHWAYS_ENABLED_KEY)
        return migratedManualFuel(preferences.getString(FUEL_KEY, null),
            knownInstall, isUpgrade || previouslyConfigured).also { fuel ->
            if (!knownInstall) preferences.edit().putString(FUEL_KEY, fuel?.apiValue.orEmpty()).apply()
        }
    }

    override fun load(): AppPreferences = AppPreferences(
        theme = preferences.getString(THEME_KEY, null)
            ?.let { stored -> AppThemePreference.entries.firstOrNull { it.name == stored } }
            ?: AppThemePreference.SYSTEM,
        voiceGuidanceDefault = preferences.getBoolean(VOICE_DEFAULT_KEY, true),
        highwaysEnabled = preferences.getBoolean(HIGHWAYS_ENABLED_KEY, true),
        manualFuelPreference = loadManualFuel(),
        manualReserveFuelPreference = manualReserveFuel(preferences.getString(RESERVE_FUEL_KEY, null)),
        routeObjective = preferences.getString(ROUTE_OBJECTIVE_KEY, null)
            ?.let { stored -> RouteObjective.entries.firstOrNull { it.name == stored } }
            ?: RouteObjective.TIME,
    )

    override fun save(value: AppPreferences): AppPreferences {
        check(
            preferences.edit()
                .putString(THEME_KEY, value.theme.name)
                .putBoolean(VOICE_DEFAULT_KEY, value.voiceGuidanceDefault)
                .putBoolean(HIGHWAYS_ENABLED_KEY, value.highwaysEnabled)
                .putString(FUEL_KEY, value.manualFuelPreference?.apiValue.orEmpty())
                .putString(RESERVE_FUEL_KEY, value.manualReserveFuelPreference.apiValue)
                .putString(ROUTE_OBJECTIVE_KEY, value.routeObjective.name)
                .commit(),
        ) { "app preferences could not be persisted" }
        return value
    }

    private companion object {
        const val PREFERENCES_NAME = "compass_app_preferences"
        const val FUEL_KEY = "manual_fuel_v1"
        const val RESERVE_FUEL_KEY = "manual_reserve_fuel_v1"
        const val ROUTE_OBJECTIVE_KEY = "route_objective_v1"
        const val THEME_KEY = "theme_v1"
        const val VOICE_DEFAULT_KEY = "voice_guidance_default_v1"
        const val HIGHWAYS_ENABLED_KEY = "highways_enabled_v1"
    }
}

internal fun migratedManualFuel(stored: String?, initialized: Boolean, existingInstall: Boolean): FuelType? =
    FuelType.fromApiValue(stored) ?: FuelType.CNG.takeIf { !initialized && existingInstall }

/** Preferences saved before the pair existed mean gasoline, as older vehicle profiles do. */
internal fun manualReserveFuel(stored: String?): FuelType =
    FuelType.fromApiValue(stored)?.takeUnless { it.isGas } ?: FuelType.GASOLINE
