package org.compass.cng.offline

/** Applied to new downloads and updates alike; Wi-Fi never prompts, even if metered. */
fun needsOfflineMobileConfirmation(wifi: Boolean, metered: Boolean, bytes: Long, mobile: Boolean = false): Boolean =
    !wifi && (mobile || metered) && bytes >= 100L * 1024 * 1024

/** Gasoline and diesel are compared separately: they can be missing beside a current ZIP. */
internal fun missingLiquidFuels(
    item: RemoteOfflinePackage, subscriptions: List<OfflineSubscription>, installed: List<OfflineRoutingPackage>,
): RemoteLiquidFuels? {
    val datasets = subscriptions.filter { it.area == item.area }.map { it.datasetId }
    return item.liquidFuels?.takeUnless { wanted ->
        installed.any { it.id in datasets && it.liquidFuels?.sha256 == wanted.sha256 }
    }
}

data class OfflineMobileConfirmation(val owner: String, val bytes: Long, val newArea: String? = null)

enum class OfflineTransferNetwork { ANY, WIFI, UNMETERED }

/**
 * Networks on which a transfer may run unattended. A large one without mobile approval waits for a
 * suitable network instead of moving to mobile data.
 */
fun offlineTransferNetwork(wifi: Boolean, bytes: Long, approvedBytes: Long): OfflineTransferNetwork = when {
    approvedBytes >= bytes || !needsOfflineMobileConfirmation(wifi = false, metered = true, bytes) -> OfflineTransferNetwork.ANY
    wifi -> OfflineTransferNetwork.WIFI
    else -> OfflineTransferNetwork.UNMETERED
}

/** RETRY: a transient condition, such as a lost connection; partial data is kept. */
enum class OfflineTransferResult { DONE, RETRY, FAILED }

/** The transfer moved to a mobile network that the user has not approved. */
internal class OfflineTransferPaused(message: String) : IllegalStateException(message)

internal fun offlineTransferFailure(error: Throwable): OfflineTransferResult =
    if (error is java.io.IOException || error is OfflineTransferPaused) OfflineTransferResult.RETRY
    else OfflineTransferResult.FAILED
