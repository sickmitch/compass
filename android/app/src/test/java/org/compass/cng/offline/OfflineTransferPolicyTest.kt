package org.compass.cng.offline

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineTransferPolicyTest {
    private val large = 500L * 1024 * 1024

    @Test fun largeUnapprovedTransferNeverMovesToMobileData() {
        assertEquals(OfflineTransferNetwork.WIFI, offlineTransferNetwork(wifi = true, large, 0))
        assertEquals(OfflineTransferNetwork.UNMETERED, offlineTransferNetwork(wifi = false, large, 0))
        assertEquals(OfflineTransferNetwork.WIFI, offlineTransferNetwork(wifi = true, large, large - 1))
    }

    @Test fun approvedOrSmallTransferRunsOnAnyNetwork() {
        assertEquals(OfflineTransferNetwork.ANY, offlineTransferNetwork(wifi = false, large, large))
        assertEquals(OfflineTransferNetwork.ANY, offlineTransferNetwork(wifi = true, 1024, 0))
    }

    @Test fun onlyTransientFailuresAreRetriedUnattended() {
        assertEquals(OfflineTransferResult.RETRY, offlineTransferFailure(IOException("offline")))
        assertEquals(OfflineTransferResult.RETRY, offlineTransferFailure(OfflineTransferPaused("mobile")))
        assertEquals(OfflineTransferResult.FAILED, offlineTransferFailure(IllegalStateException("Spazio insufficiente")))
        assertEquals(OfflineTransferResult.FAILED, offlineTransferFailure(UnsatisfiedLinkError()))
    }
}
