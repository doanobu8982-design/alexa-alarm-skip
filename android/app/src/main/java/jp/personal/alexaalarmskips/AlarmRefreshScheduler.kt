package jp.personal.alexaalarmskips

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

object AlarmRefreshScheduler {
    private const val TAG = "AlarmRefreshScheduler"
    internal const val PERIODIC_WORK_NAME = "alexa_alarm_periodic_refresh"
    private const val IMMEDIATE_WORK_NAME = "alexa_alarm_immediate_refresh"
    private const val LEGACY_PRE_TRIGGER_WORK_NAME = "alexa_alarm_pre_trigger"
    internal const val POST_ALARM_SYNC_WORK_NAME = "alexa_alarm_post_sync"
    internal const val UNIQUE_DEFERRED_FALLBACK_WORK_NAME = "alexa_alarm_deferred_fallback"
    internal const val DEFERRED_FALLBACK_DELAY_SECONDS = 5L
    internal const val POST_ALARM_SYNC_DELAY_SECONDS = 60L

    const val ACTION_ALARM_PERIODIC_REFRESH = "jp.personal.alexaalarmskips.ACTION_ALARM_PERIODIC_REFRESH"
    const val ACTION_ALARM_POST_ALARM_DISPLAY = "jp.personal.alexaalarmskips.ACTION_ALARM_POST_ALARM_DISPLAY"
    private const val LEGACY_ACTION_ALARM_PRE_ALARM_REFRESH = "jp.personal.alexaalarmskips.ACTION_ALARM_PRE_ALARM_REFRESH"
    const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L
    const val POST_ALARM_DISPLAY_DELAY_MS = 5_000L
    const val MIN_POST_ALARM_DELAY_MS = 5_000L
    const val MIN_ALARM_DELAY_MS = 10_000L
    const val REQUEST_CODE_PERIODIC_ALARM = 1001
    private const val LEGACY_REQUEST_CODE_PRE_ALARM = 1002
    const val REQUEST_CODE_POST_ALARM_DISPLAY = 1003

    private fun networkConstraints(): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
    }

    internal fun buildPeriodicWorkRequest(): PeriodicWorkRequest {
        return PeriodicWorkRequestBuilder<AlarmRefreshWorker>(15, TimeUnit.MINUTES)
            .setConstraints(networkConstraints())
            .build()
    }

    internal fun ensurePeriodicWorkInternal(
        enqueuePeriodic: (String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest) -> Unit,
        scheduleAlarm: () -> Unit
    ) {
        val request = buildPeriodicWorkRequest()
        enqueuePeriodic(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        scheduleAlarm()
    }

    fun ensurePeriodicWork(context: Context) {
        val appContext = context.applicationContext
        cancelLegacyPreAlarm(appContext)
        val workManager = WorkManager.getInstance(appContext)
        ensurePeriodicWorkInternal(
            enqueuePeriodic = { name, policy, request ->
                workManager.enqueueUniquePeriodicWork(name, policy, request)
            },
            scheduleAlarm = {
                schedulePeriodicAlarm(appContext)
            }
        )
    }

    internal fun computeAlarmDelayMs(delayMs: Long): Long {
        return delayMs.coerceAtLeast(MIN_ALARM_DELAY_MS)
    }

    internal fun computePostAlarmDisplayDelayMs(
        alarmTimeMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        return (alarmTimeMs + POST_ALARM_DISPLAY_DELAY_MS - nowMs).coerceAtLeast(MIN_POST_ALARM_DELAY_MS)
    }

    internal fun scheduleExactOrFallbackInternal(
        canScheduleExact: Boolean,
        setExact: () -> Unit,
        setInexact: () -> Unit
    ) {
        if (canScheduleExact) {
            try {
                setExact()
                return
            } catch (secEx: SecurityException) {
                safeLogWarn(TAG, "Exact alarm rejected by SecurityException; falling back to inexact", secEx)
            }
        }
        setInexact()
    }

    private fun scheduleExactOrFallback(
        alarmManager: AlarmManager,
        triggerAtElapsedMs: Long,
        pendingIntent: PendingIntent
    ) {
        val canScheduleExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            alarmManager.canScheduleExactAlarms()
        scheduleExactOrFallbackInternal(
            canScheduleExact = canScheduleExact,
            setExact = {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsedMs,
                    pendingIntent
                )
            },
            setInexact = {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsedMs,
                    pendingIntent
                )
            }
        )
    }

    private fun buildAlarmPendingIntent(
        context: Context,
        requestCode: Int,
        action: String,
        flags: Int
    ): PendingIntent? {
        val intent = Intent(context, AlarmRefreshReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    fun schedulePeriodicAlarm(context: Context, delayMs: Long = PERIODIC_INTERVAL_MS) {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val effectiveDelayMs = computeAlarmDelayMs(delayMs)
        val triggerAtElapsedMs = SystemClock.elapsedRealtime() + effectiveDelayMs
        val pendingIntent = buildAlarmPendingIntent(
            context = appContext,
            requestCode = REQUEST_CODE_PERIODIC_ALARM,
            action = ACTION_ALARM_PERIODIC_REFRESH,
            flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        scheduleExactOrFallback(alarmManager, triggerAtElapsedMs, pendingIntent)
    }

    fun buildImmediateRefreshRequest(forceTokenRefresh: Boolean = false): OneTimeWorkRequest {
        return OneTimeWorkRequestBuilder<AlarmRefreshWorker>()
            .setConstraints(networkConstraints())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(
                BackoffPolicy.LINEAR,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .setInputData(workDataOf(AlarmRefreshWorker.KEY_FORCE_REFRESH to forceTokenRefresh))
            .build()
    }

    fun enqueueImmediateRefresh(context: Context, forceTokenRefresh: Boolean = false) {
        val request = buildImmediateRefreshRequest(forceTokenRefresh)

        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun schedulePostAlarmDisplay(context: Context, alarmTimeMs: Long) {
        val appContext = context.applicationContext
        cancelLegacyPreAlarm(appContext)
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val delayMs = computePostAlarmDisplayDelayMs(alarmTimeMs)
        val triggerAtElapsedMs = SystemClock.elapsedRealtime() + delayMs
        val pendingIntent = buildAlarmPendingIntent(
            context = appContext,
            requestCode = REQUEST_CODE_POST_ALARM_DISPLAY,
            action = ACTION_ALARM_POST_ALARM_DISPLAY,
            flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        scheduleExactOrFallback(alarmManager, triggerAtElapsedMs, pendingIntent)
    }

    fun cancelPostAlarmDisplay(context: Context) {
        val appContext = context.applicationContext
        cancelAlarm(appContext, REQUEST_CODE_POST_ALARM_DISPLAY, ACTION_ALARM_POST_ALARM_DISPLAY)
        cancelLegacyPreAlarm(appContext)
    }

    internal fun buildPostAlarmSyncWorkRequest(
        delaySeconds: Long = POST_ALARM_SYNC_DELAY_SECONDS
    ): OneTimeWorkRequest {
        return OneTimeWorkRequestBuilder<AlarmRefreshWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setConstraints(networkConstraints())
            .setBackoffCriteria(
                BackoffPolicy.LINEAR,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()
    }

    fun enqueuePostAlarmSync(
        context: Context,
        delaySeconds: Long = POST_ALARM_SYNC_DELAY_SECONDS
    ) {
        val request = buildPostAlarmSyncWorkRequest(delaySeconds)
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            POST_ALARM_SYNC_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun cancelPostAlarmSync(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(POST_ALARM_SYNC_WORK_NAME)
    }

    private fun cancelLegacyPreAlarm(context: Context) {
        cancelAlarm(context, LEGACY_REQUEST_CODE_PRE_ALARM, LEGACY_ACTION_ALARM_PRE_ALARM_REFRESH)
        try {
            WorkManager.getInstance(context).cancelUniqueWork(LEGACY_PRE_TRIGGER_WORK_NAME)
        } catch (_: Exception) {
            // Ignore when WorkManager is not initialized in unit tests
        }
    }

    fun cancelAllAlarms(context: Context) {
        val appContext = context.applicationContext
        cancelAlarm(appContext, REQUEST_CODE_PERIODIC_ALARM, ACTION_ALARM_PERIODIC_REFRESH)
        cancelPostAlarmDisplay(appContext)
        cancelPostAlarmSync(appContext)
    }

    private fun cancelAlarm(context: Context, requestCode: Int, action: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val existing = buildAlarmPendingIntent(
            context = context,
            requestCode = requestCode,
            action = action,
            flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        alarmManager.cancel(existing)
        existing.cancel()
    }

    internal fun buildDeferredFallbackWorkRequest(
        delaySeconds: Long = DEFERRED_FALLBACK_DELAY_SECONDS
    ): OneTimeWorkRequest {
        return OneTimeWorkRequestBuilder<AlarmRefreshWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setConstraints(networkConstraints())
            .setBackoffCriteria(
                BackoffPolicy.LINEAR,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()
    }

    fun enqueueDeferredFallbackRefresh(
        context: Context,
        delaySeconds: Long = DEFERRED_FALLBACK_DELAY_SECONDS
    ) {
        val request = buildDeferredFallbackWorkRequest(delaySeconds)
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            UNIQUE_DEFERRED_FALLBACK_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun cancelDeferredFallbackRefresh(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(UNIQUE_DEFERRED_FALLBACK_WORK_NAME)
    }
}
