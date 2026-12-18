package org.compass.cng.domain.preferences

import org.compass.cng.domain.fuel.FuelType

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
