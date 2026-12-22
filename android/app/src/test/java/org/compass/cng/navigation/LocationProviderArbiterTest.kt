package org.compass.cng.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationProviderArbiterTest {
    @Test
    fun networkFixesAreUsedOnlyWithoutRecentGnss() {
        val arbiter = LocationProviderArbiter(gnssFreshnessMillis = 4_000)
        assertTrue(arbiter.accept(gnss = false, receivedAtMillis = 0))
        assertTrue(arbiter.accept(gnss = true, receivedAtMillis = 1_000))
        assertFalse(arbiter.accept(gnss = false, receivedAtMillis = 2_000))
        assertFalse(arbiter.accept(gnss = false, receivedAtMillis = 5_000))
        assertTrue(arbiter.accept(gnss = false, receivedAtMillis = 5_001))
        assertTrue(arbiter.accept(gnss = true, receivedAtMillis = 6_000))
        assertFalse(arbiter.accept(gnss = false, receivedAtMillis = 6_500))
        arbiter.reset()
        assertTrue(arbiter.accept(gnss = false, receivedAtMillis = 6_600))
    }
}
