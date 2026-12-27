package com.pravesh.btcgoldoi

import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class OiSyncWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val WORK_NAME = "oi_sync_watchdog_15m"
        private const val STALE_THRESHOLD_MS = 20 * 60 * 1000L

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val req = PeriodicWorkRequestBuilder<OiSyncWatchdogWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }

    override suspend fun doWork(): Result {
        val db = OiDatabase.get(applicationContext)
        val lastMs = db.getLastSnapshotEpochMs()
        val now = System.currentTimeMillis()

        // Only acts when the alarm chain has clearly stopped (screen-off gap is 15 min)
        if (lastMs == 0L || (now - lastMs) > STALE_THRESHOLD_MS) {
            SyncScheduler.schedule(applicationContext)
            SyncEngine.runCycle(applicationContext)
            try {
                applicationContext.startForegroundService(Intent(applicationContext, OiSyncService::class.java))
            } catch (_: Exception) {}
        }
        return Result.success()
    }
}
