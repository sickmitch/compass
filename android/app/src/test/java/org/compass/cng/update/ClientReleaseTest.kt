package org.compass.cng.update

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ClientReleaseTest {
    private val digest = "a".repeat(64)
    private val metadata = """{"draft":false,"prerelease":false,"tag_name":"v1.2.3","assets":[
        {"name":"compass-1.2.3.apk","size":1000,"state":"uploaded","digest":"sha256:$digest",
        "browser_download_url":"https://github.com/sickmitch/compass/releases/download/v1.2.3/compass-1.2.3.apk"}]}"""

    @Test fun stableAssetIsBoundToTagSizeAndDigest() {
        val release = requireNotNull(ClientRelease.parse(metadata))
        assertEquals(ClientVersion(1,2,3), release.version)
        assertEquals(digest, release.sha256)
        assertEquals(1000L, release.size)
        assertTrue(ClientVersion.parse("0.28.100")!! > ClientVersion.parse("0.28.99")!!)
    }

    @Test fun ignoresNonProductionOrAmbiguousMetadata() {
        for ((key, replacement) in listOf(
            "false" to "true", "v1.2.3" to "Latest", "v1.2.3" to "v1.2.3-rc1",
            ".apk" to "-debug.apk", "1.2.3" to "01.2.3", "1000" to "268435457",
            digest to "invalid", "github.com" to "external.invalid", "uploaded" to "open",
        )) assertNull(replacement, ClientRelease.parse(metadata.replace(key, replacement)))
        for (invalid in listOf(
            "1.2.3-debug", "1.2", "999999999999.0.0", "1.2.3/other",
            "1.2.3.0", "1.2.3.01", "1.2.3.4.5", "1.2.3.",
        )) {
            assertNull(ClientVersion.parse(invalid))
        }
    }

    @Test fun transitionIndexOrdersBetweenPatchReleases() {
        val transition = requireNotNull(ClientVersion.parse("0.30.0.1"))
        assertEquals(ClientVersion(0, 30, 0, 1), transition)
        assertEquals("0.30.0.1", transition.toString())
        assertEquals("0.30.0", ClientVersion.parse("0.30.0").toString())
        assertTrue(transition > ClientVersion.parse("0.30.0")!!)
        assertTrue(ClientVersion.parse("0.30.0.10")!! > ClientVersion.parse("0.30.0.9")!!)
        assertTrue(ClientVersion.parse("0.30.1")!! > ClientVersion.parse("0.30.0.9")!!)

        val release = requireNotNull(ClientRelease.parse(metadata.replace("1.2.3", "1.2.3.4")))
        assertEquals(ClientVersion(1, 2, 3, 4), release.version)
        assertEquals(
            "https://github.com/sickmitch/compass/releases/download/v1.2.3.4/compass-1.2.3.4.apk",
            release.downloadUrl,
        )
    }

    @Test fun foregroundThrottleExpiresAndManualCheckHonoursServerBackoff() {
        val now = 90_000_000L
        assertEquals(0L, remainingUpdateDelay(now, now - UPDATE_INTERVAL_MS, 0, false))
        assertEquals(UPDATE_INTERVAL_MS, remainingUpdateDelay(now, now, 0, false))
        assertEquals(0L, remainingUpdateDelay(now, now, 0, true))
        assertEquals(60_000L, remainingUpdateDelay(now, now, now + 60_000L, true))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun pollingChecksOnEntryAtExpiryAndStopsOnCancellation() = runTest {
        var checks = 0
        val job = launch { pollForUpdates { checks++; UPDATE_INTERVAL_MS } }
        runCurrent()
        assertEquals(1, checks)
        advanceTimeBy(UPDATE_INTERVAL_MS)
        runCurrent()
        assertEquals(2, checks)
        job.cancelAndJoin()
        advanceTimeBy(UPDATE_INTERVAL_MS)
        runCurrent()
        assertEquals(2, checks)
    }

    @Test fun rateLimitRespectsBothHeadersWithABoundedFallback() {
        assertEquals(130_000L, retryAt(10_000, "120", "100"))
        assertEquals(180_000L, retryAt(10_000, null, "180"))
        assertEquals(910_000L, retryAt(10_000, null, null))
        assertEquals(86_410_000L, retryAt(10_000, Long.MAX_VALUE.toString(), null))
    }
}
