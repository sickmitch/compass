package org.compass.cng.offline

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Test

class OfflineValhallaConfigTest {
    @Test fun tileCacheDoesNotEvictDuringASingleSearch() {
        val config = Json.parseToJsonElement(File("src/main/assets/offline-valhalla.json").readText()).jsonObject
        val mjolnir = config.getValue("mjolnir").jsonObject
        // Regional tiles reach 34 MB: a hard 64 MB LRU limit evicts and rereads them mid-search,
        // turning a 12 km route into ~30 s on device. The soft limit trims between requests.
        assertFalse(mjolnir.getValue("lru_mem_cache_hard_control").jsonPrimitive.boolean)
    }
}
