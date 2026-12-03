package jp.personal.alexaalarmskips

import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AlarmRefreshReceiverTest {

    private class FakeReceiverActions(
        private val nextWidgetAlarmMs: Long? = null,
        private val outcomeProvider: (String) -> RefreshOutcome = { RefreshOutcome.Success(null) }
    ) : ReceiverActions {
        val callLog = mutableListOf<String>()
        var ensurePeriodicCount = 0
        var schedulePeriodicAlarmCount = 0
        var enqueueImmediateArgs = mutableListOf<Boolean>()
        var executeCalls = mutableListOf<Triple<String, Boolean, Boolean>>()
        var markFallbackCount = 0
        var updateWidgetsOnlyCount = 0
        var scheduledPostAlarmTimes = mutableListOf<Long>()
        var cancelPostAlarmCount = 0
        var enqueuePostAlarmSyncCount = 0

        override fun ensurePeriodicWork() {
            callLog.add("ensurePeriodicWork")
            ensurePeriodicCount += 1
        }

        override fun schedulePeriodicAlarm() {
            callLog.add("schedulePeriodicAlarm")
            schedulePeriodicAlarmCount += 1
        }

        override fun enqueueImmediateRefresh(forceRefresh: Boolean) {
            callLog.add("enqueueImmediateRefresh:$forceRefresh")
            enqueueImmediateArgs.add(forceRefresh)
        }

        override fun executeRefresh(
            trigger: String,
            forceRefresh: Boolean,
            useShortTimeout: Boolean
        ): RefreshOutcome {
            callLog.add("executeRefresh:$trigger")
            executeCalls.add(Triple(trigger, forceRefresh, useShortTimeout))
            return outcomeProvider(trigger)
        }

        override fun markFallbackWorker() {
            callLog.add("markFallbackWorker")
            markFallbackCount += 1
        }

        override fun updateWidgetsOnly(): Long? {
            callLog.add("updateWidgetsOnly")
            updateWidgetsOnlyCount += 1
            return nextWidgetAlarmMs
        }

        override fun schedulePostAlarmDisplay(alarmTimeMs: Long) {
            callLog.add("schedulePostAlarmDisplay:$alarmTimeMs")
            scheduledPostAlarmTimes.add(alarmTimeMs)
        }

        override fun cancelPostAlarmDisplay() {
            callLog.add("cancelPostAlarmDisplay")
            cancelPostAlarmCount += 1
        }

        override fun enqueuePostAlarmSync() {
            callLog.add("enqueuePostAlarmSync")
            enqueuePostAlarmSyncCount += 1
        }
    }

    private class FakeHistoryStore : RefreshHistoryStore {
        var lastTrigger: String? = null
        var lastAttemptMs: Long = 0L
        var lastResult: String? = null
        var lastError: String? = null
        var authExpired: Boolean = false
        var savedSummaryJson: String? = null
        var savedPayloadJson: String? = null
        var savedUpdatedMs: Long = 0L

        override fun recordAttemptStart(trigger: String, attemptMs: Long) {
            lastTrigger = trigger
            lastAttemptMs = attemptMs
        }

        override fun recordNoCookie(trigger: String, attemptMs: Long) {
            lastTrigger = trigger
            lastAttemptMs = attemptMs
            lastResult = AlarmRefreshExecutor.RESULT_NO_COOKIE
            lastError = ""
        }

        override fun recordSuccess(
            trigger: String,
            attemptMs: Long,
            widgetSummaryJson: String,
            alarmsPayloadJson: String,
            updatedMs: Long
        ) {
            lastTrigger = trigger
            lastAttemptMs = attemptMs
            lastResult = AlarmRefreshExecutor.RESULT_OK
            lastError = ""
            authExpired = false
            savedSummaryJson = widgetSummaryJson
            savedPayloadJson = alarmsPayloadJson
            savedUpdatedMs = updatedMs
        }

        override fun recordAuthExpired(trigger: String, attemptMs: Long) {
            lastTrigger = trigger
            lastAttemptMs = attemptMs
            lastResult = AlarmRefreshExecutor.RESULT_AUTH_EXPIRED
            lastError = ""
            authExpired = true
        }

        override fun recordError(trigger: String, attemptMs: Long, result: String, errorSummary: String) {
            lastTrigger = trigger
            lastAttemptMs = attemptMs
            lastResult = result
            lastError = errorSummary
        }
    }

    @Test
    fun periodicAlarm_reschedulesNextAlarmBeforeExecuteRefreshAndFinishesOnSuccess() {
        val actions = FakeReceiverActions { RefreshOutcome.Success(123_456L) }
        var finished = false

        AlarmRefreshReceiver.handleIntent(
            action = AlarmRefreshScheduler.ACTION_ALARM_PERIODIC_REFRESH,
            forceRefreshExtra = false,
            actions = actions,
            runAsync = { block ->
                try {
                    block()
                } finally {
                    finished = true
                }
            }
        )

        assertTrue(finished)
        assertEquals(1, actions.schedulePeriodicAlarmCount)
        assertEquals(listOf(Triple(AlarmRefreshExecutor.TRIGGER_ALARM_PERIODIC, false, true)), actions.executeCalls)
        assertEquals(listOf("schedulePeriodicAlarm", "executeRefresh:alarm_periodic"), actions.callLog)
        assertEquals(0, actions.markFallbackCount)
        assertTrue(actions.enqueueImmediateArgs.isEmpty())
    }

    @Test
    fun periodicAlarm_fallsBackToWorkManagerAndMarksHistoryOnTransientError() {
        val actions = FakeReceiverActions {
            RefreshOutcome.TransientError("SocketTimeoutException:timeout", RuntimeException("timeout"))
        }
        var finished = false

        AlarmRefreshReceiver.handleIntent(
            action = AlarmRefreshScheduler.ACTION_ALARM_PERIODIC_REFRESH,
            forceRefreshExtra = false,
            actions = actions,
            runAsync = { block ->
                try {
                    block()
                } finally {
                    finished = true
                }
            }
        )

        assertTrue(finished)
        assertEquals(1, actions.schedulePeriodicAlarmCount)
        assertEquals(1, actions.markFallbackCount)
        assertEquals(listOf(false), actions.enqueueImmediateArgs)
        assertEquals(
            listOf(
                "schedulePeriodicAlarm",
                "executeRefresh:alarm_periodic",
                "markFallbackWorker",
                "enqueueImmediateRefresh:false"
            ),
            actions.callLog
        )
    }

    @Test
    fun periodicAlarm_doesNotFallbackToWorkManagerOnAuthExpired() {
        val actions = FakeReceiverActions { RefreshOutcome.AuthExpired("status=401") }
        var finished = false

        AlarmRefreshReceiver.handleIntent(
            action = AlarmRefreshScheduler.ACTION_ALARM_PERIODIC_REFRESH,
            forceRefreshExtra = false,
            actions = actions,
            runAsync = { block ->
                try {
                    block()
                } finally {
                    finished = true
                }
            }
        )

        assertTrue(finished)
        assertEquals(1, actions.schedulePeriodicAlarmCount)
        assertEquals(0, actions.markFallbackCount)
        assertTrue(actions.enqueueImmediateArgs.isEmpty())
    }

    @Test
    fun periodicAlarm_alwaysCallsFinishEvenWhenExecutorThrowsUnexpectedException() {
        val actions = FakeReceiverActions { throw IllegalStateException("Unexpected crash") }
        var finished = false
        var caught: Throwable? = null

        try {
            AlarmRefreshReceiver.handleIntent(
                action = AlarmRefreshScheduler.ACTION_ALARM_PERIODIC_REFRESH,
                forceRefreshExtra = false,
                actions = actions,
                runAsync = { block ->
                    try {
                        block()
                    } finally {
                        finished = true
                    }
                }
            )
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue(caught is IllegalStateException)
        assertTrue(finished)
        assertEquals(1, actions.schedulePeriodicAlarmCount)
    }

    @Test
    fun postAlarmDisplay_updatesWidgetsWithoutResettingPeriodicAlarmAndEnqueuesDelayedSync() {
        val nextWhenMs = 9_999_000L
        val actions = FakeReceiverActions(nextWidgetAlarmMs = nextWhenMs)
        var asyncCalled = false

        AlarmRefreshReceiver.handleIntent(
            action = AlarmRefreshScheduler.ACTION_ALARM_POST_ALARM_DISPLAY,
            forceRefreshExtra = false,
            actions = actions,
            runAsync = {
                asyncCalled = true
                it()
            }
        )

        assertFalse(asyncCalled)
        assertEquals(0, actions.schedulePeriodicAlarmCount)
        assertTrue(actions.executeCalls.isEmpty())
        assertEquals(1, actions.updateWidgetsOnlyCount)
        assertEquals(listOf(nextWhenMs), actions.scheduledPostAlarmTimes)
        assertEquals(0, actions.cancelPostAlarmCount)
        assertEquals(1, actions.enqueuePostAlarmSyncCount)
        assertEquals(
            listOf(
                "updateWidgetsOnly",
                "schedulePostAlarmDisplay:$nextWhenMs",
                "enqueuePostAlarmSync"
            ),
            actions.callLog
        )
    }

    @Test
    fun postAlarmDisplay_cancelsNextPostAlarmWhenNoFutureAlarmInCache() {
        val actions = FakeReceiverActions(nextWidgetAlarmMs = null)

        AlarmRefreshReceiver.handleIntent(
            action = AlarmRefreshScheduler.ACTION_ALARM_POST_ALARM_DISPLAY,
            forceRefreshExtra = false,
            actions = actions,
            runAsync = { it() }
        )

        assertEquals(0, actions.schedulePeriodicAlarmCount)
        assertEquals(1, actions.updateWidgetsOnlyCount)
        assertTrue(actions.scheduledPostAlarmTimes.isEmpty())
        assertEquals(1, actions.cancelPostAlarmCount)
        assertEquals(1, actions.enqueuePostAlarmSyncCount)
    }

    @Test
    fun systemBroadcasts_reRegisterPeriodicWorkAndAlarm() {
        val systemActions = listOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED
        )
        for (systemAction in systemActions) {
            val actions = FakeReceiverActions()
            AlarmRefreshReceiver.handleIntent(
                action = systemAction,
                forceRefreshExtra = false,
                actions = actions,
                runAsync = { it() }
            )
            assertEquals("Expected ensurePeriodicWork for $systemAction", 1, actions.ensurePeriodicCount)
        }
    }

    @Test
    fun executor_recordsSuccessAndSchedulesPostAlarmDisplayWhenFutureAlarmExists() {
        val store = FakeHistoryStore()
        val nowMs = 1_000_000L
        val nextWhenMs = nowMs + 10L * 60L * 1000L
        var widgetUpdates = 0
        var scheduledPostAlarmAt: Long? = null
        var canceledPostAlarm = false

        val summary = JSONObject().apply {
            put("hasAlarm", true)
            put("totalCount", 1)
            put("checkedAt", "04:00:00")
            put("nextAlarm", JSONObject().apply {
                put("whenMs", nextWhenMs)
            })
        }
        val payload = JSONObject().apply {
            put("active", JSONArray())
        }

        val outcome = AlarmRefreshExecutor.executeRefreshInternal(
            trigger = AlarmRefreshExecutor.TRIGGER_ALARM_PERIODIC,
            forceRefresh = false,
            cookieFileProvider = { File("dummy-cookie.json") },
            fetchAndDrain = {
                FetchResult(
                    ok = true,
                    refreshedCookie = false,
                    alarmsPayloadJson = payload,
                    widgetSummaryJson = summary
                )
            },
            historyStore = store,
            updateWidgets = { widgetUpdates += 1 },
            schedulePostAlarmDisplay = { scheduledPostAlarmAt = it },
            cancelPostAlarmDisplay = { canceledPostAlarm = true },
            nowProvider = { nowMs }
        )

        assertEquals(RefreshOutcome.Success(nextWhenMs), outcome)
        assertEquals(AlarmRefreshExecutor.TRIGGER_ALARM_PERIODIC, store.lastTrigger)
        assertEquals(AlarmRefreshExecutor.RESULT_OK, store.lastResult)
        assertEquals("", store.lastError)
        assertFalse(store.authExpired)
        assertEquals(1, widgetUpdates)
        assertEquals(nextWhenMs, scheduledPostAlarmAt)
        assertFalse(canceledPostAlarm)
    }

    @Test
    fun executor_recordsAuthExpiredAndUpdatesWidgetsWithoutRetry() {
        val store = FakeHistoryStore()
        var widgetUpdates = 0

        val outcome = AlarmRefreshExecutor.executeRefreshInternal(
            trigger = AlarmRefreshExecutor.TRIGGER_ALARM_PERIODIC,
            forceRefresh = false,
            cookieFileProvider = { File("dummy-cookie.json") },
            fetchAndDrain = { throw AlexaAuthException("Unauthorized", 401) },
            historyStore = store,
            updateWidgets = { widgetUpdates += 1 },
            schedulePostAlarmDisplay = {},
            cancelPostAlarmDisplay = {},
            nowProvider = { 5_000L }
        )

        assertTrue(outcome is RefreshOutcome.AuthExpired)
        assertEquals(AlarmRefreshExecutor.RESULT_AUTH_EXPIRED, store.lastResult)
        assertTrue(store.authExpired)
        assertEquals(1, widgetUpdates)
    }

    @Test
    fun executor_recordsNoCookieWhenCookieMissing() {
        val store = FakeHistoryStore()

        val outcome = AlarmRefreshExecutor.executeRefreshInternal(
            trigger = AlarmRefreshExecutor.TRIGGER_WORKER,
            forceRefresh = false,
            cookieFileProvider = { null },
            fetchAndDrain = { error("Should not be called") },
            historyStore = store,
            updateWidgets = {},
            schedulePostAlarmDisplay = {},
            cancelPostAlarmDisplay = {},
            nowProvider = { 5_000L }
        )

        assertEquals(RefreshOutcome.NoCookie, outcome)
        assertEquals(AlarmRefreshExecutor.RESULT_NO_COOKIE, store.lastResult)
        assertNull(store.savedSummaryJson)
    }

    @Test
    fun executor_masksSensitiveTokensInTransientErrorSummary() {
        val store = FakeHistoryStore()
        val ex = RuntimeException("Failed with Bearer secret-jwt-token and refreshToken=Atzr|abc123")

        val outcome = AlarmRefreshExecutor.executeRefreshInternal(
            trigger = AlarmRefreshExecutor.TRIGGER_ALARM_PERIODIC,
            forceRefresh = false,
            cookieFileProvider = { File("dummy-cookie.json") },
            fetchAndDrain = { throw ex },
            historyStore = store,
            updateWidgets = {},
            schedulePostAlarmDisplay = {},
            cancelPostAlarmDisplay = {},
            nowProvider = { 5_000L }
        )

        assertTrue(outcome is RefreshOutcome.TransientError)
        assertEquals(AlarmRefreshExecutor.RESULT_ERROR, store.lastResult)
        val recorded = store.lastError.orEmpty()
        assertFalse(recorded.contains("secret-jwt-token"))
        assertFalse(recorded.contains("Atzr|abc123"))
        assertTrue(recorded.contains("[REDACTED]"))
    }
}
