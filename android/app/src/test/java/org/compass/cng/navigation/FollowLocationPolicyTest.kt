package org.compass.cng.navigation

import org.compass.cng.domain.model.Coordinate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowLocationPolicyTest {
    private val now = 1_000_000L

    @Test
    fun missingOrOldFixIsRepolledWhileFreshFixIsRetained() {
        assertTrue(FollowLocationPolicy.shouldRepoll(null, now))
        assertTrue(
            FollowLocationPolicy.shouldRepoll(location(now - 10_001L), now),
        )
        assertFalse(
            FollowLocationPolicy.shouldRepoll(location(now - 9_999L), now),
        )
    }

    @Test
    fun searchBiasRequiresARecentReasonablyAccurateGpsFix() {
        assertTrue(FollowLocationPolicy.canBiasSearch(location(now - 30_000L), now))
        assertFalse(FollowLocationPolicy.canBiasSearch(location(now - 120_001L), now))
        assertFalse(
            FollowLocationPolicy.canBiasSearch(
                location(now, accuracyMeters = 10_001.0),
                now,
            ),
        )
    }

    @Test
    fun cameraRepollsWhenTheCurrentFixIsTooImprecise() {
        assertTrue(
            FollowLocationPolicy.shouldRepoll(
                location(now, accuracyMeters = 76.0),
                now,
            ),
        )
        assertFalse(
            FollowLocationPolicy.shouldRepoll(
                location(now, accuracyMeters = 75.0),
                now,
            ),
        )
    }

    @Test
    fun parkingAcceptsGnssFixAheadOfDeviceClockWhenJustReceived() {
        val ahead = location(now + 800L).copy(receivedAtEpochMillis = now)
        assertTrue(FollowLocationPolicy.canSaveParking(ahead, now))
        assertTrue(FollowLocationPolicy.canSaveParking(location(now + 800L), now))
    }

    @Test
    fun parkingRejectsStaleOrImpreciseFixes() {
        assertFalse(
            FollowLocationPolicy.canSaveParking(
                location(now).copy(receivedAtEpochMillis = now - 60_001L),
                now,
            ),
        )
        assertFalse(FollowLocationPolicy.canSaveParking(location(now - 60_001L), now))
        assertFalse(FollowLocationPolicy.canSaveParking(location(now, accuracyMeters = 51.0), now))
        assertFalse(
            FollowLocationPolicy.canSaveParking(location(now, accuracyMeters = Double.NaN), now),
        )
        assertTrue(FollowLocationPolicy.canSaveParking(location(now, accuracyMeters = 50.0), now))
    }

    private fun location(
        timestampEpochMillis: Long,
        accuracyMeters: Double = 8.0,
    ) = NavigationLocation(
        coordinate = Coordinate(45.4384, 10.9916),
        accuracyMeters = accuracyMeters,
        speedMetersPerSecond = 0.0,
        bearingDegrees = null,
        timestampEpochMillis = timestampEpochMillis,
    )
}
