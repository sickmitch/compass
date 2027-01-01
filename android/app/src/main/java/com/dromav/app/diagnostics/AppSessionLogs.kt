package com.dromav.app.diagnostics

import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Accepts app-defined diagnostic events. It does not collect Logcat or request contents. */
internal class AppSessionLogs(
    private val directory: File,
    version: String,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val started = Instant.now()
    private val session = File(directory, "$started-${UUID.randomUUID()}.log")
    private val pending = Channel<String>(128)
    private val lock = Any()

    init {
        record("session_started version=$version")
        scope.launch {
            for (event in pending) {
                try {
                    synchronized(lock) {
                        directory.mkdirs()
                        if (!session.exists()) files().drop(MAX_SESSIONS - 1).forEach { it.delete() }
                        val line = "$event\n"
                        if (session.length() + line.toByteArray().size > MAX_SESSION_BYTES) {
                            val tail = session.readText().takeLast(MAX_SESSION_BYTES / 4).substringAfter('\n', "")
                            session.writeText("$started session_truncated\n$tail")
                        }
                        session.appendText(line)
                    }
                } catch (_: IOException) {
                    // A diagnostics write must never block routing or prevent app startup.
                }
            }
        }
    }

    /**
     * Callers use fixed labels, counters, durations and exception classes only. The one exception is the
     * error text of Google for a place card, which the caller strips of keys, links and identifiers.
     */
    fun record(event: String) {
        pending.trySend("${Instant.now()} ${event.take(256).replace('\n', ' ').replace('\r', ' ')}")
    }

    suspend fun sessions(): List<DiagnosticSession> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            files().map { file ->
                DiagnosticSession(file.name, file.name.substringBefore('Z') + "Z", file == session)
            }
        }
    }

    suspend fun text(id: String): String? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            files().firstOrNull { it.name == id }?.let { file ->
                try { file.readText() } catch (_: IOException) { null }
            }
        }
    }

    private fun files() = directory.listFiles { file -> file.isFile && file.name.endsWith(".log") }
        .orEmpty().sortedByDescending { it.name }

    private companion object {
        const val MAX_SESSIONS = 8
        const val MAX_SESSION_BYTES = 48 * 1024
    }
}

internal data class DiagnosticSession(val id: String, val startedAt: String, val current: Boolean)
