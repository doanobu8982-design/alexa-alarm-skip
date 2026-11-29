package jp.personal.alexaalarmskips

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.Worker
import androidx.work.WorkerParameters

class AlarmRefreshWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    override fun getForegroundInfo(): ForegroundInfo {
        ensureNotificationChannel(applicationContext)
        val iconRes = applicationContext.applicationInfo.icon.takeIf { it != 0 }
            ?: android.R.drawable.ic_popup_sync
        val notification = NotificationCompat.Builder(applicationContext, SYNC_CHANNEL_ID)
            .setContentTitle("Alexa アラーム同期中")
            .setSmallIcon(iconRes)
            .setOngoing(true)
            .setSilent(true)
            .build()
        return ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (manager.getNotificationChannel(SYNC_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            SYNC_CHANNEL_ID,
            "アラーム同期",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    override fun doWork(): Result {
        val forceRefresh = inputData.getBoolean(KEY_FORCE_REFRESH, false)
        val mockUrl = inputData.getString(KEY_MOCK_URL)
        val outcome = AlarmRefreshExecutor.executeRefresh(
            context = applicationContext,
            trigger = AlarmRefreshExecutor.TRIGGER_WORKER,
            forceRefresh = forceRefresh,
            useShortTimeout = false,
            mockUrl = mockUrl
        )
        return when (outcome) {
            is RefreshOutcome.TransientError -> Result.retry()
            is RefreshOutcome.Success,
            is RefreshOutcome.NoCookie,
            is RefreshOutcome.AuthExpired -> Result.success()
        }
    }

    companion object {
        const val KEY_FORCE_REFRESH = "forceRefresh"
        const val KEY_MOCK_URL = "mockUrl"
        private const val SYNC_CHANNEL_ID = "alarm_sync_channel"
        private const val FOREGROUND_NOTIFICATION_ID = 1001

        fun drainPendingMutations(
            prefs: SharedPreferences,
            client: AlexaDirectClient,
            mockUrl: String? = null,
            nowProvider: () -> Long = { System.currentTimeMillis() },
            onDeferredInFlight: (() -> Unit)? = null
        ): Int {
            return AlarmRefreshExecutor.drainPendingMutations(
                prefs = prefs,
                client = client,
                mockUrl = mockUrl,
                nowProvider = nowProvider,
                onDeferredInFlight = onDeferredInFlight
            )
        }
    }
}
