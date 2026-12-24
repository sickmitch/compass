package org.compass.cng.offline

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.Locale
import java.util.PriorityQueue
import kotlinx.serialization.Serializable
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.DestinationKind

@Serializable
data class OfflineStreetIndexEntry(val bytes: Long, val sha256: String) {
    fun validate() {
        require(bytes in 1..OfflineStreetIndex.MAX_SOURCE_BYTES && sha256.matches(Regex("[0-9a-f]{64}")))
    }
}

/** A local street or locality: never a POI and never a house number. */
data class OfflinePlaceMatch(
    val id: String,
    val kind: DestinationKind,
    val title: String,
    val subtitle: String?,
    val location: Coordinate,
    val distanceMeters: Int?,
)

/**
 * Offline street/locality search over the `streets.tsv` shipped in regional packages.
 *
 * Import derives a pre-normalized `streets.search` file next to the package; queries stream it
 * line by line, so memory stays constant regardless of how many areas are installed.
 */
object OfflineStreetIndex {
    const val SOURCE = "streets.tsv"
    const val SEARCH = "streets.search"
    const val MAX_SOURCE_BYTES = 64L * 1024 * 1024
    private const val MAX_ROWS = 2_000_000
    private const val MAX_NAME = 120
    private const val HEADER = "#compass-street-index"
    private val KINDS = setOf("city", "town", "village", "hamlet", "suburb", "quarter", "municipality")

    fun normalize(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(Locale.ROOT).replace("ß", "ss"), Normalizer.Form.NFKD)
        val plain = StringBuilder(decomposed.length)
        for (char in decomposed) {
            when {
                Character.getType(char) == Character.NON_SPACING_MARK.toInt() -> Unit
                char.isLetterOrDigit() -> plain.append(char)
                else -> plain.append(' ')
            }
        }
        return plain.split(' ').filter(String::isNotEmpty).joinToString(" ")
    }

    /** Validate the verified source and atomically write its search file. Returns the row count. */
    fun prepare(source: File, target: File, manifest: OfflineManifest): Int {
        val temporary = File(target.parentFile, "$SEARCH.tmp")
        var rows = 0
        try {
            source.bufferedReader(Charsets.UTF_8).use { reader ->
                val header = reader.readLine()?.split('\t')
                require(header != null && header.size == 5 && header[0] == HEADER && header[1] == "1") {
                    "Indice vie non compatibile"
                }
                val comuni = mutableListOf<Pair<String, String?>>()
                temporary.bufferedWriter(Charsets.UTF_8).use { writer ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val fields = line.split('\t')
                        when (fields.firstOrNull()) {
                            "C" -> {
                                require(fields.size == 4 && fields[1] == comuni.size.toString()) { "Indice vie non valido" }
                                comuni += (cleanName(fields[2]) ?: "") to cleanName(fields[3])
                            }
                            "L", "S" -> {
                                require(fields.size == 7 && ++rows <= MAX_ROWS) { "Indice vie non valido" }
                                val street = fields[0] == "S"
                                val id = fields[1]
                                require(id.matches(Regex("[nwc][0-9]{1,19}")))
                                // A single odd name is skipped; structure errors reject the package.
                                val name = cleanName(fields[2])
                                val kind = if (street) null else fields[3].also { require(it in KINDS) }
                                val comuneIndex = fields[if (street) 3 else 4].toInt()
                                require(comuneIndex in -1 until comuni.size)
                                val lat = fields[if (street) 4 else 5].toDouble()
                                val lon = fields[if (street) 5 else 6].toDouble()
                                require(manifest.contains(Coordinate(lat, lon))) { "Indice vie fuori area" }
                                if (name == null) continue
                                val aliases = if (street) {
                                    fields[6].split('|').mapNotNull(::cleanName)
                                } else {
                                    emptyList()
                                }
                                val comune = comuni.getOrNull(comuneIndex)?.takeIf { it.first.isNotEmpty() }
                                val context = when {
                                    comune == null -> null
                                    !street && normalize(comune.first) == normalize(name) -> comune.second
                                    else -> comune.second?.let { "${comune.first} ($it)" } ?: comune.first
                                }
                                val nameKey = normalize(name)
                                val searchKey = listOf(name, *aliases.toTypedArray(), comune?.first.orEmpty(),
                                    comune?.second.orEmpty()).joinToString(" ") { normalize(it) }
                                writer.write(
                                    "$nameKey\t ${searchKey.split(' ').filter(String::isNotEmpty).joinToString(" ")} \t" +
                                        "${kind ?: "street"}\t$id\t$name\t${context.orEmpty()}\t$lat\t$lon\n",
                                )
                            }
                            else -> throw IllegalArgumentException("Indice vie non valido")
                        }
                    }
                }
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return rows
        } finally {
            temporary.delete()
        }
    }

    private fun cleanName(value: String): String? =
        value.trim().takeIf { it.isNotEmpty() && it.length <= MAX_NAME }

    /**
     * Every non-numeric query word must start a word of the name, an alias or the comune.
     * Ranking: exact name, name prefix, whole words in the name, word prefixes in the name,
     * then matches through aliases or the comune; within a tier more query words in the name win,
     * then localities, then distance to [bias]. Results from overlapping areas are deduplicated, and
     * equal labels close together are shown once.
     */
    fun search(files: List<File>, query: String, bias: Coordinate?, limit: Int = 20): List<OfflinePlaceMatch> {
        val normalized = normalize(query)
        val words = normalized.split(' ').filter { it.isNotEmpty() }
        val required = words.filterNot { word -> word.all(Char::isDigit) }
        if (required.isEmpty()) return emptyList()
        val phrase = required.joinToString(" ")
        val needles = required.map { " $it" }
        val comparator = compareBy<Candidate>(
            { it.rank }, { -it.wholeHits }, { -it.prefixHits }, { if (it.locality) 0 else 1 },
            { it.distance }, { it.match.title.length }, { it.match.id },
        )
        // Keep spare candidates: pieces of one long street can share a label and are merged below.
        val capacity = limit * 3
        val best = PriorityQueue(capacity + 1, comparator.reversed())
        val seen = HashSet<String>()
        for (file in files) {
            // An area removed during a query simply stops contributing results.
            runCatching {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val keyEnd = line.indexOf('\t')
                        val searchEnd = line.indexOf('\t', keyEnd + 1)
                        if (keyEnd < 0 || searchEnd < 0) continue
                        var matches = true
                        for (needle in needles) {
                            val at = line.indexOf(needle, keyEnd + 1)
                            if (at < 0 || at >= searchEnd) { matches = false; break }
                        }
                        if (!matches) continue
                        val fields = line.split('\t')
                        if (fields.size != 8 || !seen.add(fields[3])) continue
                        val nameKey = fields[0]
                        val nameWords = " $nameKey "
                        val textRank = when {
                            nameKey == phrase -> 0
                            nameKey.startsWith(phrase) -> 1
                            required.all { nameWords.contains(" $it ") } -> 2
                            needles.all { nameWords.contains(it) } -> 3
                            else -> 4
                        }
                        val locality = fields[2] != "street"
                        val location = Coordinate(fields[6].toDouble(), fields[7].toDouble())
                        val distance = bias?.let { distanceMeters(it, location) }
                        val candidate = Candidate(
                            rank = textRank,
                            wholeHits = required.count { nameWords.contains(" $it ") },
                            prefixHits = needles.count { nameWords.contains(it) },
                            locality = locality,
                            distance = distance ?: 0.0,
                            match = OfflinePlaceMatch(
                                id = fields[3],
                                kind = if (locality) DestinationKind.LOCALITY else DestinationKind.ADDRESS,
                                title = fields[4],
                                subtitle = fields[5].takeIf(String::isNotEmpty),
                                location = location,
                                distanceMeters = distance?.toInt(),
                            ),
                        )
                        best.add(candidate)
                        if (best.size > capacity) best.poll()
                    }
                }
            }
        }
        val results = mutableListOf<OfflinePlaceMatch>()
        for (candidate in best.sortedWith(comparator)) {
            val match = candidate.match
            val repeated = results.any {
                it.title == match.title && it.subtitle == match.subtitle &&
                    distanceMeters(it.location, match.location) <= SAME_LABEL_METERS
            }
            if (!repeated) results += match
            if (results.size == limit) break
        }
        return results
    }

    /** Same label within this distance reads as one place (e.g. two pieces of one long street). */
    private const val SAME_LABEL_METERS = 3_000.0

    private data class Candidate(
        val rank: Int,
        val wholeHits: Int,
        val prefixHits: Int,
        val locality: Boolean,
        val distance: Double,
        val match: OfflinePlaceMatch,
    )

    private fun distanceMeters(a: Coordinate, b: Coordinate): Double {
        val lat = Math.toRadians((a.latitude + b.latitude) / 2)
        val dx = Math.toRadians(b.longitude - a.longitude) * Math.cos(lat)
        val dy = Math.toRadians(b.latitude - a.latitude)
        return 6_371_000.0 * Math.sqrt(dx * dx + dy * dy)
    }
}
