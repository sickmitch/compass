package org.compass.cng.offline

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineSubscriptionsTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun pack(family: String, label: String): File {
        val bytes = "$family $label".toByteArray()
        val tile = OfflineTile("2/000/777/001.gph", bytes.size.toLong(), hash(bytes))
        val manifest = OfflineManifest(2, "3.9.0", label, "2026-11-22", offlineInventoryDigest(listOf(tile)),
            bytes.size.toLong(), 45.0, 10.0, 46.0, 12.0, listOf(listOf(45.1, 10.1), listOf(45.2, 10.2)),
            "© OpenStreetMap contributors — ODbL 1.0", family, listOf(tile))
        return temporary.newFile().also { file -> ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json")); zip.write(Json.encodeToString(manifest).toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry(tile.path)); zip.write(bytes); zip.closeEntry()
        } }
    }
    private fun catalog(family: String, files: Map<String, File>) = RemoteOfflineCatalog(family, "2026-11-22T04:00:00+01:00",
        offlineAreaLabels.map { (area, label) -> RemoteOfflinePackage(area, label, "${area}_22112026.zip",
            files[area]?.length() ?: 1, files[area]?.readBytes()?.let(::hash) ?: "0".repeat(64)) },
        "https://downloads.example/offline/")

    @Test fun replacementOfAllSubscribedAreasIsAtomicAndSurvivesRestart() = kotlinx.coroutines.runBlocking<Unit> {
        val root = temporary.newFolder()
        val store = OfflineDatasetStore(root)
        store.subscribe("server", "nord-est", true)
        store.subscribe("server", "nord-ovest", true)
        val first = mapOf("nord-est" to pack("a".repeat(64), "same"), "nord-ovest" to pack("a".repeat(64), "same"))
        store.replaceSubscribed("server", store.subscriptions(), catalog("a".repeat(64), first), first) { }
        val original = store.all()
        assertEquals(2, store.subscriptions().size)
        val next = mapOf("nord-est" to pack("b".repeat(64), "same"), "nord-ovest" to pack("b".repeat(64), "same"))
        var probes = 0
        try {
            store.replaceSubscribed("server", store.subscriptions(), catalog("b".repeat(64), next), next) {
                if (++probes == 2) error("native failure")
            }; fail()
        } catch (_: IllegalStateException) { }
        assertEquals(original, store.recover())
        assertTrue(store.subscriptions().all { it.datasetId in original.map { p -> p.directory.name } })
        store.replaceSubscribed("server", store.subscriptions(), catalog("b".repeat(64), next), next) { }
        val recovered = OfflineDatasetStore(root)
        assertTrue(recovered.recover().all { it.manifest.graphFamily == "b".repeat(64) })
        assertTrue(original.none { it.directory.exists() })
        assertEquals(2, recovered.subscriptions().size)
    }

    @Test fun removingUnsubscribesButTurningOffUpdatesKeepsInstalledArea() = kotlinx.coroutines.runBlocking<Unit> {
        val store = OfflineDatasetStore(temporary.newFolder())
        store.subscribe("server", "centro", true)
        val files = mapOf("centro" to pack("a".repeat(64), "Centro"))
        store.replaceSubscribed("server", store.subscriptions(), catalog("a".repeat(64), files), files) { }
        val id = store.all().single().directory.name
        store.subscribe("server", "centro", false)
        assertTrue(store.subscriptions().isEmpty())
        assertEquals(id, store.all().single().directory.name)
        store.subscribe("server", "centro", true)
        store.replaceSubscribed("server", store.subscriptions(), catalog("a".repeat(64), files), files) { }
        store.remove(id)
        assertTrue(store.subscriptions().isEmpty())
    }

    @Test fun cancellationOrChangedSubscriptionsPreserveTheOldCatalog() = kotlinx.coroutines.runBlocking<Unit> {
        val store = OfflineDatasetStore(temporary.newFolder())
        store.subscribe("server", "centro", true)
        val expected = store.subscriptions()
        val files = mapOf("centro" to pack("a".repeat(64), "Centro"))
        store.subscribe("server", "centro", false)
        try { store.replaceSubscribed("server", expected, catalog("a".repeat(64), files), files) {}; fail() }
        catch (_: IllegalArgumentException) { }
        assertTrue(store.all().isEmpty())
    }

    @Test fun migratesNationalSubscriptionWithoutDeletingInstalledGraphOrChangingExistingArea() = kotlinx.coroutines.runBlocking<Unit> {
        val root = temporary.newFolder()
        val store = OfflineDatasetStore(root)
        val legacy = pack("a".repeat(64), "Italia")
        val installed = legacy.inputStream().use { store.install(it) {} }
        val catalog = File(root, "catalog.json")
        val legacySubscription = OfflineSubscription("server", "italia", installed.directory.name)
        val regionalGraph = pack("b".repeat(64), "Nord-Est").inputStream().use { store.install(it) {} }
        val regional = OfflineSubscription("server", "nord-est", regionalGraph.directory.name)
        val entries = Json.encodeToString(listOf(legacySubscription, regional))
        catalog.writeText("""{"schemaVersion":1,"datasets":["${installed.directory.name}","${regionalGraph.directory.name}"],"subscriptions":$entries}""")
        assertEquals(setOf(installed, regionalGraph), store.recover().toSet())
        val subscriptions = store.subscriptions()
        assertEquals(offlineAreaLabels.keys, subscriptions.map { it.area }.toSet())
        assertEquals(regional, subscriptions.single { it.area == "nord-est" })
        assertTrue(subscriptions.filter { it.area != "nord-est" }.all { it.datasetId == null })
        assertFalse(catalog.readText().contains("\"area\":\"italia\""))
    }

    @Test fun displayNamesAndMondayWindowAreStableAcrossDst() = kotlinx.coroutines.runBlocking<Unit> {
        assertEquals("Nord-Est", offlineDisplayName("nord-est_22112026.zip"))
        assertEquals("Pacchetto precedente", offlineDisplayName("italia_22112026.zip"))
        assertEquals(Instant.parse("2026-11-23T05:00:00Z"), offlineUpdateWeek(Instant.parse("2026-11-23T05:00:00Z")))
        assertEquals(Instant.parse("2026-11-16T05:00:00Z"), offlineUpdateWeek(Instant.parse("2026-11-23T04:59:59Z")))
        assertEquals(Instant.parse("2026-03-30T04:00:00Z"), offlineUpdateWeek(Instant.parse("2026-03-30T05:00:00Z")))
    }

    @Test fun mobileWarningAppliesToLargeDownloadsAndUpdatesButNeverWifi() = kotlinx.coroutines.runBlocking<Unit> {
        val large = 1024L * 1024 * 1024
        assertTrue(needsOfflineMobileConfirmation(wifi = false, metered = true, bytes = large))
        assertTrue(needsOfflineMobileConfirmation(wifi = false, metered = false, bytes = large, mobile = true))
        assertFalse(needsOfflineMobileConfirmation(wifi = true, metered = false, bytes = large, mobile = true))
        assertFalse(needsOfflineMobileConfirmation(wifi = true, metered = true, bytes = large))
        assertFalse(needsOfflineMobileConfirmation(wifi = true, metered = false, bytes = large))
        assertFalse(needsOfflineMobileConfirmation(wifi = false, metered = true, bytes = 1024))
    }

    @Test fun subscriptionImportReportsProgressForEachArea() = kotlinx.coroutines.runBlocking<Unit> {
        val store = OfflineDatasetStore(temporary.newFolder())
        val files = listOf("nord-est", "nord-ovest").associateWith { pack("a".repeat(64), "same") }
        files.keys.forEach { store.subscribe("server", it, true) }
        val seen = mutableListOf<Pair<String, Int?>>()
        store.replaceSubscribed("server", store.subscriptions(), catalog("a".repeat(64), files), files,
            progress = { area, percent -> seen += area to percent }) { }
        files.keys.forEach { assertTrue(it to 100 in seen) }
    }

    @Test fun explicitCatalogRefreshAlwaysHasAVisibleOutcome() {
        val catalog = catalog("a".repeat(64), emptyMap())
        val time = java.time.LocalTime.of(9, 5)
        val base = "Catalogo aggiornato alle 09:05 · mappe del 22/11/2026."
        assertEquals(base, offlineCatalogMessage(catalog, 0, 0, time))
        assertEquals("$base\nLe tue aree sono aggiornate.", offlineCatalogMessage(catalog, 2, 0, time))
        assertEquals("$base\n1 area da aggiornare.", offlineCatalogMessage(catalog, 2, 1, time))
        assertEquals("$base\n2 aree da aggiornare.", offlineCatalogMessage(catalog, 2, 2, time))
    }
}
