package org.compass.cng.diagnostics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AppSessionLogsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun aNewProcessRetainsThePreviousSession() = runTest {
        val root = folder.newFolder()
        val before = AppSessionLogs(root, "1.0", backgroundScope)
        before.record("route_started")
        runCurrent()
        val previous = before.sessions().single()

        val after = AppSessionLogs(root, "1.1", backgroundScope)
        after.record("route_completed")
        runCurrent()
        val sessions = after.sessions()
        assertEquals(2, sessions.size)
        assertTrue(sessions.first().current)
        assertFalse(sessions.last().current)
        assertTrue(after.text(previous.id)!!.contains("route_started"))
        assertTrue(after.text(sessions.first().id)!!.contains("route_completed"))
    }
}
