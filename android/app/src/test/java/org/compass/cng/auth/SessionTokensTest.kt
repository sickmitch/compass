package org.compass.cng.auth

import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SessionTokensTest {
    private val account = RequestAccount("alice")

    @Test fun overlappingChallengesConsumeOneRotatingGrant() = runTest {
        val session = Any()
        val rejected = BearerGrant(account.subject, session, "old")
        var current = rejected
        var exchanges = 0
        val tokens = SessionTokens(Mutex(), { current }, { false }) {
            delay(10)
            exchanges++
            current = BearerGrant(account.subject, session, "new")
        }
        val results = List(12) { async { tokens.get(account, rejected).token } }.awaitAll()
        assertEquals(List(12) { "new" }, results)
        assertEquals(1, exchanges)
    }

    @Test fun temporaryFailureCanRecoverButLogoutAndNewLoginFenceOldChallenges() = runTest {
        val old = BearerGrant(account.subject, Any(), "old")
        var grant: BearerGrant? = old
        var expiring = true
        var attempts = 0
        val tokens = SessionTokens(Mutex(), { grant }, { expiring }) {
            if (++attempts == 1) throw IOException("offline")
            grant = BearerGrant(account.subject, old.identity, "new")
            expiring = false
        }
        assertTrue(runCatching { tokens.get(account, null) }.exceptionOrNull() is IOException)
        assertEquals("new", tokens.get(account, null).token)
        grant = null
        assertTrue(runCatching { tokens.get(account, old) }.exceptionOrNull() is SessionExpired)
        grant = BearerGrant(account.subject, Any(), "another")
        assertTrue(runCatching { tokens.get(account, old) }.exceptionOrNull() is SessionExpired)
        assertEquals(2, attempts)
    }

    @Test fun addressPostRetriesOnlyOnceAndOnlyOnUnauthorized() {
        MockWebServer().use { server ->
            val session = Any()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                authorizedCall(chain) { rejected ->
                    BearerGrant(account.subject, session, if (rejected == null) "old" else "new")
                }
            }.build()
            val payload = """{"query":"Verona","revision":1}"""
            val request = Request.Builder().url(server.url("/api/v1/destinations/suggest"))
                .post(payload.toRequestBody()).build()
            for (secondStatus in listOf(200, 401)) {
                server.enqueue(MockResponse().setResponseCode(401))
                server.enqueue(MockResponse().setResponseCode(secondStatus))
                client.newCall(request).execute().use { assertEquals(secondStatus, it.code) }
                for (value in listOf("old", "new")) {
                    val received = server.takeRequest()
                    assertEquals("Bearer $value", received.getHeader("Authorization"))
                    assertEquals(payload, received.body.readUtf8())
                }
            }
            for (status in listOf(403, 429, 503)) {
                server.enqueue(MockResponse().setResponseCode(status))
                client.newCall(request).execute().use { assertEquals(status, it.code) }
            }
            assertEquals(7, server.requestCount)
        }
    }
}
