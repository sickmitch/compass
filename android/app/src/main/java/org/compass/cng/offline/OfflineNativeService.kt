package org.compass.cng.offline

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import com.valhalla.valhalla.Valhalla
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val OFFLINE_PROCESS_SUFFIX = ":offline_router"
internal const val OFFLINE_TIMEOUT_MESSAGE = "Il calcolo offline ha superato il tempo limite. Riprova."
private const val START = 1
private const val CANCEL = 2
private const val LOADED = 3
private const val COMPLETED = 4
private const val FAILED = 5
private const val MAX_RESULT_BYTES = 16 * 1024 * 1024
private const val NATIVE_TIMEOUT_MS = 120_000L

internal class OfflineRouteTimeout : IOException(OFFLINE_TIMEOUT_MESSAGE)

/** The JNI API is synchronous. Only this private process is stopped if native code stalls. */
class OfflineNativeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var activeOutput: String? = null
    private val watchdog = Runnable { stopWorkerIfActive() }
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.sendingUid != Process.myUid()) return@Handler false
        when (message.what) {
            START -> startRoute(message)
            CANCEL -> if (activeOutput == message.data.getString("output")) stopWorkerIfActive()
            else -> return@Handler false
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun startRoute(message: Message) {
        val reply = message.replyTo ?: return
        val data = message.data
        val config = data.getString("config") ?: return
        val request = data.getString("request") ?: return
        val output = data.getString("output") ?: return
        if (activeOutput != null) {
            send(reply, FAILED, "busy")
            return
        }
        activeOutput = output
        main.postDelayed(watchdog, NATIVE_TIMEOUT_MS + 2_000)
        executor.execute {
            val failure = try {
                Valhalla(config).use { engine ->
                    send(reply, LOADED)
                    val result = engine.routeRaw(request).toByteArray()
                    check(result.size <= MAX_RESULT_BYTES)
                    Files.newOutputStream(File(output).toPath(), StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE).use { it.write(result) }
                }
                null
            } catch (error: Exception) {
                error.javaClass.simpleName
            } catch (error: LinkageError) {
                error.javaClass.simpleName
            }
            main.post {
                activeOutput = null
                main.removeCallbacks(watchdog)
                if (failure == null) send(reply, COMPLETED) else send(reply, FAILED, failure)
            }
        }
    }

    private fun stopWorkerIfActive() {
        if (activeOutput != null) Process.killProcess(Process.myPid())
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopWorkerIfActive()
        return false
    }

    override fun onDestroy() {
        main.removeCallbacks(watchdog)
        executor.shutdown()
        super.onDestroy()
    }

    private fun send(reply: Messenger, code: Int, reason: String? = null) {
        try {
            reply.send(Message.obtain(null, code).apply { data = Bundle().apply { putString("reason", reason) } })
        } catch (_: RemoteException) {
            // The caller has already unbound or exited.
        }
    }
}

internal class OfflineNativeClient(
    private val context: Context,
    private val timeoutMs: Long = NATIVE_TIMEOUT_MS,
) {
    suspend fun route(config: File, request: String, onLoaded: () -> Unit = {}): String {
        val output = File.createTempFile("offline-route-", ".tmp", context.cacheDir)
        try {
            withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.Main.immediate) { runBound(config, request, output, onLoaded) }
            } ?: throw OfflineRouteTimeout()
            return output.readText()
        } finally {
            output.delete()
        }
    }

    private suspend fun runBound(config: File, request: String, output: File, onLoaded: () -> Unit) {
        val result = CompletableDeferred<Unit>()
        var remote: Messenger? = null
        var finished = false
        val disconnected = CompletableDeferred<Unit>()
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                LOADED -> if (!result.isCompleted) onLoaded()
                COMPLETED -> { finished = true; result.complete(Unit) }
                FAILED -> {
                    finished = true
                    result.completeExceptionally(IOException("Motore offline: ${message.data.getString("reason")}"))
                }
                else -> return@Handler false
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (result.isCompleted) return
                val messenger = Messenger(binder)
                remote = messenger
                try {
                    messenger.send(Message.obtain(null, START).apply {
                        replyTo = reply
                        data = Bundle().apply {
                            putString("config", config.absolutePath)
                            putString("request", request)
                            putString("output", output.absolutePath)
                        }
                    })
                } catch (error: RemoteException) {
                    result.completeExceptionally(error)
                }
            }

            override fun onServiceDisconnected(name: ComponentName) = disconnected()
            override fun onBindingDied(name: ComponentName) = disconnected()
            override fun onNullBinding(name: ComponentName) = disconnected()

            private fun disconnected() {
                disconnected.complete(Unit)
                result.completeExceptionally(IOException("Motore offline disconnesso"))
            }
        }
        val bound = context.bindService(Intent(context, OfflineNativeService::class.java), connection,
            Context.BIND_AUTO_CREATE)
        try {
            check(bound) { "Motore offline non disponibile" }
            result.await()
        } finally {
            result.cancel()
            try {
                if (!finished) {
                    remote?.let { worker ->
                        try {
                            worker.send(Message.obtain(null, CANCEL).apply {
                                data = Bundle().apply { putString("output", output.absolutePath) }
                            })
                            // Give the old worker a chance to exit before another request binds.
                            withContext(NonCancellable) {
                                withTimeoutOrNull(1_000) { disconnected.await() }
                            }
                        } catch (_: RemoteException) {
                            // There is no longer a worker to cancel.
                        }
                    }
                }
            } finally {
                context.unbindService(connection)
            }
        }
    }
}
