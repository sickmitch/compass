package com.dromav.app.ui.route

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaceCardFailureTest {
    @Test
    fun reportsTheReasonWithoutTheMessageOfGoogle() {
        val reasons = mapOf(
            "PERMISSION_DENIED: Requests from this Android client application com.dromav.app are blocked." to
                "android_app_blocked",
            "PERMISSION_DENIED: Requests to this API x.googleapis.com method y are blocked." to
                "api_not_allowed_for_key",
            "Places UI Kit has not been used in project 123 before or it is disabled." to "api_not_enabled",
            "RESOURCE_EXHAUSTED: Quota exceeded for quota metric" to "quota",
            "something new" to "other",
        )
        reasons.forEach { (message, reason) ->
            assertEquals(
                "class=RuntimeException status=none reason=$reason",
                placeCardFailure(RuntimeException("failed", IllegalStateException(message)).let {
                    RuntimeException(it)
                }),
            )
        }
    }
}
