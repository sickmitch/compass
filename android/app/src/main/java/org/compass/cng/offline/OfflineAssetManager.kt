package org.compass.cng.offline

import android.util.Log
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.time.Instant
import java.time.LocalTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.compass.cng.domain.server.ServerConnection

data class OfflineDownloadStatus(val catalog: RemoteOfflineCatalog = RemoteOfflineCatalog(),
    val subscribed: Set<String> = emptySet(), val busy: Boolean = false, val message: String? = null,
    val confirmation: OfflineMobileConfirmation? = null, val downloadPercent: Int? = null)

class OfflineAssetManager(private val context: Context, private val routing: OfflineRoutingController,
    private val connection: () -> ServerConnection, private val client: OfflineAssetClient,
    private val log: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableStatus = MutableStateFlow(OfflineDownloadStatus())
    val status = mutableStatus.asStateFlow()
    private var displayedOwner: String? = null
    private val preferences = context.getSharedPreferences("offline-download-schedule", Context.MODE_PRIVATE)

    fun checkOnStartup() {
        // The transfer itself belongs to a job, so closing the app does not discard it.
        scope.launch { automaticUpdate(refreshUnsubscribed = true) {
            OfflineUpdateJobService.schedule(context, this@OfflineAssetManager, immediate = true, replace = true)
        } }
    }

    fun refresh() { scope.launch { guarded { refreshLocked(connection()) } } }

    /** Explicit refresh: unlike the silent one on screen entry, success is reported too. */
    fun refreshCatalog() { scope.launch { guarded {
        val server = connection()
        val catalog = refreshLocked(server)
        val subscriptions = routing.subscriptions().filter { it.owner == offlineOwner(server) }
        val pending = catalog.packages.count { item ->
            subscriptions.any { it.area == item.area } && missingBytes(item, subscriptions) > 0
        }
        mutableStatus.value = mutableStatus.value.copy(
            message = offlineCatalogMessage(catalog, subscriptions.size, pending, LocalTime.now()))
    } } }

    private fun isInstalled(item: RemoteOfflinePackage, subscriptions: List<OfflineSubscription>) = subscriptions.any { sub ->
        sub.area == item.area && sub.sha256 == item.sha256 &&
            routing.status.value.packages.any { it.id == sub.datasetId && it.usable }
    }

    private fun missingBytes(item: RemoteOfflinePackage, subscriptions: List<OfflineSubscription>): Long =
        (if (isInstalled(item, subscriptions)) 0 else item.bytes) +
            (missingLiquidFuels(item, subscriptions, routing.status.value.packages)?.bytes ?: 0)

    fun subscribe(area: String, enabled: Boolean) {
        if (enabled) manualUpdate(area) else scope.launch { guarded {
            routing.subscribe(offlineOwner(connection()), area, false)
            refreshLocked(connection())
        } }
    }
    fun updateNow() = manualUpdate(null)
    fun dismissMobileConfirmation() { mutableStatus.value = mutableStatus.value.copy(confirmation = null) }
    fun confirmMobileDownload() {
        val approval = mutableStatus.value.confirmation ?: return
        dismissMobileConfirmation()
        manualUpdate(approval.newArea, approval)
    }
    private fun mobileConfirmationRequired(bytes: Long): Boolean {
        val network = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = network.getNetworkCapabilities(network.activeNetwork)
        val wifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val mobile = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        return needsOfflineMobileConfirmation(wifi, network.isActiveNetworkMetered, bytes, mobile)
    }
    private fun manualUpdate(newArea: String?, approval: OfflineMobileConfirmation? = null) {
        scope.launch { guarded {
            val server = connection()
            val owner = offlineOwner(server)
            val catalog = refreshLocked(server)
            val subscriptions = routing.subscriptions().filter { it.owner == owner }
            val selected = subscriptions.map { it.area }.toSet() + listOfNotNull(newArea)
            val bytes = catalog.packages.filter { it.area in selected }.sumOf { missingBytes(it, subscriptions) }
            val approved = approval?.takeIf { it.owner == owner && it.bytes >= bytes }
            if (mobileConfirmationRequired(bytes) && approved == null) {
                mutableStatus.value = mutableStatus.value.copy(confirmation = OfflineMobileConfirmation(owner, bytes, newArea))
                return@guarded
            }
            if (newArea != null) routing.subscribe(owner, newArea, true)
            mutableStatus.value = mutableStatus.value.copy(
                subscribed = routing.subscriptions().filter { it.owner == owner }.map { it.area }.toSet())
            val approvedBytes = approved?.bytes ?: 0
            if (bytes > 0 && OfflineTransferService.start(context, owner, approvedBytes,
                    offlineTransferNetwork(onWifi(), bytes, approvedBytes))) {
                mutableStatus.value = mutableStatus.value.copy(message = "Download in avvio…")
            } else syncLocked(server, catalog, approved)
        } }
    }

    private fun onWifi(): Boolean {
        val network = context.getSystemService(ConnectivityManager::class.java)
        return network.getNetworkCapabilities(network.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** Body of [OfflineTransferService]. Restartable: verified and partial files are reused. */
    suspend fun transfer(owner: String, approvedBytes: Long): OfflineTransferResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            mutableStatus.value = mutableStatus.value.copy(busy = true, message = null, confirmation = null)
            log("offline_transfer_started")
            val result = try {
                val server = connection()
                check(offlineOwner(server) == owner) { "Server cambiato: riprova" }
                val approval = OfflineMobileConfirmation(owner, approvedBytes).takeIf { approvedBytes > 0 }
                syncLocked(server, refreshLocked(server), approval)
                OfflineTransferResult.DONE
            } catch (error: Throwable) {
                // Cancelling a blocked read can surface as an IOException.
                if (!isActive || error is CancellationException) {
                    mutableStatus.value = mutableStatus.value.copy(
                        message = "Download interrotto. Le parti già scaricate sono conservate.")
                    log("offline_transfer_stopped")
                    throw error as? CancellationException ?: CancellationException("transfer stopped", error)
                }
                if (error is Error && error !is LinkageError) throw error
                val reason = if (error is LinkageError) "Motore offline non disponibile"
                    else error.message?.take(180) ?: "Aggiornamento non riuscito"
                offlineTransferFailure(error).also {
                    log("offline_transfer_failed kind=${error.javaClass.simpleName} result=$it")
                    mutableStatus.value = mutableStatus.value.copy(message =
                        if (it == OfflineTransferResult.RETRY) "$reason\nNuovo tentativo automatico." else reason)
                }
            } finally {
                mutableStatus.value = mutableStatus.value.copy(busy = false, downloadPercent = null)
            }
            if (result == OfflineTransferResult.DONE) log("offline_transfer_completed")
            result
        }
    }
    fun clearSubscriptionForRemovedPackage() { refresh() }

    private suspend fun guarded(block: suspend () -> Unit) = mutex.withLock {
        mutableStatus.value = mutableStatus.value.copy(busy = true, message = null)
        try { block() }
        catch (error: CancellationException) { throw error }
        catch (_: LinkageError) { mutableStatus.value = mutableStatus.value.copy(message = "Motore offline non disponibile") }
        catch (error: Exception) { mutableStatus.value = mutableStatus.value.copy(message = error.message?.take(180) ?: "Aggiornamento non riuscito") }
        finally { mutableStatus.value = mutableStatus.value.copy(busy = false, downloadPercent = null) }
    }

    private suspend fun refreshLocked(server: ServerConnection): RemoteOfflineCatalog {
        val owner = offlineOwner(server)
        if (displayedOwner != owner) {
            mutableStatus.value = OfflineDownloadStatus(busy = true)
            displayedOwner = owner
        }
        mutableStatus.value = mutableStatus.value.copy(subscribed = routing.subscriptions().filter { it.owner == owner }.map { it.area }.toSet())
        log("offline_catalog_started")
        val catalog = try {
            client.catalog()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log("offline_catalog_failed kind=${(error.cause ?: error).javaClass.simpleName}")
            throw error
        }
        log("offline_catalog_completed areas=${catalog.packages.size}")
        check(offlineOwner(connection()) == owner) { "Server cambiato: ricarica il catalogo" }
        mutableStatus.value = mutableStatus.value.copy(catalog = catalog)
        return catalog
    }

    private suspend fun syncLocked(server: ServerConnection, catalog: RemoteOfflineCatalog, approval: OfflineMobileConfirmation? = null, automatic: Boolean = false): Boolean {
        val owner = offlineOwner(server)
        val subscriptions = routing.subscriptions().filter { it.owner == owner }
        if (subscriptions.isEmpty()) return true
        check(catalog.packages.isNotEmpty()) { "Pacchetti offline non ancora pubblicati" }
        val created = Instant.parse(catalog.created_at)
        val mostRecent = preferences.getString("$owner-asset-generation", null)?.let(Instant::parse)
        check(mostRecent == null || created >= mostRecent) { "Catalogo precedente alla versione installata" }
        val directory = File(context.noBackupFilesDir, "offline-downloads/$owner").apply { mkdirs() }
        val wanted = subscriptions.map { sub -> catalog.packages.single { it.area == sub.area } }
        val transferBytes = wanted.sumOf { missingBytes(it, subscriptions) }
        fun checkTransfer() {
            check(offlineOwner(connection()) == owner) { "Server cambiato: riprova" }
            if (automatic) {
                val network = context.getSystemService(ConnectivityManager::class.java)
                check(!network.isActiveNetworkMetered && !mobileConfirmationRequired(Long.MAX_VALUE)) { "In attesa di rete Wi-Fi o non mobile" }
            } else if (mobileConfirmationRequired(transferBytes) && (approval?.owner != owner || approval.bytes < transferBytes)) {
                mutableStatus.value = mutableStatus.value.copy(confirmation = OfflineMobileConfirmation(owner, transferBytes))
                throw OfflineTransferPaused("Download in pausa: conferma l’uso dei dati mobili")
            }
        }
        val filenames = wanted.flatMap { listOfNotNull(it.sha256 + ".zip.part",
            it.liquidFuels?.let { fuels -> fuels.sha256 + OfflineAssetClient.LIQUID_FUELS_PART }) }.toSet()
        directory.listFiles()?.filter { it.name !in filenames }?.forEach { it.delete() }
        val files = linkedMapOf<String, File>()
        for (item in wanted) {
            if (isInstalled(item, subscriptions)) continue
            check(offlineOwner(connection()) == owner) { "Server cambiato: riprova" }
            val label = offlineAreaLabels.getValue(item.area)
            mutableStatus.value = mutableStatus.value.copy(message = "Download $label…", downloadPercent = null)
            files[item.area] = client.download(item, requireNotNull(catalog.base_url), directory, checkTransfer = ::checkTransfer) { bytes, total ->
                val percent = (bytes * 100 / total).toInt()
                mutableStatus.value = mutableStatus.value.copy(message = "$label · $percent%", downloadPercent = percent)
            }
        }
        if (files.isNotEmpty()) {
            mutableStatus.value = mutableStatus.value.copy(message = "Verifica e importazione delle aree…", downloadPercent = null)
            try {
                routing.replaceSubscribed(owner, subscriptions, catalog, files) { offlineOwner(connection()) == owner }
            } catch (error: java.io.IOException) {
                // Not a network problem: retrying unattended would import the same files again.
                throw IllegalStateException(error.message ?: "Importazione non riuscita", error)
            }
        }
        preferences.edit().putString("$owner-asset-generation", created.toString()).apply()
        syncLiquidFuels(owner, wanted, requireNotNull(catalog.base_url), directory, ::checkTransfer)
        directory.listFiles()?.forEach { it.delete() }
        mutableStatus.value = mutableStatus.value.copy(message = "Aree sottoscritte aggiornate")
        // A delayed Sunday build is retried; an old publication never marks this week's check done.
        val week = offlineUpdateWeek(Instant.now())
        val sunday = week.atZone(java.time.ZoneId.of("Europe/Rome")).minusDays(1).withHour(1).toInstant()
        return created >= sunday
    }

    /** Runs after the areas are committed, so a failure here never costs the user the maps. */
    private suspend fun syncLiquidFuels(owner: String, wanted: List<RemoteOfflinePackage>, baseUrl: String,
        directory: File, checkTransfer: () -> Unit) {
        val subscriptions = routing.subscriptions().filter { it.owner == owner }
        for (item in wanted) {
            val remote = missingLiquidFuels(item, subscriptions, routing.status.value.packages) ?: continue
            val dataset = subscriptions.firstOrNull { it.area == item.area }?.datasetId ?: continue
            val label = offlineAreaLabels.getValue(item.area)
            mutableStatus.value = mutableStatus.value.copy(message = "Benzina e gasolio · $label…", downloadPercent = null)
            val file = try {
                client.downloadLiquidFuels(remote, baseUrl, directory, checkTransfer)
            } catch (error: java.io.IOException) {
                throw java.io.IOException("Mappe aggiornate, benzina e gasolio no: ${error.message ?: "download interrotto"}", error)
            }
            try {
                routing.installLiquidFuels(dataset, file, remote.sha256)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw IllegalStateException("Mappe aggiornate, dati di benzina e gasolio non utilizzabili", error)
            }
        }
    }

    fun nextAutomaticCheck(now: Instant = Instant.now()): Instant {
        val owner = offlineOwner(connection())
        val week = offlineUpdateWeek(now)
        return if (preferences.getString(owner, null) == week.toString())
            week.atZone(java.time.ZoneId.of("Europe/Rome")).plusWeeks(1).toInstant() else now
    }

    /** With [deferTransfer], a needed transfer is handed over instead of running in the caller. */
    suspend fun automaticUpdate(refreshUnsubscribed: Boolean = false, deferTransfer: (() -> Unit)? = null): Boolean = withContext(Dispatchers.IO) { mutex.withLock {
        Log.i("CompassOfflineAssets", "automatic_check_started")
        val server = connection()
        mutableStatus.value = mutableStatus.value.copy(busy = true, message = null)
        try {
            val subscribed = routing.subscriptions().any { it.owner == offlineOwner(server) }
            val catalog = if (subscribed || refreshUnsubscribed) refreshLocked(server) else RemoteOfflineCatalog()
            val subscriptions = routing.subscriptions().filter { it.owner == offlineOwner(server) }
            if (deferTransfer != null && catalog.packages.any { item ->
                subscriptions.any { it.area == item.area } && missingBytes(item, subscriptions) > 0
            }) {
                deferTransfer()
                false
            } else if (!subscribed || syncLocked(server, catalog, automatic = true)) {
                check(preferences.edit().putString(offlineOwner(server), offlineUpdateWeek(Instant.now()).toString()).commit())
                Log.i("CompassOfflineAssets", "automatic_check_completed")
                true
            } else false
        } catch (error: CancellationException) { throw error }
        catch (_: LinkageError) { false }
        catch (error: Exception) {
            Log.w("CompassOfflineAssets", "automatic_check_failed kind=${error.javaClass.simpleName}")
            mutableStatus.value = mutableStatus.value.copy(message = "Aggiornamento automatico rinviato; aree precedenti conservate")
            false
        }
        finally { mutableStatus.value = mutableStatus.value.copy(busy = false, downloadPercent = null) }
    } }
}
