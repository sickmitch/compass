package org.compass.cng.offline

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineAssetClientTest {
    @get:Rule val temporary = TemporaryFolder()

    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    private val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()

    private fun https() = MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false) }
    private fun item(data: ByteArray) = RemoteOfflinePackage("nord-est", "Nord-Est", "nord-est_22112026.zip", data.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) })
    private fun client(catalog: MockWebServer) = OfflineAssetClient(
        OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build(),
        catalog.url("/offline_packages/latest.json"),
    )
    private fun base(server: MockWebServer) = server.url("/releases/download/offline-packages/").toString()
    private fun zipBytes(text: String) = byteArrayOf(0x50, 0x4b, 3, 4) + text.toByteArray()
    private fun redirect(target: MockWebServer) = MockResponse().setResponseCode(302)
        .setHeader("Location", target.url("/signed/nord-est.zip?sig=temporary"))

    @Test fun resumeFollowsHttpsRedirectKeepingRangeWithoutCredentials() = runBlocking<Unit> {
        https().use { origin -> https().use { storage ->
            val data = zipBytes("verified package bytes")
            val item = item(data)
            val folder = temporary.newFolder()
            File(folder, item.sha256 + ".zip.part").writeBytes(data.take(5).toByteArray())
            origin.enqueue(redirect(storage))
            storage.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-${data.size - 1}/${data.size}")
                .setBody(Buffer().write(data.copyOfRange(5, data.size))))
            val result = client(origin).download(item, base(origin), folder)
            assertArrayEquals(data, result.readBytes())
            val first = origin.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/releases/download/offline-packages/nord-est_22112026.zip", first.path)
            assertEquals("bytes=5-", first.getHeader("Range"))
            val signed = storage.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/signed/nord-est.zip?sig=temporary", signed.path)
            assertEquals("bytes=5-", signed.getHeader("Range"))
            for (request in listOf(first, signed)) {
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
            }
        } }
    }

    @Test fun everyResumeRestartsFromBaseUrlNotTheSignedTarget() = runBlocking<Unit> {
        https().use { origin -> https().use { storage ->
            val data = zipBytes("x".repeat(4096))
            val item = item(data)
            val folder = temporary.newFolder()
            val client = client(origin)
            origin.enqueue(redirect(storage))
            storage.enqueue(MockResponse().setBody(Buffer().write(data))
                .setHeader("Content-Length", data.size)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            try { client.download(item, base(origin), folder); fail() } catch (_: Exception) { }
            val partial = File(folder, item.sha256 + ".zip.part").length()
            assertTrue(partial < data.size)
            origin.enqueue(redirect(storage))
            storage.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes $partial-${data.size - 1}/${data.size}")
                .setBody(Buffer().write(data.copyOfRange(partial.toInt(), data.size))))
            assertArrayEquals(data, client.download(item, base(origin), folder).readBytes())
            assertEquals(2, origin.requestCount)
            origin.takeRequest(); val resumed = origin.takeRequest()
            assertEquals("/releases/download/offline-packages/nord-est_22112026.zip", resumed.path)
            assertEquals(if (partial > 0) "bytes=$partial-" else null, resumed.getHeader("Range"))
        } }
    }

    @Test fun redirectToPlainHttpIsRefusedBeforeContactingIt() = runBlocking<Unit> {
        https().use { origin -> MockWebServer().use { cleartext ->
            val item = item(zipBytes("good"))
            origin.enqueue(MockResponse().setResponseCode(302)
                .setHeader("Location", cleartext.url("/nord-est.zip")))
            try { client(origin).download(item, base(origin), temporary.newFolder()); fail() }
            catch (_: java.io.IOException) { }
            assertEquals(0, cleartext.requestCount)
        } }
    }

    @Test fun corruptDownloadIsDiscarded() = runBlocking<Unit> {
        https().use { origin ->
            val item = item(zipBytes("good"))
            val folder = temporary.newFolder()
            origin.enqueue(MockResponse().setBody(Buffer().write(zipBytes("evil"))))
            try { client(origin).download(item, base(origin), folder); fail() }
            catch (_: IllegalStateException) { }
            assertFalse(File(folder, item.sha256 + ".zip.part").exists())
        }
    }

    @Test fun invalidContentRangeIsRejected() = runBlocking<Unit> {
        https().use { origin ->
            val data = zipBytes("verified package bytes")
            val item = item(data)
            val folder = temporary.newFolder()
            File(folder, item.sha256 + ".zip.part").writeBytes(data.take(5).toByteArray())
            origin.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-${data.size - 1}/${data.size}")
                .setBody(Buffer().write(data)))
            try { client(origin).download(item, base(origin), folder); fail() }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun invalidBaseUrlsAreRejectedWithoutRequests() = runBlocking<Unit> {
        https().use { origin ->
            val host = origin.url("/").let { "${it.host}:${it.port}" }
            for (value in listOf("http://$host/assets/", "https://user:secret@$host/assets/",
                "https://user@$host/assets/", "https://$host/assets/?token=x", "https://$host/assets/#frag",
                "https://$host/assets", "ftp://$host/assets/", "not a url")) {
                try {
                    client(origin).download(item(zipBytes("data")), value, temporary.newFolder())
                    fail("accepted $value")
                } catch (_: IllegalArgumentException) { }
            }
            assertEquals(0, origin.requestCount)
            offlineBaseUrl("https://cdn.example.org/compass/offline/")
        }
    }

    @Test fun policyCanPreventTheRequestBeforeAnyPackageBytesAreFetched() = runBlocking<Unit> {
        https().use { origin ->
            try {
                client(origin).download(item("data".toByteArray()), base(origin),
                    temporary.newFolder(), checkTransfer = { error("mobile approval required") })
                fail()
            } catch (_: IllegalStateException) { }
            assertEquals(0, origin.requestCount)
        }
    }

    private fun manifest(item: RemoteOfflinePackage, schema: Int = 2, baseUrl: String, extra: String = "") =
        offlineAreaLabels.keys.joinToString(",") { area ->
            """"${area}_22112026.zip":{"bytes":${item.bytes},"sha256":"${item.sha256}"}"""
        }.let { files ->
            """{"schema_version":$schema,"graph_family":"${"a".repeat(64)}",
               "created_at":"2026-11-22T01:00:00+01:00","base_url":"$baseUrl",$extra"files":{$files}}"""
        }

    @Test fun readsSchemaTwoCatalogAndRejectsNonZipResponse() = runBlocking<Unit> {
        https().use { origin ->
            val client = client(origin)
            val item = item(zipBytes("data"))
            origin.enqueue(MockResponse().setBody(manifest(item, baseUrl = base(origin), extra = "\"future\":1,")))
            val catalog = client.catalog()
            assertEquals(offlineAreaLabels.keys, catalog.packages.map { it.area }.toSet())
            assertEquals(base(origin), catalog.base_url)
            val manifestRequest = origin.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/offline_packages/latest.json", manifestRequest.path)
            assertNull(manifestRequest.getHeader("Authorization"))

            val directory = temporary.newFolder()
            origin.enqueue(MockResponse().setBody("<html>not a package</html>"))
            try {
                client.download(item, catalog.base_url!!, directory)
                fail("Only ZIP bytes are package bytes")
            } catch (_: java.io.IOException) { }
            assertTrue(directory.listFiles()!!.isEmpty())
        }
    }

    @Test fun readsAndDownloadsGasolineAndDieselBesideTheZip() = runBlocking<Unit> {
        https().use { origin ->
            val data = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0) + "liquid".toByteArray()
            val sha = item(data).sha256
            fun liquid(name: String) = """"liquid_fuels":{"$name":{"bytes":${data.size},"sha256":"$sha"}},"""
            val zip = item(zipBytes("data"))
            origin.enqueue(MockResponse().setBody(manifest(zip, baseUrl = base(origin),
                extra = liquid("centro_22112026_liquid-fuels.json.gz"))))
            val catalog = client(origin).catalog()
            origin.takeRequest(5, TimeUnit.SECONDS)
            val fuels = catalog.packages.associate { it.area to it.liquidFuels }
            assertEquals(1, fuels.values.count { it != null })

            val directory = temporary.newFolder()
            origin.enqueue(MockResponse().setBody(Buffer().write(data)))
            val file = client(origin).downloadLiquidFuels(fuels.getValue("centro")!!, catalog.base_url!!, directory)
            assertArrayEquals(data, file.readBytes())
            assertTrue(origin.takeRequest(5, TimeUnit.SECONDS)!!.path!!.endsWith("/centro_22112026_liquid-fuels.json.gz"))

            // An entry this app cannot use must not hide the maps.
            origin.enqueue(MockResponse().setBody(manifest(zip, baseUrl = base(origin), extra = liquid("centro_new.bin"))))
            val lenient = client(origin).catalog()
            assertEquals(4, lenient.packages.size)
            assertTrue(lenient.packages.all { it.liquidFuels == null })
        }
    }

    @Test fun rejectsSchemaOneAndInvalidBaseUrlInCatalog() = runBlocking<Unit> {
        https().use { origin ->
            val item = item(zipBytes("data"))
            for (body in listOf(manifest(item, schema = 1, baseUrl = base(origin)),
                manifest(item, baseUrl = "http://downloads.example/"),
                manifest(item, baseUrl = "https://downloads.example/?x=1"))) {
                origin.enqueue(MockResponse().setBody(body))
                try { client(origin).catalog(); fail("accepted $body") } catch (_: IllegalArgumentException) { }
            }
        }
    }
}
