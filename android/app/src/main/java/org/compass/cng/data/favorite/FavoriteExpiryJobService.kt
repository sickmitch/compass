package org.compass.cng.data.favorite

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import org.compass.cng.CompassApplication

/** Daily deletion of expired Google coordinates, also when the app is not opened for weeks. */
class FavoriteExpiryJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        (application as CompassApplication).container.deleteExpiredProviderCoordinates()
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        private const val JOB_ID = 42064
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, FavoriteExpiryJobService::class.java))
                    .setPeriodic(DAY_MILLIS)
                    .setPersisted(true)
                    .build(),
            )
        }
    }
}
