package org.compass.cng.offline

import androidx.test.platform.app.InstrumentationRegistry
import com.valhalla.valhalla.Valhalla
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.compass.cng.domain.model.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineNativeInitializationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun packagedConfigInitializesNativeActor() {
        withPrivateDirectory { directory ->
            Valhalla(writeConfig(directory, directory).absolutePath).use { }
        }
    }

    @Test fun routesAcrossTwoInstalledRegionsInTheAndroidSandbox() = runBlocking {
        withPrivateDirectory { directory ->
            // Two tiles built with Valhalla 3.9.0 from a synthetic 21-node residential road,
            // running east along latitude 45.42 from longitude 11.20 to 11.30.
            val start = Coordinate(45.42, 11.21)
            val end = Coordinate(45.42, 11.29)
            val west = region(directory, "804", 11.20, 11.25, 11.21, 11.24)
            val east = region(directory, "805", 11.25, 11.30, 11.26, 11.29)
            val assembly = OfflineGraphAssembly(File(directory, "assembly"))
            val points = listOf(start, end)
            val route = routeWithOfflinePackages(listOf(west, east), points) { datasets ->
                val tiles = assembly.prepare(datasets)
                Valhalla(writeConfig(directory, tiles).absolutePath).use {
                    val response = it.routeRaw(OfflineRouteCodec.request(points, true, null))
                    OfflineRouteCodec.decode(response, points, true)
                }
            }.single()
            assertEquals(OFFLINE_PROVIDER, route.provider)
            assertTrue(route.distanceMeters in 6_000.0..7_000.0)
            assertTrue(route.geometry.any { it.longitude < 11.25 })
            assertTrue(route.geometry.any { it.longitude > 11.25 })
            assembly.clear()
            assertTrue(File(west.directory, "tiles/2/000/779/804.gph").isFile)
            assertTrue(File(east.directory, "tiles/2/000/779/805.gph").isFile)
        }
    }

    private fun region(
        directory: File, id: String, west: Double, east: Double, probeStart: Double, probeEnd: Double,
    ): InstalledOfflineDataset {
        val region = File(directory, id)
        val path = "2/000/779/$id.gph"
        val bytes = instrumentation.context.assets.open("offline-combined/$id.gph").use { it.readBytes() }
        val tileFile = File(region, "tiles/$path")
        check(tileFile.parentFile!!.mkdirs())
        tileFile.writeBytes(bytes)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val tiles = listOf(OfflineTile(path, bytes.size.toLong(), hash))
        val manifest = OfflineManifest(
            2, "3.9.0", "Test $id", "2026-12-15", offlineInventoryDigest(tiles), bytes.size.toLong(),
            45.40, west, 45.44, east, listOf(listOf(45.42, probeStart), listOf(45.42, probeEnd)),
            "© OpenStreetMap contributors — ODbL 1.0", "a".repeat(64), tiles,
        )
        manifest.validate()
        return InstalledOfflineDataset(region, manifest)
    }

    private fun writeConfig(directory: File, tiles: File): File {
        val template = context.assets.open("offline-valhalla.json").bufferedReader().use {
            Json.parseToJsonElement(it.readText()).jsonObject
        }
        val graph = template.getValue("mjolnir").jsonObject.toMutableMap().apply {
            put("tile_dir", JsonPrimitive(tiles.absolutePath))
            remove("tile_extract")
        }
        return File(directory, "config.json").apply {
            writeText(JsonObject(template.toMutableMap().apply { put("mjolnir", JsonObject(graph)) }).toString())
        }
    }

    private inline fun withPrivateDirectory(block: (File) -> Unit) {
        val directory = File(context.noBackupFilesDir, "native-config-test-${UUID.randomUUID()}")
        check(directory.mkdir())
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}
