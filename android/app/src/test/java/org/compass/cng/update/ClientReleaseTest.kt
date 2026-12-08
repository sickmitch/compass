package org.compass.cng.update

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
        for (invalid in listOf("1.2.3-debug", "1.2", "999999999999.0.0", "1.2.3/other")) {
            assertNull(ClientVersion.parse(invalid))
        }
    }

    @Test fun rateLimitRespectsBothHeadersWithABoundedFallback() {
        assertEquals(130_000L, retryAt(10_000, "120", "100"))
        assertEquals(180_000L, retryAt(10_000, null, "180"))
        assertEquals(910_000L, retryAt(10_000, null, null))
        assertEquals(86_410_000L, retryAt(10_000, Long.MAX_VALUE.toString(), null))
    }
}
