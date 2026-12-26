package org.compass.cng.domain.system

data class BackendSystemInfo(
    val service: String,
    val version: String,
    val status: String,
) {
    /** Gasoline and diesel endpoints exist from backend 0.8.0. An unreadable version counts as older. */
    val supportsLiquidFuels: Boolean
        get() {
            val parts = version.substringBefore('-').substringBefore('+').split('.')
                .map { it.toIntOrNull() ?: return false }
            val major = parts.getOrElse(0) { 0 }
            return major > 0 || parts.getOrElse(1) { 0 } >= 8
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
