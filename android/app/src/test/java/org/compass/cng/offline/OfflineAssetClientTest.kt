package org.compass.cng.offline

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineAssetClientTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun item(data: ByteArray) = RemoteOfflinePackage("nord-est", "Nord-Est", "nord-est_22112026.zip", data.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) })
    private fun client(server: MockWebServer) = OfflineAssetClient(
        OkHttpClient(), server.url("/raw/latest.json"), server.url("/media/"),
    )

    private fun zipBytes(text: String) = byteArrayOf(0x50, 0x4b, 3, 4) + text.toByteArray()

    @Test fun resumesPartialFileFromLfsMediaWithoutCredentials() = runBlocking {
        MockWebServer().use { server ->
            val data = zipBytes("verified package bytes")
            val item = item(data)
            val folder = temporary.newFolder()
            File(folder, item.sha256 + ".zip.part").writeBytes(data.take(5).toByteArray())
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-${data.size - 1}/${data.size}")
                .setBody(Buffer().write(data.copyOfRange(5, data.size))))
            val result = client(server).download( item, folder)
            assertArrayEquals(data, result.readBytes())
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("bytes=5-", request.getHeader("Range"))
            assertNull(request.getHeader("Authorization"))
            assertEquals("/media/nord-est_22112026.zip", request.path)
        }
    }

    @Test fun corruptDownloadIsDiscardedAndRedirectsNeverForwardCredentials() = runBlocking {
        MockWebServer().use { server ->
            val item = item(zipBytes("good"))
            val folder = temporary.newFolder()
            val client = client(server)
            server.enqueue(MockResponse().setBody(Buffer().write(zipBytes("evil"))))
            try { client.download( item, folder); fail() }
            catch (_: IllegalStateException) { }
            assertFalse(File(folder, item.sha256 + ".zip.part").exists())
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://elsewhere.invalid/file"))
            try { client.download( item, folder); fail() }
            catch (_: java.io.IOException) { }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun policyCanPreventTheRequestBeforeAnyPackageBytesAreFetched() = runBlocking {
        MockWebServer().use { server ->
            try {
                client(server).download( item("data".toByteArray()),
                    temporary.newFolder(), checkTransfer = { error("mobile approval required") })
                fail()
            } catch (_: IllegalStateException) { }
            assertEquals(0, server.requestCount)
        }
    }
    @Test fun readsFourFileManifestAndRejectsAnLfsPointerResponse() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            val item = item(zipBytes("data"))
            val files = offlineAreaLabels.keys.joinToString(",") { area ->
                """"${area}_22112026.zip":{"bytes":${item.bytes},"sha256":"${item.sha256}"}"""
            }
            server.enqueue(MockResponse().setBody(
                """{"schema_version":1,"graph_family":"${"a".repeat(64)}",
                   "created_at":"2026-11-22T01:00:00+01:00","files":{$files}}""",
            ))
            assertEquals(offlineAreaLabels.keys, client.catalog().packages.map { it.area }.toSet())
            val manifestRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/raw/latest.json", manifestRequest.path)
            assertNull(manifestRequest.getHeader("Authorization"))

            val directory = temporary.newFolder()
            server.enqueue(MockResponse().setBody("version https://git-lfs.github.com/spec/v1\n"))
            try {
                client.download(item, directory)
                fail("Git LFS pointers are not package bytes")
            } catch (_: java.io.IOException) { }
            assertTrue(directory.listFiles()!!.isEmpty())
        }
    }
}
