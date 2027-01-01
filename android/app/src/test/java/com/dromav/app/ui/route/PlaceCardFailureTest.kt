package com.dromav.app.ui.route

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceCardFailureTest {
    @Test
    fun reportsTheReason() {
        val reasons = mapOf(
            "PERMISSION_DENIED: Requests from this Android client application com.dromav.app are blocked." to
                "rpc=permission_denied reason=android_app_blocked",
            "PERMISSION_DENIED: Requests to this API x.googleapis.com method y are blocked." to
                "rpc=permission_denied reason=api_not_allowed_for_key",
            "9011: This API key is not authorized to use this service or API. Please check the API restriction" to
                "rpc=none reason=api_not_allowed_for_key",
            "Places UI Kit has not been used in project 123 before or it is disabled." to
                "rpc=none reason=api_not_enabled",
            "RESOURCE_EXHAUSTED: Quota exceeded for quota metric" to "rpc=resource_exhausted reason=quota",
            "something new" to "rpc=none reason=other",
        )
        reasons.forEach { (message, reason) ->
            assertEquals(
                "class=RuntimeException status=none $reason",
                placeCardFailure(RuntimeException("failed", IllegalStateException(message)))
                    .substringBefore(" google="),
            )
        }
    }

    @Test
    fun keepsTheTextOfGoogleWithoutPrivateDetails() {
        val failure = placeCardFailure(
            RuntimeException(
                "9011: Consumer api_key:AIzaSyExample-not_a_real_key of project 123456789012 is denied.\n" +
                    "See https://console.example/apis?project=123456789012 for places/ChIJN1t_tDeuEmsRUsoyG83frY4",
            ),
        )
        assertEquals(
            "google=\"9011: Consumer api_key:# of project # is denied. See # for places/#\"",
            failure.substring(failure.indexOf("google=")),
        )
    }

    @Test
    fun fitsInOneLogEvent() {
        val failure = placeCardFailure(RuntimeException("RESOURCE_EXHAUSTED quota " + "long text ".repeat(60)))
        assertTrue(failure.length <= 256)
    }
}
