package org.compass.cng.offline

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackendAvailabilityMonitorTest {
    @Test fun reconnectProbesImmediatelyAndObsoleteResultsCannotRestoreAvailability() = runTest {
        val link = MutableStateFlow<String?>(null)
        val availability = BackendAvailability()
        var probes = 0
        backgroundScope.launch {
            monitorBackend(link, availability) {
                if (++probes == 1) delay(4_000)
                true
            }
        }
        runCurrent()
        assertFalse(availability.available.value)
        link.value = "wifi"
        runCurrent()
        assertEquals(1, probes)
        link.value = null
        runCurrent()
        advanceTimeBy(4_000)
        assertFalse(availability.available.value)
        link.value = "mobile"
        runCurrent()
        assertEquals(2, probes)
        assertTrue(availability.available.value)
    }

    @Test fun aServerFailureOnTheSameNetworkWakesTheMonitor() = runTest {
        val availability = BackendAvailability()
        var probes = 0
        backgroundScope.launch { monitorBackend(MutableStateFlow<String?>("lan"), availability) { ++probes != 2 } }
        runCurrent()
        assertTrue(availability.available.value)
        availability.serverResponded(false)
        runCurrent()
        assertEquals(2, probes)
        assertFalse(availability.available.value)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(3, probes)
        assertTrue(availability.available.value)
    }
}
