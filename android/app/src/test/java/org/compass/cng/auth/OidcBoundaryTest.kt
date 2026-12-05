package org.compass.cng.auth

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.compass.cng.data.api.authenticatedRequest
import org.compass.cng.domain.server.ServerConnection
import org.junit.Assert.*
import org.junit.Test

class OidcBoundaryTest {
    private val base = "https://api.example.test/compass/".toHttpUrl()

    @Test fun loginErrorsIdentifyTheStepWithoutDisplayingProviderOrNetworkDetails() {
        assertTrue(loginMessage("Realm.", null, java.io.IOException(java.net.UnknownHostException("private")))
            .let { it.startsWith("Realm.") && it.contains("risolvere") && !it.contains("private") })
        assertTrue(loginMessage("Accesso.", "invalid_scope", null).contains("compass:access"))
        assertEquals("Accesso.", loginMessage("Accesso.", "private", IllegalArgumentException("private")))
    }

    @Test fun bearerCanOnlyTravelWithinTheConfiguredHttpsOriginAndPath() {
        assertTrue(withinApi(base, base.resolve("api/v1/routes")!!))
        for (url in listOf("https://external.example.test/compass/", "http://api.example.test/compass/",
            "https://api.example.test:444/compass/", "https://api.example.test/compass-old/",
            "https://api.example.test/compass/../private/")) {
            assertFalse(withinApi(base, url.toHttpUrl()))
        }
    }

    @Test fun requestIsBoundToItsOriginalIdentityBeforeNetworkDispatch() {
        val connection = ServerConnection.create(base.toString(), oidcSubject = "subject-a")
        val request = connection.authenticatedRequest().url(base).build()
        assertNull(request.header("Authorization"))
        assertEquals("subject-a", request.tag(RequestAccount::class.java)?.subject)
        assertEquals("subject-a", connection.accountKey)
        assertTrue(connection.hasCredentials)
    }
}
