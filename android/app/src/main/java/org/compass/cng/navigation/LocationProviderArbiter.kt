package org.compass.cng.navigation

/**
 * Prefers satellite fixes during navigation. Coarse network fixes interleaved with GNSS fixes
 * pull the matched position back and forth, so they are used only when GNSS has gone quiet.
 */
class LocationProviderArbiter(
    private val gnssFreshnessMillis: Long = 4_000,
) {
    private var lastGnssFixAtMillis: Long? = null

    fun accept(gnss: Boolean, receivedAtMillis: Long): Boolean {
        if (gnss) {
            lastGnssFixAtMillis = receivedAtMillis
            return true
        }
        val last = lastGnssFixAtMillis ?: return true
        return receivedAtMillis - last > gnssFreshnessMillis
    }

    fun reset() {
        lastGnssFixAtMillis = null
    }
}
