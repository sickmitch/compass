package org.compass.cng.offline

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.compass.cng.domain.fuel.FuelType
import org.compass.cng.domain.model.PriceFreshness
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineFuelInventoryTest {
    @get:Rule val folder = TemporaryFolder()

    private val tileName = "2/000/000/001.gph"
    private val tile = "synthetic tile".encodeToByteArray()
    private val fuel = """
        {"schemaVersion":1,"generatedAt":"2026-12-16T08:00:00Z","fuels":["cng","lpg"],
        "stations":[{"id":"123","name":"Dual","municipality":"Verona","latitude":45.4,"longitude":11.0,
        "fuels":["cng","lpg"],"prices":[
        {"fuel":"cng","amount":1.5,"observedAt":"2026-12-16T07:00:00Z","serviceMode":"served"},
        {"fuel":"lpg","amount":0.7,"observedAt":"2026-12-16T07:00:00Z","serviceMode":"self"}],
        "openingHours":null}]}
    """.trimIndent().encodeToByteArray()

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun pack(data: ByteArray? = null, expected: ByteArray? = data): java.io.InputStream {
        val tiles = listOf(OfflineTile(tileName, tile.size.toLong(), hash(tile)))
        val manifest = OfflineManifest(
            2, "3.9.0", "Verona", "2026-12-16", offlineInventoryDigest(tiles), tile.size.toLong(),
            45.0, 10.0, 47.0, 13.0, listOf(listOf(45.4, 11.0), listOf(45.5, 11.1)),
            "© OpenStreetMap contributors — ODbL 1.0", hash(tile), tiles,
            expected?.let { OfflineFuelInventoryEntry(it.size.toLong(), hash(it)) },
        )
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                val entries = buildMap {
                    put("manifest.json", Json.encodeToString(OfflineManifest.serializer(), manifest).encodeToByteArray())
                    put(tileName, tile)
                    data?.let { put("fuel-stations.json", it) }
                }
                entries.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content)
                    zip.closeEntry()
                }
            }
        }.toByteArray().inputStream()
    }

    @Test fun oldGraphRemainsUsableAndNewInventoryKeepsSeparateFuelPrices() = runBlocking {
        val root = folder.newFolder()
        val store = OfflineDatasetStore(root)
        val old = store.install(pack()) {}
        assertNull(store.readFuelInventory(old))
        val current = store.install(pack(fuel)) {}
        assertNotEquals(old.directory, current.directory)
        val restarted = OfflineDatasetStore(root)
        val inventory = requireNotNull(restarted.readFuelInventory(restarted.recover().last()))
        val station = inventory.stations.single()
        val observed = OffsetDateTime.parse(inventory.generatedAt)
        assertEquals("kg", station.price(FuelType.CNG, observed)?.unit)
        assertEquals("l", station.price(FuelType.LPG, observed)?.unit)
        assertEquals(0.7, requireNotNull(station.price(FuelType.LPG, observed)).unitPrice, 0.00001)
        assertEquals(PriceFreshness.STALE, station.price(FuelType.LPG, observed)?.freshness)
    }

    @Test fun invalidInventoryCannotReplaceWorkingGraph() = runBlocking {
        val store = OfflineDatasetStore(folder.newFolder())
        val old = store.install(pack()) {}
        try {
            store.install(pack(ByteArray(fuel.size), fuel)) { fail("corrupt inventory reached graph probe") }
            fail("corrupt inventory accepted")
        } catch (_: IllegalArgumentException) {
            assertEquals(listOf(old), store.recover())
        }
    }
}
