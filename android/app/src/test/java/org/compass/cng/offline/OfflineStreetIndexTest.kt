package org.compass.cng.offline

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.DestinationKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineStreetIndexTest {
    @get:Rule val folder = TemporaryFolder()

    private val tileName = "2/000/000/001.gph"
    private val tile = "synthetic tile".encodeToByteArray()
    private val header = "#compass-street-index\t1\t2026-12-20T00:00:00+00:00\t2026-12-20T00:00:00Z\t" +
        "a".repeat(64)
    private val index = listOf(
        header,
        "C\t0\tTreviso\tTV",
        "C\t1\tVerona\tVR",
        "C\t2\tSan Bonifacio\tVR",
        "L\tn10\tTreviso\tcity\t0\t45.666700\t12.243000",
        "L\tc2\tSan Bonifacio\tmunicipality\t2\t45.395000\t11.272000",
        "L\tn11\tSan Michele Extra\tsuburb\t1\t45.420000\t11.060000",
        "S\tw1\tVia Roma\t0\t45.660000\t12.240000\t",
        "S\tw2\tVia Roma\t1\t45.440000\t10.990000\tVia Antica Roma",
        "S\tw3\tViale della Repubblica\t0\t45.670000\t12.250000\t",
        "S\tw4\tPiazza Sant'Àngelo\t1\t45.441000\t10.991000\t",
        "S\tw5\tStrada Romana Nord\t-1\t45.500000\t11.500000\t",
        "S\tw7\tCalata Roma\t0\t45.665000\t12.241000\tVia Calata Roma",
        // A second piece of the Treviso Via Roma, 1 km away, shown once.
        "S\tw8\tVia Roma\t0\t45.669000\t12.240000\t",
        // Odd names are skipped without rejecting the area.
        "S\tw6\t \t0\t45.600000\t12.200000\t",
    ).joinToString("\n", postfix = "\n")

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manifest(streets: ByteArray?): OfflineManifest {
        val tiles = listOf(OfflineTile(tileName, tile.size.toLong(), hash(tile)))
        return OfflineManifest(
            2, "3.9.0", "Nord-Est", "2026-12-20", offlineInventoryDigest(tiles), tile.size.toLong(),
            45.0, 10.0, 47.0, 13.0, listOf(listOf(45.4, 11.0), listOf(45.5, 11.1)),
            "© OpenStreetMap contributors — ODbL 1.0", hash(tile), tiles,
            streetIndex = streets?.let { OfflineStreetIndexEntry(it.size.toLong(), hash(it)) },
        )
    }

    private fun pack(streets: ByteArray?, declared: ByteArray? = streets) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            val entries = buildMap {
                put("manifest.json", Json.encodeToString(OfflineManifest.serializer(), manifest(declared)).encodeToByteArray())
                put(tileName, tile)
                streets?.let { put(OfflineStreetIndex.SOURCE, it) }
            }
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray().inputStream()

    private fun prepared(text: String = index): File {
        val dir = folder.newFolder()
        val source = File(dir, OfflineStreetIndex.SOURCE).apply { writeText(text) }
        val target = File(dir, OfflineStreetIndex.SEARCH)
        OfflineStreetIndex.prepare(source, target, manifest(source.readBytes()))
        return target
    }

    @Test fun normalizationIgnoresCaseAccentsAndPunctuation() {
        assertEquals("piazza sant angelo", OfflineStreetIndex.normalize("  Piazza  Sant'Àngelo "))
        assertEquals(OfflineStreetIndex.normalize("VIA DEL CORSO"), OfflineStreetIndex.normalize("via del còrso"))
    }

    @Test fun wordPrefixesMatchNameAliasesAndComune() {
        val file = prepared()
        val roma = OfflineStreetIndex.search(listOf(file), "via roma treviso", bias = null)
        assertEquals(listOf("w1", "w7"), roma.map { it.id })
        assertEquals("Treviso (TV)", roma.first().subtitle)
        assertEquals(DestinationKind.ADDRESS, roma.first().kind)
        assertEquals(Coordinate(45.66, 12.24), roma.first().location)
        assertEquals(listOf("w2"), OfflineStreetIndex.search(listOf(file), "antica rom", null).map { it.id })
        assertEquals(listOf("w4"), OfflineStreetIndex.search(listOf(file), "piazza s angelo", null).map { it.id })
        // House numbers are not indexed and must not hide the street.
        assertEquals(listOf("w1", "w7"), OfflineStreetIndex.search(listOf(file), "Via Roma, 12, Treviso", null).map { it.id })
        assertTrue(OfflineStreetIndex.search(listOf(file), "farmacia", null).isEmpty())
        assertTrue(OfflineStreetIndex.search(listOf(file), "12", null).isEmpty())
    }

    @Test fun localitiesComeFirstThenNearestHomonym() {
        val file = prepared()
        val nearVerona = Coordinate(45.43, 10.99)
        assertEquals(
            listOf("w2", "w1", "w7", "w5"),
            OfflineStreetIndex.search(listOf(file), "roma", nearVerona).map { it.id },
        )
        val treviso = OfflineStreetIndex.search(listOf(file), "treviso", null)
        assertEquals("n10", treviso.first().id)
        assertEquals(DestinationKind.LOCALITY, treviso.first().kind)
        assertEquals("TV", treviso.first().subtitle)
        val municipality = OfflineStreetIndex.search(listOf(file), "san bonifacio", null).single()
        assertEquals("VR", municipality.subtitle)
        assertEquals(1, OfflineStreetIndex.search(listOf(file), "roma", null, limit = 1).size)
    }

    @Test fun moreQueryWordsInTheNameWinAndRepeatedLabelsCollapse() {
        val file = prepared()
        val treviso = Coordinate(45.665, 12.241)
        val results = OfflineStreetIndex.search(listOf(file), "via roma treviso", treviso)
        // Via Roma (two words of the query in the name) beats the nearer Calata Roma (one word).
        assertEquals(listOf("w8", "w7"), results.map { it.id }.take(2))
        assertEquals(1, results.count { it.title == "Via Roma" && it.subtitle == "Treviso (TV)" })
    }

    @Test fun overlappingAreasAreDeduplicatedAndMissingFilesIgnored() {
        val first = prepared()
        val second = prepared()
        val missing = File(folder.root, "removed/${OfflineStreetIndex.SEARCH}")
        val results = OfflineStreetIndex.search(listOf(first, missing, second), "via roma", null)
        assertEquals(listOf("w1", "w2", "w7"), results.map { it.id }.sorted())
    }

    @Test fun malformedOrOutOfAreaRowsAreRejected() {
        for (bad in listOf(
            index.replace("12.240000", "20.000000"),
            index.replace("S\tw1\tVia Roma\t0", "S\tw1\tVia Roma\t7"),
            index.replace("#compass-street-index\t1", "#compass-street-index\t2"),
            index + "X\tunknown\n",
        )) {
            try {
                prepared(bad)
                fail("accepted malformed index")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun packageImportVerifiesAndPreparesTheIndex() = runBlocking {
        val root = folder.newFolder()
        val store = OfflineDatasetStore(root)
        val legacy = store.install(pack(null)) {}
        assertTrue(store.streetSearchFiles(listOf(legacy)).isEmpty())
        val bytes = index.encodeToByteArray()
        val dataset = store.install(pack(bytes)) {}
        val files = OfflineDatasetStore(root).let { it.streetSearchFiles(it.recover()) }
        assertEquals(listOf(File(dataset.directory, OfflineStreetIndex.SEARCH)), files)
        assertEquals(listOf("w1", "w7"), OfflineStreetIndex.search(files, "via roma treviso", null).map { it.id })
        try {
            store.install(pack(ByteArray(bytes.size), bytes)) { fail("corrupt index reached graph probe") }
            fail("corrupt index accepted")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(2, store.all().size)
        assertFalse(root.walkTopDown().any { it.name.endsWith(".tmp") })
    }
}
