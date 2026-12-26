package com.gonura.motocamcasco.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class AutoSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = CloudSyncPreferences(applicationContext)
        val cfg = prefs.loadConfig()
        if (!cfg.hasServerConfigured || !cfg.autoSyncOnWifi) {
            return Result.success()
        }
        val res = CloudSyncManager.syncVideoLibrary(applicationContext, forceManual = false)
        return if (res.ok || runAttemptCount >= 3) Result.success() else Result.retry()
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "motocamcasco_periodic_wifi_sync"
        private const val ONETIME_WORK_NAME = "motocamcasco_pending_wifi_sync"

        fun schedulePeriodic(context: Context) {
            val cfg = CloudSyncPreferences(context).loadConfig()
            val wm = WorkManager.getInstance(context.applicationContext)
            if (!cfg.hasServerConfigured || !cfg.autoSyncOnWifi) {
                wm.cancelUniqueWork(PERIODIC_WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (cfg.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<AutoSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .build()

            wm.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun enqueueAfterRecording(context: Context) {
            val cfg = CloudSyncPreferences(context).loadConfig()
            if (!cfg.hasServerConfigured || !cfg.autoSyncOnWifi) return

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (cfg.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(ONETIME_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
