package org.compass.cng.domain.preferences

import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.RouteObjective

enum class AppThemePreference {
    SYSTEM,
    LIGHT,
    DARK,
    AUTOMATIC,
}

data class AppPreferences(
    val theme: AppThemePreference = AppThemePreference.SYSTEM,
    val voiceGuidanceDefault: Boolean = true,
    val highwaysEnabled: Boolean = true,
    val manualFuelPreference: FuelType? = FuelType.CNG,
    /** Gasoline or diesel beside a manual CNG or LPG preference. */
    val manualReserveFuelPreference: FuelType = FuelType.GASOLINE,
    val routeObjective: RouteObjective = RouteObjective.TIME,
)

interface AppPreferencesRepository {
    fun load(): AppPreferences

    fun save(value: AppPreferences): AppPreferences
}

class InMemoryAppPreferencesRepository(
    initial: AppPreferences = AppPreferences(),
) : AppPreferencesRepository {
    private var value = initial

    override fun load(): AppPreferences = value

    override fun save(value: AppPreferences): AppPreferences = value.also { this.value = it }
}
