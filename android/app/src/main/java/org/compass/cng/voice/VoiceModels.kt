package org.compass.cng.voice

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request

class VoiceCancelled : Exception()
class VoiceFailure(val code: String, val userMessage: String) : Exception(code)
class VoiceCancellation {
    val cancelled = AtomicBoolean(false)
    @Volatile var cancelNetwork: (() -> Unit)? = null
    fun cancel() { cancelled.set(true); cancelNetwork?.invoke() }
    fun check() { if (cancelled.get()) throw VoiceCancelled() }
}

data class ModelAsset(val name: String, val url: String, val bytes: Long, val sha256: String)
data class VoiceModelSpec(val id: String, val model: String,
    val tokens: String, val vad: String, val assets: List<ModelAsset>) {
    init {
        require(id.matches(Regex("[a-z0-9-]+")))
        require(setOf(model, tokens, vad).size == 3)
        require(assets.size == 3 && assets.map { it.name }.toSet() == setOf(model, tokens, vad))
        assets.forEach { require(it.name.matches(Regex("[a-zA-Z0-9._-]+")) && it.name !in setOf(".", "..") &&
            it.sha256.matches(Regex("[a-f0-9]{64}")) && it.bytes > 0 && it.url.startsWith("https://")) }
    }
    val totalBytes get() = assets.sumOf { it.bytes }
}

object VoiceModelCatalog {
    private const val BASE = "https://huggingface.co/odinjason/it-asr-int8/resolve/" +
        "885c031246e7aa8099a881ab560c47a9fa14b744/"
    internal const val LEGACY_ID = "whisper-base-multilingual-int8-v1"
    val italian = VoiceModelSpec("fastconformer-it-ctc-int8-v1", "model.int8.onnx",
        "tokens.txt", "silero_vad.onnx", listOf(
            ModelAsset("model.int8.onnx", BASE + "model.int8.onnx", 172836959,
                "f704164c7a1ca23300f7220d78a0f1b74521fef825ec3aaa7cbe531ea156f163"),
            ModelAsset("tokens.txt", BASE + "tokens.txt", 4365,
                "955c3b82d9b031aca2447c367975d54ae1b793994ffe4ac9ecc8afd7ccdf87b2"),
            ModelAsset("silero_vad.onnx", "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
                "asr-models/silero_vad.onnx", 643854,
                "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"),
        ))
}

/** Private files, pinned hashes, no archives or credentials. All methods run on the voice worker. */
class VoiceModels(private val root: File, val spec: VoiceModelSpec = VoiceModelCatalog.italian,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followSslRedirects(false)
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(15, java.util.concurrent.TimeUnit.MINUTES).build()) {
    val directory get() = File(root, spec.id)
    fun file(name: String) = File(directory, name)

    fun valid(cancel: VoiceCancellation): Boolean = spec.assets.all { matches(file(it.name), it, cancel) }
    private val legacyDirectory get() = File(root, VoiceModelCatalog.LEGACY_ID)
    fun hasLegacyModel() = legacyDirectory.isDirectory

    fun remove() {
        deleteModel(directory)
        deleteModel(legacyDirectory)
    }

    private fun deleteModel(folder: File) {
        if (!folder.deleteRecursively())
            throw VoiceFailure("storage", "Impossibile rimuovere tutti i file del modello.")
    }

    fun install(cancel: VoiceCancellation, progress: (Int) -> Unit) {
        directory.mkdirs()
        if (!directory.isDirectory)
            throw VoiceFailure("storage", "Impossibile preparare lo spazio per il modello vocale.")
        var remaining = spec.totalBytes
        val pending = spec.assets.filterNot { asset ->
            matches(file(asset.name), asset, cancel).also { if (it) remaining -= asset.bytes }
        }
        if (pending.isNotEmpty() && directory.usableSpace < remaining + 20_000_000)
            throw VoiceFailure("storage", "Spazio insufficiente. Puoi rimuovere il vecchio modello e riprovare.")
        var complete = spec.totalBytes - remaining
        for (asset in pending) {
            cancel.check()
            val part = file(asset.name + ".part")
            val call = client.newCall(Request.Builder().url(asset.url).build())
            cancel.cancelNetwork = { call.cancel() }
            try {
                cancel.check()
                call.execute().use { response ->
                    if (!response.isSuccessful || !response.request.url.isHttps)
                        throw IOException("Model download failed")
                    response.body.byteStream().use { input ->
                        part.outputStream().use { output ->
                            val hash = MessageDigest.getInstance("SHA-256")
                            val buffer = ByteArray(65536)
                            var received = 0L
                            var lastPercent = -1
                            while (true) {
                                cancel.check()
                                val n = input.read(buffer)
                                if (n < 0) break
                                received += n
                                if (received > asset.bytes) throw IOException("Model too large")
                                hash.update(buffer, 0, n); output.write(buffer, 0, n)
                                val percent = ((complete + received) * 100 / spec.totalBytes).toInt()
                                if (percent != lastPercent) { progress(percent); lastPercent = percent }
                            }
                            if (received != asset.bytes || hash.hex() != asset.sha256)
                                throw VoiceFailure("checksum", "Verifica del modello fallita. Riprova il download.")
                            output.fd.sync()
                        }
                    }
                }
                cancel.check()
                Files.move(part.toPath(), file(asset.name).toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE)
                complete += asset.bytes
            } finally { cancel.cancelNetwork = null; part.delete() }
        }
        cancel.check()
        // Keep the old files until the replacement has been verified and committed.
        // Removal can be retried from the dialog if Android cannot delete the files.
        legacyDirectory.deleteRecursively()
        progress(100)
    }

    companion object {
        internal fun matches(file: File, asset: ModelAsset, cancel: VoiceCancellation): Boolean {
            if (!file.isFile || file.length() != asset.bytes) return false
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) { cancel.check(); val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
            }
            return hash.hex() == asset.sha256
        }
        private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
    }
}
