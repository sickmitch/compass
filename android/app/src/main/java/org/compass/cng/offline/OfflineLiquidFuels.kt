package org.compass.cng.offline

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val MAX_COMPRESSED_BYTES = 32L * 1024 * 1024
private const val MAX_JSON_BYTES = 32 * 1024 * 1024

/** Gasoline and diesel of one area. They stay outside its ZIP, which older apps validate strictly. */
@Serializable
data class RemoteLiquidFuels(val filename: String, val bytes: Long, val sha256: String) {
    fun validate(area: String) {
        require(filename.matches(Regex("${Regex.escape(area)}_[0-9]{8}_liquid-fuels\\.json\\.gz")))
        require(bytes in 1..MAX_COMPRESSED_BYTES && sha256.matches(Regex("[a-f0-9]{64}")))
    }
}

/** Describes the verified file beside an installed graph. Writing it is what completes an update. */
@Serializable
data class InstalledLiquidFuels(val sha256: String, val bytes: Long, val generatedAt: String)

internal object OfflineLiquidFuels {
    private const val ENTRY = "liquid-fuels.json"
    private val json = Json { ignoreUnknownKeys = false }

    private fun data(dataset: InstalledOfflineDataset, sha256: String) =
        File(dataset.directory, "liquid-fuels-$sha256.json.gz")

    fun installed(dataset: InstalledOfflineDataset): InstalledLiquidFuels? = runCatching {
        json.decodeFromString<InstalledLiquidFuels>(File(dataset.directory, ENTRY).readText())
            .takeIf { data(dataset, it.sha256).length() == it.bytes }
    }.getOrNull()

    /** The content was validated when installed, so only its integrity is checked again. */
    fun read(dataset: InstalledOfflineDataset, entry: InstalledLiquidFuels): OfflineFuelInventory =
        decode(data(dataset, entry.sha256), entry.sha256)

    /** Replaces the data of one area. The previous file stays in use until the new one is complete. */
    fun install(dataset: InstalledOfflineDataset, source: File, sha256: String): InstalledLiquidFuels {
        val inventory = decode(source, sha256).validate(dataset.manifest)
        require(inventory.fuels.none { it.isGas }) { "Dati di benzina e gasolio non validi" }
        val target = data(dataset, sha256)
        val temporary = File(dataset.directory, "$ENTRY.tmp")
        val entry = InstalledLiquidFuels(sha256, source.length(), inventory.generatedAt)
        try {
            source.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
            }
            temporary.outputStream().use {
                it.write(json.encodeToString(InstalledLiquidFuels.serializer(), entry).toByteArray())
                it.fd.sync()
            }
            Files.move(temporary.toPath(), File(dataset.directory, ENTRY).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
        dataset.directory.listFiles { file -> file.name.startsWith("liquid-fuels-") && file != target }
            ?.forEach { it.delete() }
        return entry
    }

    /** Keeps the last known data when a new graph is published without them. */
    fun carryOver(from: InstalledOfflineDataset, to: InstalledOfflineDataset) {
        val entry = installed(from) ?: return
        if (installed(to) != null) return
        runCatching { install(to, data(from, entry.sha256), entry.sha256) }
    }

    private fun decode(file: File, sha256: String): OfflineFuelInventory {
        require(file.length() in 1..MAX_COMPRESSED_BYTES)
        val raw = file.readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        require(digest == sha256) { "Verifica SHA-256 di benzina e gasolio fallita" }
        val content = ByteArrayOutputStream()
        GZIPInputStream(raw.inputStream()).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(content.size() + count <= MAX_JSON_BYTES) { "Dati di benzina e gasolio troppo grandi" }
                content.write(buffer, 0, count)
            }
        }
        return json.decodeFromString<OfflineFuelInventory>(content.toString(Charsets.UTF_8.name()))
    }
}

/** One line on the gasoline and diesel data of an installed area; [remote] is its catalog entry. */
internal fun liquidFuelsDetail(
    installed: InstalledLiquidFuels?, remote: RemoteOfflinePackage?, subscribed: Boolean,
): String {
    val published = remote?.liquidFuels
    if (installed == null) return "Benzina e gasolio: " + when {
        remote != null && published == null -> "dati non ancora pubblicati"
        published == null -> "assenti, aggiorna l’area quando sei in linea"
        subscribed -> "da scaricare con Aggiorna aree"
        else -> "assenti, scarica l’area dal catalogo"
    }
    val date = OffsetDateTime.parse(installed.generatedAt).format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    val size = String.format(Locale.ITALY, "%.1f MB", installed.bytes / (1024.0 * 1024))
    val update = if (published != null && published.sha256 != installed.sha256) " · aggiornamento disponibile" else ""
    return "Benzina e gasolio: dati del $date · $size$update"
}
