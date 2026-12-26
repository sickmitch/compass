package org.compass.cng.offline

import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.compass.cng.data.api.decodeCancellable
import org.compass.cng.domain.server.ServerConnection

internal fun offlineOwner(connection: ServerConnection): String = MessageDigest.getInstance("SHA-256")
    .digest("${connection.baseUrl}\n${connection.accountKey}".toByteArray()).joinToString("") { "%02x".format(it) }

class OfflineAssetClient internal constructor(client: OkHttpClient, private val manifest: HttpUrl) {
    constructor() : this(
        OkHttpClient(),
        ("https://raw.githubusercontent.com/sickmitch/compass/refs/heads/" +
            "offline-assets/offline_packages/latest.json").toHttpUrl(),
    )

    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .callTimeout(0, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    // Storage hosts redirect to short-lived signed URLs. followSslRedirects(false) keeps every hop
    // on HTTPS; OkHttp keeps Range on redirects and the client never sends credentials.
    private val downloads = http.newBuilder().followRedirects(true).build()
    // schema_version gates incompatible changes; additive fields must not break installed clients.
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun catalog(): RemoteOfflineCatalog = try {
        val request = Request.Builder().url(manifest).build()
        http.newCall(request).apply { timeout().timeout(60, TimeUnit.SECONDS) }.decodeCancellable { response ->
            if (!response.isSuccessful) throw IOException("Catalogo offline non disponibile (HTTP ${response.code})")
            val content = java.io.ByteArrayOutputStream().also { buffer ->
                response.body.byteStream().use { input ->
                    val chunk = ByteArray(4096)
                    while (buffer.size() <= 65536) {
                        val count = input.read(chunk)
                        if (count < 0) break
                        buffer.write(chunk, 0, count)
                    }
                }
            }.toByteArray()
            require(content.size <= 65536) { "Catalogo troppo grande" }
            json.decodeFromString<PublishedOfflineManifest>(content.decodeToString()).catalog()
        }
    } catch (error: UnknownHostException) {
        throw IOException(
            "Catalogo offline irraggiungibile. Le aree installate restano disponibili.",
            error,
        )
    }

    /**
     * Partial data is keyed by SHA within the account’s local download directory; Range resumes across
     * OS job interruptions. Every attempt starts again from [baseUrl]: signed redirect targets expire
     * and are never stored.
     */
    suspend fun download(item: RemoteOfflinePackage, baseUrl: String, directory: File,
        checkTransfer: () -> Unit = {},
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): File {
        item.validate()
        return fetch(OfflineFile(item.filename, item.bytes, item.sha256, ".zip.part", ZIP_HEADER), baseUrl,
            directory, checkTransfer, progress)
    }

    /** Same transfer rules as the ZIP, for its small gasoline and diesel companion. */
    suspend fun downloadLiquidFuels(item: RemoteLiquidFuels, baseUrl: String, directory: File,
        checkTransfer: () -> Unit = {},
    ): File = fetch(OfflineFile(item.filename, item.bytes, item.sha256, LIQUID_FUELS_PART, GZIP_HEADER), baseUrl,
        directory, checkTransfer) { _, _ -> }

    private class OfflineFile(val filename: String, val bytes: Long, val sha256: String, val suffix: String,
        val header: okio.ByteString)

    private suspend fun fetch(item: OfflineFile, baseUrl: String, directory: File,
        checkTransfer: () -> Unit, progress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val source = offlineBaseUrl(baseUrl).newBuilder().addPathSegment(item.filename).build()
        directory.mkdirs()
        val file = File(directory, item.sha256 + item.suffix)
        if (file.length() > item.bytes) file.delete()
        val offset = file.length()
        if (offset < item.bytes) {
            checkTransfer()
            check(directory.usableSpace > item.bytes - offset + 64L * 1024 * 1024) { "Spazio insufficiente per il download" }
            val request = Request.Builder().url(source)
                .header("Accept-Encoding", "identity").apply {
                    if (offset > 0) header("Range", "bytes=$offset-")
                }.build()
            val job = currentCoroutineContext()
            coroutineScope {
                val call = downloads.newCall(request)
                val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    runInterruptible(Dispatchers.IO) {
                        call.execute().use { response ->
                            if (response.code != 200 && response.code != 206) {
                                throw IOException("Download non disponibile (HTTP ${response.code})")
                            }
                            if (!response.request.url.isHttps) throw IOException("Download non HTTPS rifiutato")
                            val resumed = response.code == 206
                            if (resumed) require(response.header("Content-Range") == "bytes $offset-${item.bytes - 1}/${item.bytes}") {
                                "Risposta parziale non valida"
                            }
                            if (!resumed && !response.body.source().rangeEquals(0, item.header)) {
                                throw IOException("Risposta priva del contenuto atteso")
                            }
                            var count = if (resumed) offset else 0L
                            java.io.FileOutputStream(file, resumed).use { output ->
                                response.body.byteStream().use { input ->
                                    val buffer = ByteArray(256 * 1024)
                                    var reported = 0L
                                    while (true) {
                                        job.ensureActive()
                                        checkTransfer()
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        count += n
                                        require(count <= item.bytes) { "Dimensione del download non valida" }
                                        output.write(buffer, 0, n)
                                        if (count - reported >= 1024 * 1024) {
                                            progress(count, item.bytes)
                                            reported = count
                                        }
                                    }
                                }
                                output.fd.sync()
                            }
                            if (count != item.bytes) throw IOException("Download interrotto: verrà ripreso")
                        }
                    }
                } finally { cancellation.cancel() }
            }
        }
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                ensureActive()
                val n = input.read(buffer); if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        if (hash.digest().joinToString("") { "%02x".format(it) } != item.sha256) {
            file.delete(); error("Verifica SHA-256 del download fallita")
        }
        file
    }
    internal companion object {
        const val LIQUID_FUELS_PART = ".liquid-fuels.part"
        private val ZIP_HEADER = okio.ByteString.of(0x50, 0x4b, 0x03, 0x04)
        private val GZIP_HEADER = okio.ByteString.of(0x1f, 0x8b.toByte(), 0x08)
    }
}
