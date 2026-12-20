package org.compass.cng.navigation

/** Shared freshness rules for route-free follow and Google search location bias. */
internal object FollowLocationPolicy {
    const val POLL_INTERVAL_MILLIS = 5_000L
    const val REPOLL_AFTER_MILLIS = 10_000L
    const val CAMERA_FIX_MAX_AGE_MILLIS = 10_000L
    const val CAMERA_MAXIMUM_ACCURACY_METERS = 75.0
    const val SEARCH_ORIGIN_MAX_AGE_MILLIS = 120_000L
    const val MAXIMUM_FUTURE_SKEW_MILLIS = 5_000L
    const val SEARCH_BIAS_MAXIMUM_ACCURACY_METERS = 10_000.0
    const val PARKING_FIX_MAX_AGE_MILLIS = 60_000L
    const val PARKING_MAXIMUM_ACCURACY_METERS = 50.0

    fun shouldRepoll(location: NavigationLocation?, nowEpochMillis: Long): Boolean =
        location == null || !isUsable(
            location,
            nowEpochMillis,
            REPOLL_AFTER_MILLIS,
            CAMERA_MAXIMUM_ACCURACY_METERS,
        )

    fun canBiasSearch(location: NavigationLocation, nowEpochMillis: Long): Boolean =
        isUsable(
            location,
            nowEpochMillis,
            SEARCH_ORIGIN_MAX_AGE_MILLIS,
            SEARCH_BIAS_MAXIMUM_ACCURACY_METERS,
        )

    /**
     * Parking needs a recent, accurate fix. Freshness is measured on the device clock at
     * receipt when known: GNSS fix time can run slightly ahead of the system clock, which must
     * not make every fix look like it comes from the future.
     */
    fun canSaveParking(location: NavigationLocation, nowEpochMillis: Long): Boolean =
        isUsable(
            location.copy(
                timestampEpochMillis = location.receivedAtEpochMillis ?: location.timestampEpochMillis,
            ),
            nowEpochMillis,
            PARKING_FIX_MAX_AGE_MILLIS,
            PARKING_MAXIMUM_ACCURACY_METERS,
        )

    private fun isUsable(
        location: NavigationLocation,
        nowEpochMillis: Long,
        maximumAgeMillis: Long,
        maximumAccuracyMeters: Double,
    ): Boolean = location.accuracyMeters.isFinite() &&
        location.accuracyMeters in 0.0..maximumAccuracyMeters &&
        location.timestampEpochMillis in
        (nowEpochMillis - maximumAgeMillis)..
        (nowEpochMillis + MAXIMUM_FUTURE_SKEW_MILLIS)
}
