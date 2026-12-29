package org.compass.cng.offline

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.compass.cng.domain.RouteOriginDirection
import org.compass.cng.domain.model.Coordinate
import org.compass.cng.domain.model.RoutePreview
import org.compass.cng.domain.model.routingObjective

/** Serialize access to installed packages and the disposable native worker. */
class OfflineRoutingController(
    private val context: Context,
    private val log: (String) -> Unit = {},
) : OfflineRouter {
    private val native = OfflineNativeClient(context)
    private val store = OfflineDatasetStore(File(context.noBackupFilesDir, "offline-routing"))
    private val assembly = OfflineGraphAssembly(File(context.noBackupFilesDir, "offline-routing-assembly"))
    private val mutex = Mutex()
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val fuelInventories = mutableMapOf<String, OfflineFuelInventory?>()
    /** Decoded on first use, by content hash: thousands of stations that most trips never need. */
    private val liquidInventories = mutableMapOf<String, OfflineFuelInventory>()
    private var installed: List<InstalledOfflineDataset> = emptyList()
    @Volatile private var streetSearchFiles: List<File> = emptyList()
    private val mutableStatus = MutableStateFlow(OfflineRoutingStatus())
    val status = mutableStatus.asStateFlow()
    override val available: Boolean get() = status.value.ready

    init {
        scope.launch { mutex.withLock {
            try {
                installed = store.recover()
                publish()
                log("offline_store_ready installed=${installed.size}")
            } catch (error: Exception) {
                log("offline_store_failed kind=${error.javaClass.simpleName}")
                mutableStatus.value = OfflineRoutingStatus(message = "Pacchetto non valido: importalo nuovamente.")
            }
        } }
    }

    suspend fun importPackages(uris: List<Uri>) = withContext(io) {
        mutex.withLock {
            var added = 0
            var duplicates = 0
            var failed = 0
            var lastError: String? = null
            var cancelled = false
            try {
                for ((index, uri) in uris.withIndex()) {
                    ensureActive()
                    publish("Importazione ${index + 1}/${uris.size}…", busy = true)
                    try {
                        val job = currentCoroutineContext()
                        val input = requireNotNull(context.contentResolver.openInputStream(uri))
                        val dataset = input.use {
                            store.install(it, checkCancelled = { job.ensureActive() }, progress = { percent ->
                                reportImport("pacchetto", index + 1, uris.size, percent)
                            }) { candidate ->
                                calculate(listOf(candidate), candidate.manifest.probePoints(), true, null) { job.ensureActive() }
                            }
                        }
                        if (installed.any { it.directory == dataset.directory }) duplicates++ else added++
                        installed = store.all()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        failed++
                        lastError = error.message?.take(180) ?: "Pacchetto non valido"
                    } catch (_: LinkageError) {
                        failed++
                        lastError = "Motore offline non disponibile su questo dispositivo"
                    }
                }
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            } finally {
                assembly.clear()
                installed = runCatching { store.all() }.getOrDefault(installed)
                publish(listOfNotNull(
                    if (cancelled) "Importazione interrotta" else null,
                    "Importati: $added · già presenti: $duplicates · non riusciti: $failed",
                    lastError,
                ).joinToString("\n"))
            }
        }
    }

    suspend fun subscriptions(): List<OfflineSubscription> = withContext(io) { mutex.withLock { store.subscriptions() } }

    suspend fun subscribe(owner: String, area: String, enabled: Boolean) = withContext(io) {
        mutex.withLock { store.subscribe(owner, area, enabled); publish() }
    }

    suspend fun replaceSubscribed(owner: String, expected: List<OfflineSubscription>, catalog: RemoteOfflineCatalog,
        files: Map<String, File>, stillCurrent: () -> Boolean,
    ) = withContext(io) {
        mutex.withLock {
            val job = currentCoroutineContext()
            publish("Verifica e installazione aree…", busy = true)
            try {
                store.replaceSubscribed(owner, expected, catalog, files, checkCancelled = {
                    job.ensureActive()
                    check(stillCurrent()) { "Connessione al server cambiata: riprova" }
                }, progress = { area, percent ->
                    reportImport(offlineAreaLabels.getValue(area), files.keys.indexOf(area) + 1, files.size, percent)
                }) { candidate ->
                    calculate(listOf(candidate), candidate.manifest.probePoints(), true, null) { job.ensureActive() }
                }
            } finally {
                assembly.clear()
                installed = store.all()
                publish()
            }
        }
    }

    /** Adds or replaces the gasoline and diesel data of an installed area, leaving its graph alone. */
    internal suspend fun installLiquidFuels(datasetId: String, file: File, sha256: String) = withContext(io) {
        mutex.withLock {
            val dataset = requireNotNull(installed.firstOrNull { it.directory.name == datasetId }) { "Area non installata" }
            OfflineLiquidFuels.install(dataset, file, sha256)
            publish()
        }
    }

    suspend fun removePackage(id: String) = withContext(io) {
        mutex.withLock {
            ensureActive()
            publish("Rimozione pacchetto…", busy = true)
            try {
                assembly.clear()
                installed = store.remove(id)
                publish("Pacchetto rimosso")
            } catch (error: CancellationException) {
                publish(); throw error
            } catch (_: Exception) {
                publish("Impossibile rimuovere il pacchetto")
            }
        }
    }

    /**
     * Local street/locality search. It deliberately skips the routing mutex: a long native
     * route must not block typing, and a removed area only stops contributing results.
     */
    suspend fun searchPlaces(query: String, bias: Coordinate?): List<OfflinePlaceMatch> =
        withContext(Dispatchers.IO) {
            OfflineStreetIndex.search(streetSearchFiles, query, bias)
        }

    internal suspend fun inventory(
        fuel: org.compass.cng.domain.fuel.FuelType,
        points: List<Coordinate>,
    ): List<OfflineFuelInventory> = withContext(io) {
        mutex.withLock {
            if (fuel.isGas) return@withLock coveringAreas(points) {
                fuelInventories[it.directory.name]?.takeIf { data -> fuel in data.fuels }
            }
            coveringAreas(points, ::liquidInventory)
        }
    }

    /** Data of the first compatible set whose areas, all with data, contain every point. */
    private fun coveringAreas(
        points: List<Coordinate>, data: (InstalledOfflineDataset) -> OfflineFuelInventory?,
    ): List<OfflineFuelInventory> = installed.mapNotNull { dataset -> data(dataset)?.let { dataset to it } }
        .groupBy { (dataset, _) -> dataset.manifest.graphFamily }.values
        .firstOrNull { group -> points.all { point -> group.any { (dataset, _) -> dataset.manifest.contains(point) } } }
        ?.map { it.second }.orEmpty()

    private fun liquidInventory(dataset: InstalledOfflineDataset): OfflineFuelInventory? {
        val entry = OfflineLiquidFuels.installed(dataset) ?: return null
        return liquidInventories[entry.sha256] ?: runCatching { OfflineLiquidFuels.read(dataset, entry) }
            .onFailure { log("offline_liquid_fuels_unreadable kind=${it.javaClass.simpleName}") }
            .getOrNull()?.also { liquidInventories[entry.sha256] = it }
    }

    override suspend fun route(
        points: List<Coordinate>, allowHighways: Boolean, direction: RouteOriginDirection?,
    ): List<RoutePreview> {
        val start = System.nanoTime()
        log("offline_route_waiting points=${points.size} highways=$allowHighways")
        try {
            val result = withTimeoutOrNull(150_000) {
                withContext(io) {
                    mutex.withLock {
                        log("offline_route_started installed=${installed.size} wait_ms=${elapsed(start)}")
                        val job = currentCoroutineContext()
                        routeWithOfflinePackages(installed, points) { datasets ->
                            calculate(datasets, points, allowHighways, direction) { job.ensureActive() }
                        }
                    }
                }
            } ?: throw OfflineRouteTimeout()
            log("offline_route_completed duration_ms=${elapsed(start)}")
            return result
        } catch (error: CancellationException) {
            log("offline_route_cancelled duration_ms=${elapsed(start)}")
            throw error
        } catch (error: Exception) {
            val cause = (error.cause ?: error).javaClass.simpleName
            Log.w("CompassOfflineRouting", "route_failed kind=$cause")
            log("offline_route_failed kind=$cause duration_ms=${elapsed(start)}")
            throw error
        }
    }

    private suspend fun calculate(
        datasets: List<InstalledOfflineDataset>, points: List<Coordinate>, allowHighways: Boolean,
        direction: RouteOriginDirection?, checkCancelled: () -> Unit,
    ): List<RoutePreview> {
        val start = System.nanoTime()
        log("offline_graph_preparing areas=${datasets.size}")
        val dataset = datasets.first()
        require(points.all { point -> datasets.any { it.manifest.contains(point) } }) { "Percorso fuori dall’area offline scaricata" }
        val config = File(dataset.directory, "runtime.json")
        val template = Json.parseToJsonElement(context.assets.open("offline-valhalla.json").bufferedReader().use { it.readText() }).jsonObject
        val mjolnir = template.getValue("mjolnir").jsonObject.toMutableMap().apply {
            if (dataset.manifest.schemaVersion == 1) {
                require(datasets.size == 1)
                put("tile_extract", JsonPrimitive(File(dataset.directory, "tiles.tar").absolutePath))
                put("tile_dir", JsonPrimitive(File(dataset.directory, "no-loose-tiles").absolutePath))
            } else {
                remove("tile_extract")
                put("tile_dir", JsonPrimitive(assembly.prepare(datasets, checkCancelled).absolutePath))
            }
        }
        config.writeText(JsonObject(template.toMutableMap().apply { put("mjolnir", JsonObject(mjolnir)) }).toString())
        log("offline_graph_ready duration_ms=${elapsed(start)}")
        val objective = routingObjective()
        val response = native.route(config, OfflineRouteCodec.request(points, allowHighways, direction, objective)) {
            log("offline_native_loaded duration_ms=${elapsed(start)}")
        }
        log("offline_native_completed duration_ms=${elapsed(start)}")
        return OfflineRouteCodec.decode(response, points, allowHighways, objective)
    }

    private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000

    /** Progress only: [publish] rereads the installed packages and is too heavy for every update. */
    private fun reportImport(label: String, position: Int, count: Int, percent: Int?) {
        mutableStatus.value = mutableStatus.value.copy(
            message = offlineImportMessage(label, position, count, percent),
            importPercent = percent,
        )
    }

    private fun publish(message: String? = null, busy: Boolean = false) {
        val subscriptions = store.subscriptions()
        val unavailable = runCatching { store.unavailableIds(installed) }.getOrDefault(emptyList())
        fuelInventories.keys.retainAll(installed.map { it.directory.name }.toSet())
        installed.forEach { dataset ->
            if (dataset.directory.name !in fuelInventories) {
                fuelInventories[dataset.directory.name] =
                    runCatching { store.readFuelInventory(dataset) }.getOrNull()
            }
        }
        val liquidFuels = installed.associate { it.directory.name to OfflineLiquidFuels.installed(it) }
        liquidInventories.keys.retainAll(liquidFuels.values.mapNotNull { it?.sha256 }.toSet())
        streetSearchFiles = runCatching { store.streetSearchFiles(installed) }.getOrDefault(emptyList())
        mutableStatus.value = OfflineRoutingStatus(
            streetSearch = streetSearchFiles.isNotEmpty(),
            packages = installed.map {
                val area = subscriptions.firstOrNull { sub -> sub.datasetId == it.directory.name }?.area
                OfflineRoutingPackage(
                    it.directory.name, area?.let(offlineAreaLabels::get) ?: offlineDisplayName(it.manifest.label),
                    it.manifest.sourceDate, it.manifest.bytes,
                    graphSet = it.manifest.graphFamily?.take(8),
                    fuels = fuelInventories[it.directory.name]?.fuels.orEmpty(),
                    area = area,
                    liquidFuels = liquidFuels[it.directory.name],
                )
            } + unavailable.map { OfflineRoutingPackage(it, "Pacchetto non leggibile", "", 0, usable = false) },
            busy = busy,
            message = message,
        )
    }
}

data class OfflineRoutingPackage(
    val id: String, val label: String, val sourceDate: String, val bytes: Long, val usable: Boolean = true,
    val graphSet: String? = null,
    val fuels: Set<org.compass.cng.domain.fuel.FuelType> = emptySet(),
    /** Set only while the area is subscribed. */
    val area: String? = null,
    val liquidFuels: InstalledLiquidFuels? = null,
)

data class OfflineRoutingStatus(
    val packages: List<OfflineRoutingPackage> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    /** Null while busy means that the current step has no measurable progress. */
    val importPercent: Int? = null,
    /** At least one installed area ships the offline street and locality index. */
    val streetSearch: Boolean = false,
) {
    val ready: Boolean get() = packages.any { it.usable }
    val fuels get() = packages.flatMap { it.fuels }.toSet()
    /** Gasoline and diesel can be searched without the server, at least in one area. */
    val hasLiquidFuels: Boolean get() = packages.any { it.usable && it.liquidFuels != null }
}

internal fun offlineImportMessage(label: String, position: Int, count: Int, percent: Int?): String {
    val item = if (count > 1) "$label ($position/$count)" else label
    return if (percent == null) "Verifica $item…" else "Importazione $item · $percent%"
}
