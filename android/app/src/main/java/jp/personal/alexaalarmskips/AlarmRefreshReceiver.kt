package jp.personal.alexaalarmskips

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal interface ReceiverActions {
    fun ensurePeriodicWork()
    fun schedulePeriodicAlarm()
    fun enqueueImmediateRefresh(forceRefresh: Boolean)
    fun executeRefresh(trigger: String, forceRefresh: Boolean, useShortTimeout: Boolean): RefreshOutcome
    fun markFallbackWorker()
    fun updateWidgetsOnly(): Long?
    fun schedulePostAlarmDisplay(alarmTimeMs: Long)
    fun cancelPostAlarmDisplay()
    fun enqueuePostAlarmSync()
}

class AlarmRefreshReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val forceRefreshExtra = intent.getBooleanExtra(EXTRA_FORCE_REFRESH, false)

        val actions = object : ReceiverActions {
            override fun ensurePeriodicWork() {
                AlarmRefreshScheduler.ensurePeriodicWork(appContext)
            }

            override fun schedulePeriodicAlarm() {
                AlarmRefreshScheduler.schedulePeriodicAlarm(appContext)
            }

            override fun enqueueImmediateRefresh(forceRefresh: Boolean) {
                AlarmRefreshScheduler.enqueueImmediateRefresh(appContext, forceRefresh)
            }

            override fun executeRefresh(
                trigger: String,
                forceRefresh: Boolean,
                useShortTimeout: Boolean
            ): RefreshOutcome {
                return AlarmRefreshExecutor.executeRefresh(
                    context = appContext,
                    trigger = trigger,
                    forceRefresh = forceRefresh,
                    useShortTimeout = useShortTimeout
                )
            }

            override fun markFallbackWorker() {
                AlarmRefreshExecutor.markFallbackWorker(appContext)
            }

            override fun updateWidgetsOnly(): Long? {
                return AlarmWidgetProvider.updateAllWidgetsAndResolveNextWhenMs(appContext)
            }

            override fun schedulePostAlarmDisplay(alarmTimeMs: Long) {
                AlarmRefreshScheduler.schedulePostAlarmDisplay(appContext, alarmTimeMs)
            }

            override fun cancelPostAlarmDisplay() {
                AlarmRefreshScheduler.cancelPostAlarmDisplay(appContext)
            }

            override fun enqueuePostAlarmSync() {
                AlarmRefreshScheduler.enqueuePostAlarmSync(appContext)
            }
        }

        handleIntent(
            action = action,
            forceRefreshExtra = forceRefreshExtra,
            actions = actions,
            runAsync = { block ->
                val pendingResult = goAsync()
                try {
                    refreshExecutor.execute {
                        try {
                            block()
                        } catch (t: Throwable) {
                            Log.w(TAG, "Unexpected error during async refresh", t)
                        } finally {
                            pendingResult.finish()
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to submit async refresh task", t)
                    pendingResult.finish()
                }
            }
        )
    }

    companion object {
        const val ACTION_DEBUG_REFRESH = "jp.personal.alexaalarmskips.ACTION_DEBUG_REFRESH"
        const val EXTRA_FORCE_REFRESH = "forceRefresh"
        private const val TAG = "AlarmRefreshReceiver"

        private val refreshExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AlarmRefreshReceiverWorker").apply {
                isDaemon = true
            }
        }

        internal fun handleIntent(
            action: String?,
            forceRefreshExtra: Boolean,
            actions: ReceiverActions,
            runAsync: (block: () -> Unit) -> Unit
        ) {
            if (action.isNullOrBlank()) return
            when (action) {
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED -> {
                    safeLogInfo(TAG, "Received $action; ensuring periodic refresh work and alarm")
                    actions.ensurePeriodicWork()
                }
                AlarmRefreshScheduler.ACTION_ALARM_PERIODIC_REFRESH -> {
                    actions.schedulePeriodicAlarm()
                    runAsync {
                        executeDirectRefresh(AlarmRefreshExecutor.TRIGGER_ALARM_PERIODIC, actions)
                    }
                }
                AlarmRefreshScheduler.ACTION_ALARM_POST_ALARM_DISPLAY -> {
                    val nextWhenMs = actions.updateWidgetsOnly()
                    if (nextWhenMs != null) {
                        actions.schedulePostAlarmDisplay(nextWhenMs)
                    } else {
                        actions.cancelPostAlarmDisplay()
                    }
                    actions.enqueuePostAlarmSync()
                }
                ACTION_DEBUG_REFRESH -> {
                    safeLogInfo(TAG, "Received ACTION_DEBUG_REFRESH (forceRefresh=$forceRefreshExtra)")
                    actions.ensurePeriodicWork()
                    actions.enqueueImmediateRefresh(forceRefreshExtra)
                }
            }
        }

        internal fun executeDirectRefresh(trigger: String, actions: ReceiverActions): RefreshOutcome {
            val outcome = actions.executeRefresh(
                trigger = trigger,
                forceRefresh = false,
                useShortTimeout = true
            )
            if (outcome is RefreshOutcome.TransientError) {
                actions.markFallbackWorker()
                actions.enqueueImmediateRefresh(false)
            }
            return outcome
        }
    }
}
