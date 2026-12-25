package org.compass.cng.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import org.compass.cng.CompassApplication
import org.compass.cng.MainActivity
import org.compass.cng.R

/**
 * Keeps a user-requested area download and import running without the activity.
 *
 * Android 14+ runs it as a user-initiated data transfer job, which the system resumes after process
 * death or a reboot. Older versions lack that API and use this same class as a foreground service.
 */
class OfflineTransferService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var task: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val container get() = (application as CompassApplication).container

    override fun onStartJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val owner = params.extras.getString(EXTRA_OWNER) ?: return false
        val approved = params.extras.getLong(EXTRA_APPROVED_BYTES)
        createChannel()
        val show = { notification: Notification ->
            setNotification(params, NOTIFICATION_ID, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        }
        show(progressNotification(null, null))
        task = scope.launch {
            val result = showingProgress(show) { container.offlineAssets.transfer(owner, approved) }
            jobFinished(params, result == OfflineTransferResult.RETRY)
            announce(result)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        Log.i(LOG_TAG, "transfer_stopped reason=${params.stopReason}")
        return params.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP &&
            params.stopReason != JobParameters.STOP_REASON_USER
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            getSystemService(JobScheduler::class.java).cancel(JOB_ID)
            task?.cancel()
            stopForegroundTransfer()
            return START_NOT_STICKY
        }
        val owner = intent?.getStringExtra(EXTRA_OWNER)
        createChannel()
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, progressNotification(null, null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (error: IllegalStateException) {
            // Android 12+ may refuse a background restart; the automatic check resumes the download.
            Log.w(LOG_TAG, "transfer_foreground_refused kind=${error.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (owner == null) {
            stopForegroundTransfer()
            return START_NOT_STICKY
        }
        val approved = intent.getLongExtra(EXTRA_APPROVED_BYTES, 0)
        val previous = task
        task = scope.launch {
            previous?.cancelAndJoin()
            holdWakeLock()
            val manager = getSystemService(NotificationManager::class.java)
            val result = showingProgress({ manager.notify(NOTIFICATION_ID, it) }) {
                var outcome = container.offlineAssets.transfer(owner, approved)
                var wait = Duration.ofSeconds(30)
                repeat(FOREGROUND_RETRIES) {
                    if (outcome != OfflineTransferResult.RETRY) return@repeat
                    delay(wait.toMillis())
                    wait = wait.multipliedBy(2)
                    outcome = container.offlineAssets.transfer(owner, approved)
                }
                outcome
            }
            stopForegroundTransfer()
            announce(result)
        }
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun stopForegroundTransfer() {
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** JobScheduler holds its own wake lock; a foreground service must keep the CPU awake itself. */
    private fun holdWakeLock() {
        if (wakeLock != null) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "compass:offline-transfer")
            .apply { acquire(Duration.ofHours(6).toMillis()) }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    private suspend fun showingProgress(
        show: (Notification) -> Unit, block: suspend () -> OfflineTransferResult,
    ): OfflineTransferResult = coroutineScope {
        val updates = launch {
            combine(container.offlineAssets.status, container.offlineRouting.status) { remote, local ->
                if (local.busy) local.message to local.importPercent else remote.message to remote.downloadPercent
            }.distinctUntilChanged().conflate().collect { (message, percent) ->
                show(progressNotification(message, percent))
                delay(1000)
            }
        }
        try { block() } finally { updates.cancel() }
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Download aree offline", NotificationManager.IMPORTANCE_LOW))
    }

    private fun baseNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_compass)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))

    private fun progressNotification(message: String?, percent: Int?): Notification {
        val cancel = PendingIntent.getService(this, 2,
            Intent(this, OfflineTransferService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return baseNotification()
            .setContentTitle("Aree offline")
            .setContentText(message ?: "Preparazione del download…")
            .setProgress(100, percent ?: 0, percent == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Interrompi", cancel)
            .build()
    }

    private fun announce(result: OfflineTransferResult) {
        if (result == OfflineTransferResult.RETRY) return
        val done = result == OfflineTransferResult.DONE
        getSystemService(NotificationManager::class.java).notify(RESULT_NOTIFICATION_ID, baseNotification()
            .setContentTitle(if (done) "Aree offline aggiornate" else "Download delle aree non riuscito")
            .setContentText(if (done) "Pronte per la navigazione offline" else container.offlineAssets.status.value.message)
            .setAutoCancel(true)
            .build())
    }

    companion object {
        const val JOB_ID = 42064
        private const val NOTIFICATION_ID = 42064
        private const val RESULT_NOTIFICATION_ID = 42065
        private const val CHANNEL_ID = "offline-transfers"
        private const val ACTION_CANCEL = "org.compass.cng.offline.CANCEL_TRANSFER"
        private const val EXTRA_OWNER = "owner"
        private const val EXTRA_APPROVED_BYTES = "approvedBytes"
        private const val FOREGROUND_RETRIES = 5
        private const val LOG_TAG = "CompassOfflineTransfer"

        /** False when the system refuses, for example because the app is no longer visible. */
        fun start(context: Context, owner: String, approvedBytes: Long, network: OfflineTransferNetwork): Boolean {
            context.getSystemService(NotificationManager::class.java).cancel(RESULT_NOTIFICATION_ID)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return try {
                ContextCompat.startForegroundService(context, Intent(context, OfflineTransferService::class.java)
                    .putExtra(EXTRA_OWNER, owner).putExtra(EXTRA_APPROVED_BYTES, approvedBytes))
                true
            } catch (error: IllegalStateException) {
                Log.w(LOG_TAG, "transfer_start_refused kind=${error.javaClass.simpleName}")
                false
            }
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            when (network) {
                OfflineTransferNetwork.ANY -> Unit
                OfflineTransferNetwork.WIFI -> request.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                OfflineTransferNetwork.UNMETERED -> request.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, OfflineTransferService::class.java))
                .setUserInitiated(true)
                .setPersisted(true)
                .setRequiredNetwork(request.build())
                .setExtras(PersistableBundle().apply {
                    putString(EXTRA_OWNER, owner)
                    putLong(EXTRA_APPROVED_BYTES, approvedBytes)
                })
                .build()
            val accepted = context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS
            Log.i(LOG_TAG, "transfer_scheduled accepted=$accepted network=$network")
            return accepted
        }
    }
}
