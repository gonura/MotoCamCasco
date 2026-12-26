package com.gonura.motocamcasco.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.gonura.motocamcasco.R
import java.util.concurrent.TimeUnit

class AutoSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val forceManual = inputData.getBoolean(KEY_FORCE_MANUAL, false)
        val prefs = CloudSyncPreferences(applicationContext)
        val cfg = prefs.loadConfig()
        if (!cfg.hasServerConfigured || (!forceManual && !cfg.autoSyncOnWifi)) {
            return Result.success()
        }

        try {
            setForeground(buildForegroundInfo("Conectando con tu PC...", 0, indeterminate = true))
        } catch (_: Exception) {
        }

        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        var lastNotifPct = -1
        var lastNotifFile = ""

        val res = CloudSyncManager.syncVideoLibrary(
            context = applicationContext,
            forceManual = forceManual
        ) { state ->
            if (state.isSyncing && (state.filePercent != lastNotifPct || state.currentFile != lastNotifFile)) {
                lastNotifPct = state.filePercent
                lastNotifFile = state.currentFile
                try {
                    nm?.notify(
                        SYNC_NOTIF_ID,
                        buildNotification(
                            text = state.statusLine.ifBlank { "Respaldando videos..." },
                            percent = state.filePercent,
                            indeterminate = state.totalPending == 0
                        )
                    )
                } catch (_: SecurityException) {
                }
            }
        }
        return if (res.ok || runAttemptCount >= 3) Result.success() else Result.retry()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        buildForegroundInfo("Respaldando videos en tu PC...", 0, indeterminate = true)

    private fun buildForegroundInfo(text: String, percent: Int, indeterminate: Boolean): ForegroundInfo {
        val notif = buildNotification(text, percent, indeterminate)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(SYNC_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(SYNC_NOTIF_ID, notif)
        }
    }

    private fun buildNotification(text: String, percent: Int, indeterminate: Boolean) = run {
        ensureChannel()
        NotificationCompat.Builder(applicationContext, SYNC_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_upload)
            .setContentTitle("MotoCam Casco · Respaldo Wi-Fi")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    SYNC_CHANNEL_ID,
                    "Progreso de respaldo de videos",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "motocamcasco_periodic_wifi_sync"
        private const val ONETIME_WORK_NAME = "motocamcasco_pending_wifi_sync"
        private const val KEY_FORCE_MANUAL = "force_manual"
        private const val SYNC_CHANNEL_ID = "motocamcasco_sync_progress"
        private const val SYNC_NOTIF_ID = 7025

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
            enqueueImmediate(context, forceManual = false)
        }

        fun enqueueImmediate(context: Context, forceManual: Boolean) {
            val cfg = CloudSyncPreferences(context).loadConfig()
            if (!cfg.hasServerConfigured || (!forceManual && !cfg.autoSyncOnWifi)) return

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (cfg.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setInputData(workDataOf(KEY_FORCE_MANUAL to forceManual))
                .setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    ONETIME_WORK_NAME,
                    if (forceManual) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.KEEP,
                    request
                )
        }
    }
}
