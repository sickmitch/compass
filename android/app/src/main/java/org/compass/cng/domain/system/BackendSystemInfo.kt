package org.compass.cng.domain.system

data class BackendSystemInfo(
    val service: String,
    val version: String,
    val status: String,
) {
    /** Gasoline and diesel endpoints exist from backend 0.8.0. An unreadable version counts as older. */
    val supportsLiquidFuels: Boolean
        get() = isAtLeast(minor = 8)

    /** Trips on gas plus a reserve fuel exist from backend 0.9.0. */
    val supportsMixedFuel: Boolean
        get() = isAtLeast(minor = 9)

    private fun isAtLeast(minor: Int): Boolean {
        val parts = version.substringBefore('-').substringBefore('+').split('.')
            .map { it.toIntOrNull() ?: return false }
        return parts.getOrElse(0) { 0 } > 0 || parts.getOrElse(1) { 0 } >= minor
    }
}

interface BackendSystemInfoRepository {
    suspend fun load(): BackendSystemInfo
}

class InMemoryBackendSystemInfoRepository(
    private val value: BackendSystemInfo? = null,
) : BackendSystemInfoRepository {
    override suspend fun load(): BackendSystemInfo = value
        ?: error("backend system information is unavailable")
}
