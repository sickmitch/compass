package org.compass.cng.offline

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.compass.cng.domain.fuel.FuelType
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineLiquidFuelsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun liquid(amount: Double = 1.7, latitude: Double = 45.4, fuel: String = "diesel"): File {
        val text = """{"schemaVersion":1,"generatedAt":"2026-12-26T08:00:00+00:00","fuels":["diesel","$fuel"],
            "stations":[{"id":"9","name":"Nove","municipality":null,"latitude":$latitude,"longitude":11.0,
            "fuels":["$fuel"],"prices":[{"fuel":"$fuel","amount":$amount,
            "observedAt":"2026-12-25T08:00:00+00:00","ingestedAt":null,"serviceMode":"self"}],
            "openingHours":null,"phone":null,"brand":null,"operator":null}]}"""
        return folder.newFile().also { file -> GZIPOutputStream(file.outputStream()).use { it.write(text.toByteArray()) } }
    }

    private fun area(family: String): File {
        val tile = "tile $family".toByteArray()
        val tiles = listOf(OfflineTile("2/000/000/001.gph", tile.size.toLong(), hash(tile)))
        val manifest = OfflineManifest(2, "3.9.0", "Nord-Est", "2026-12-26", offlineInventoryDigest(tiles),
            tile.size.toLong(), 45.0, 10.0, 47.0, 13.0, listOf(listOf(45.4, 11.0), listOf(45.5, 11.1)),
            "© OpenStreetMap contributors — ODbL 1.0", family, tiles)
        return folder.newFile().also { file -> ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(Json.encodeToString(OfflineManifest.serializer(), manifest).toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry(tiles.single().path)); zip.write(tile); zip.closeEntry()
        } }
    }

    private fun install(store: OfflineDatasetStore) = runBlocking {
        area("a".repeat(64)).inputStream().use { store.install(it) {} }
    }
    private fun add(dataset: InstalledOfflineDataset, file: File) =
        OfflineLiquidFuels.install(dataset, file, hash(file.readBytes()))

    @Test fun dataIsAddedToAnInstalledAreaAndSurvivesRestart() {
        val root = folder.newFolder()
        val dataset = install(OfflineDatasetStore(root))
        assertNull(OfflineLiquidFuels.installed(dataset))
        val entry = add(dataset, liquid())
        val restored = OfflineDatasetStore(root).recover().single()
        assertEquals(entry, OfflineLiquidFuels.installed(restored))
        val station = OfflineLiquidFuels.read(restored, entry).stations.single()
        assertEquals(setOf(FuelType.DIESEL), station.fuels)
        assertEquals("l", station.prices.single().fuel.priceUnit)
    }

    @Test fun updateReplacesTheFileAndAnInvalidOneKeepsTheOld() {
        val dataset = install(OfflineDatasetStore(folder.newFolder()))
        add(dataset, liquid(1.7))
        val second = add(dataset, liquid(1.8))
        assertEquals(1, dataset.directory.listFiles { f -> f.name.endsWith(".json.gz") }!!.size)
        val tampered = liquid(1.9)
        for (attempt in listOf<() -> Unit>(
            { OfflineLiquidFuels.install(dataset, tampered, "0".repeat(64)) },
            { add(dataset, liquid(latitude = 40.0)) },
            { add(dataset, liquid(fuel = "cng")) },
        )) {
            assertThrows(IllegalArgumentException::class.java) { attempt() }
            assertEquals(second, OfflineLiquidFuels.installed(dataset))
            assertEquals(1.8, OfflineLiquidFuels.read(dataset, second).stations.single().prices.single().amount, 0.0)
        }
    }

    @Test fun damagedFileIsNotOffered() {
        val dataset = install(OfflineDatasetStore(folder.newFolder()))
        val entry = add(dataset, liquid())
        val file = dataset.directory.listFiles { f -> f.name.endsWith(".json.gz") }!!.single()
        val size = file.length().toInt()
        file.writeBytes(ByteArray(size))
        assertThrows(IllegalArgumentException::class.java) { OfflineLiquidFuels.read(dataset, entry) }
        file.writeBytes(ByteArray(size - 1))
        assertNull(OfflineLiquidFuels.installed(dataset))
    }

    @Test fun oversizedContentIsRejectedWhileDecompressing() {
        val dataset = install(OfflineDatasetStore(folder.newFolder()))
        val bomb = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { gzip -> repeat(33) { gzip.write(ByteArray(1024 * 1024) { ' '.code.toByte() }) } }
        }.toByteArray()
        val file = folder.newFile().apply { writeBytes(bomb) }
        assertThrows(IllegalArgumentException::class.java) { add(dataset, file) }
        assertNull(OfflineLiquidFuels.installed(dataset))
    }

    @Test fun newGraphKeepsTheLastKnownDataUntilTheyAreUpdated() = runBlocking {
        val store = OfflineDatasetStore(folder.newFolder())
        store.subscribe("server", "nord-est", true)
        suspend fun update(family: String) {
            val file = area(family)
            val catalog = RemoteOfflineCatalog(family, "2026-12-26T04:00:00+01:00", offlineAreaLabels.map { (area, label) ->
                RemoteOfflinePackage(area, label, "${area}_26122026.zip", file.length(), hash(file.readBytes()))
            }, "https://downloads.example/offline/")
            store.replaceSubscribed("server", store.subscriptions(), catalog, mapOf("nord-est" to file)) {}
        }
        update("a".repeat(64))
        val first = store.all().single()
        val entry = add(first, liquid())
        update("b".repeat(64))
        val second = store.all().single()
        assertNotEquals(first.directory, second.directory)
        assertFalse(first.directory.exists())
        assertEquals(entry, OfflineLiquidFuels.installed(second))
    }

    @Test fun onlyTheDataMissingFromTheSubscribedAreaAreDownloaded() {
        val published = RemoteLiquidFuels("centro_26122026_liquid-fuels.json.gz", 10, "a".repeat(64))
        val item = RemoteOfflinePackage("centro", "Centro", "centro_26122026.zip", 1, "b".repeat(64), published)
        val subscriptions = listOf(OfflineSubscription("server", "centro", "dataset"))
        fun missing(sha: String?) = missingLiquidFuels(item, subscriptions, listOf(OfflineRoutingPackage("dataset",
            "Centro", "", 1, liquidFuels = sha?.let { InstalledLiquidFuels(it, 10, "2026-12-26T08:00:00Z") })))
        assertEquals(published, missing(null))
        assertEquals(published, missing("c".repeat(64)))
        assertNull(missing("a".repeat(64)))
        assertNull(missingLiquidFuels(item.copy(liquidFuels = null), subscriptions, emptyList()))
    }

    @Test fun settingsStatePresenceSizeAndUpdates() {
        val installed = InstalledLiquidFuels("a".repeat(64), 1_572_864, "2026-12-26T08:00:00+00:00")
        val remote = RemoteOfflinePackage("centro", "Centro", "centro_26122026.zip", 1, "b".repeat(64),
            RemoteLiquidFuels("centro_26122026_liquid-fuels.json.gz", 10, "a".repeat(64)))
        assertEquals("Benzina e gasolio: dati del 26/12/2026 · 1,5 MB", liquidFuelsDetail(installed, remote, true))
        assertTrue(liquidFuelsDetail(installed.copy(sha256 = "c".repeat(64)), remote, true)
            .endsWith("aggiornamento disponibile"))
        assertTrue(liquidFuelsDetail(null, remote, true).endsWith("da scaricare con Aggiorna aree"))
        assertTrue(liquidFuelsDetail(null, remote, false).endsWith("scarica l’area dal catalogo"))
        assertTrue(liquidFuelsDetail(null, remote.copy(liquidFuels = null), true).endsWith("non ancora pubblicati"))
        assertTrue(liquidFuelsDetail(null, null, true).endsWith("quando sei in linea"))
    }
}
