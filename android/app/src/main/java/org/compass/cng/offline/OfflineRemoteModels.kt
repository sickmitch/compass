package org.compass.cng.offline

import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

val offlineAreaLabels = linkedMapOf("nord-ovest" to "Nord-Ovest", "nord-est" to "Nord-Est",
    "centro" to "Centro", "sud-isole" to "Sud e isole")

fun offlineDisplayName(label: String): String = label.removeSuffix(".zip")
    .replace(Regex("_[0-9]{8}$"), "").let { if (it.equals("italia", ignoreCase = true)) "Pacchetto precedente" else offlineAreaLabels[it] ?: it }

@Serializable
data class RemoteOfflinePackage(val area: String, val label: String, val filename: String,
    val bytes: Long, val sha256: String, val liquidFuels: RemoteLiquidFuels? = null) {
    fun validate() {
        require(area in offlineAreaLabels)
        require(filename.matches(Regex("${Regex.escape(area)}_[0-9]{8}\\.zip")))
        require(bytes in 1..2_000_000_000L && sha256.matches(Regex("[a-f0-9]{64}")))
        liquidFuels?.validate(area)
    }
}

@Serializable
data class RemoteOfflineCatalog(val graph_family: String? = null, val created_at: String? = null,
    val packages: List<RemoteOfflinePackage> = emptyList(), val base_url: String? = null) {
    fun validate() {
        if (packages.isEmpty()) { require(graph_family == null && created_at == null && base_url == null); return }
        require(packages.size == offlineAreaLabels.size && packages.map { it.area }.toSet() == offlineAreaLabels.keys)
        require(graph_family?.matches(Regex("[a-f0-9]{64}")) == true)
        OffsetDateTime.parse(requireNotNull(created_at))
        offlineBaseUrl(requireNotNull(base_url))
        packages.forEach { it.validate() }
        require(packages.map { it.filename.substringAfterLast('_') }.distinct().size == 1)
    }
}

/**
 * Package storage is chosen by the published catalog, so it can move without a new APK.
 * Any HTTPS host is accepted; credentials, query and fragment are rejected.
 */
internal fun offlineBaseUrl(value: String): HttpUrl {
    val url = requireNotNull(value.toHttpUrlOrNull()) { "base_url non valido" }
    require(url.isHttps && value.startsWith("https://", ignoreCase = true)) { "base_url deve usare HTTPS" }
    require(url.username.isEmpty() && url.password.isEmpty() && '@' !in value) { "base_url con credenziali" }
    require(url.query == null && url.fragment == null && '?' !in value && '#' !in value) {
        "base_url con query o fragment"
    }
    require(url.encodedPath.endsWith("/")) { "base_url deve terminare con /" }
    return url
}

internal fun offlineCatalogMessage(catalog: RemoteOfflineCatalog, subscribed: Int, pending: Int, checkedAt: LocalTime): String {
    val published = OffsetDateTime.parse(requireNotNull(catalog.created_at)).format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    val areas = when {
        subscribed == 0 -> null
        pending == 0 -> "Le tue aree sono aggiornate."
        pending == 1 -> "1 area da aggiornare."
        else -> "$pending aree da aggiornare."
    }
    return listOfNotNull(
        "Catalogo aggiornato alle ${checkedAt.format(DateTimeFormatter.ofPattern("HH:mm"))} · mappe del $published.",
        areas,
    ).joinToString("\n")
}

@Serializable
internal data class PublishedOfflineFile(val bytes: Long, val sha256: String)

/** Public catalog schema 2: the server's set plus the download base for its four ZIPs. */
@Serializable
internal data class PublishedOfflineManifest(
    val schema_version: Int,
    val graph_family: String,
    val created_at: String,
    val base_url: String,
    val files: Map<String, PublishedOfflineFile>,
    /** Absent from sets published before backend 0.10.0. */
    val liquid_fuels: Map<String, PublishedOfflineFile> = emptyMap(),
) {
    fun catalog(): RemoteOfflineCatalog {
        require(schema_version == 2 && files.size == offlineAreaLabels.size) { "Catalogo offline non valido" }
        val packages = offlineAreaLabels.map { (area, label) ->
            val (filename, asset) = files.entries.single { it.key.startsWith("${area}_") }
            RemoteOfflinePackage(area, label, filename, asset.bytes, asset.sha256, liquidFuels(area))
        }
        return RemoteOfflineCatalog(graph_family, created_at, packages, base_url).also { it.validate() }
    }

    /** An unusable entry only hides gasoline and diesel: the maps stay available. */
    private fun liquidFuels(area: String): RemoteLiquidFuels? = runCatching {
        liquid_fuels.entries.singleOrNull { it.key.startsWith("${area}_") }
            ?.let { (name, file) -> RemoteLiquidFuels(name, file.bytes, file.sha256).also { it.validate(area) } }
    }.getOrNull()
}

internal fun migrateOfflineSubscriptions(subscriptions: List<OfflineSubscription>): List<OfflineSubscription> {
    val areas = subscriptions.filter { it.area in offlineAreaLabels }
    return areas + subscriptions.filter { it.area == "italia" }.map { it.owner }.distinct().flatMap { owner ->
        offlineAreaLabels.keys.filter { area -> areas.none { it.owner == owner && it.area == area } }
            .map { area -> OfflineSubscription(owner, area) }
    }
}

@Serializable
data class OfflineSubscription(val owner: String, val area: String, val datasetId: String? = null,
    val sha256: String? = null)

/** Monday 06:00 Rome, then daily retries if Sunday's publication is late. */
fun offlineUpdateWeek(now: Instant): Instant = now.atZone(ZoneId.of("Europe/Rome")).let { local ->
    var monday = local.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        .toLocalDate().atTime(6, 0).atZone(local.zone)
    if (monday.toInstant() > now) monday = monday.minusWeeks(1)
    monday.toInstant()
}
