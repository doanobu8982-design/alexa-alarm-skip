package jp.personal.alexaalarmskips

import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmRefreshSchedulerTest {

    @Test
    fun buildImmediateRefreshRequest_setsExpeditedAndMinLinearBackoff() {
        val request = AlarmRefreshScheduler.buildImmediateRefreshRequest(forceTokenRefresh = true)
        val workSpec = request.workSpec

        assertTrue(workSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, workSpec.outOfQuotaPolicy)
        assertEquals(BackoffPolicy.LINEAR, workSpec.backoffPolicy)
        assertEquals(WorkRequest.MIN_BACKOFF_MILLIS, workSpec.backoffDelayDuration)
        assertEquals(NetworkType.CONNECTED, workSpec.constraints.requiredNetworkType)
        assertTrue(workSpec.input.getBoolean(AlarmRefreshWorker.KEY_FORCE_REFRESH, false))
    }

    @Test
    fun buildImmediateRefreshRequest_defaultsForceRefreshToFalse() {
        val request = AlarmRefreshScheduler.buildImmediateRefreshRequest()
        assertFalse(request.workSpec.input.getBoolean(AlarmRefreshWorker.KEY_FORCE_REFRESH, true))
    }

    @Test
    fun buildDeferredFallbackWorkRequest_setsDelayNonExpeditedAndConstraints() {
        val request = AlarmRefreshScheduler.buildDeferredFallbackWorkRequest(delaySeconds = 5L)
        val workSpec = request.workSpec

        assertFalse(workSpec.expedited)
        assertEquals(5_000L, workSpec.initialDelay)
        assertEquals(BackoffPolicy.LINEAR, workSpec.backoffPolicy)
        assertEquals(WorkRequest.MIN_BACKOFF_MILLIS, workSpec.backoffDelayDuration)
        assertEquals(NetworkType.CONNECTED, workSpec.constraints.requiredNetworkType)
    }

    @Test
    fun webMutationInFlight_respectsTtlAndClear() {
        AlarmWidgetPlugin.resetInFlightForTest()
        try {
            val opId = "skip_123_1"
            assertFalse(AlarmWidgetPlugin.isWebMutationInFlight(opId, nowMs = 1_000L))

            AlarmWidgetPlugin.markWebMutationInFlight(opId, nowMs = 1_000L)
            assertTrue(AlarmWidgetPlugin.isWebMutationInFlight(opId, nowMs = 5_000L))
            assertTrue(
                AlarmWidgetPlugin.isWebMutationInFlight(
                    opId,
                    nowMs = 1_000L + AlarmWidgetPlugin.IN_FLIGHT_TTL_MS - 1L
                )
            )
            // TTL 経過後は自動失効して false を返す
            assertFalse(
                AlarmWidgetPlugin.isWebMutationInFlight(
                    opId,
                    nowMs = 1_000L + AlarmWidgetPlugin.IN_FLIGHT_TTL_MS
                )
            )

            AlarmWidgetPlugin.markWebMutationInFlight(opId, nowMs = 20_000L)
            assertTrue(AlarmWidgetPlugin.isWebMutationInFlight(opId, nowMs = 20_500L))
            AlarmWidgetPlugin.clearWebMutationInFlight(opId)
            assertFalse(AlarmWidgetPlugin.isWebMutationInFlight(opId, nowMs = 20_500L))
        } finally {
            AlarmWidgetPlugin.resetInFlightForTest()
        }
    }

    @Test
    fun ensurePeriodicWorkInternal_usesUpdatePolicyAndSchedulesPeriodicAlarm() {
        var capturedName: String? = null
        var capturedPolicy: ExistingPeriodicWorkPolicy? = null
        var capturedRequest: PeriodicWorkRequest? = null
        var alarmScheduledCount = 0

        AlarmRefreshScheduler.ensurePeriodicWorkInternal(
            enqueuePeriodic = { name, policy, request ->
                capturedName = name
                capturedPolicy = policy
                capturedRequest = request
            },
            scheduleAlarm = {
                alarmScheduledCount += 1
            }
        )

        assertEquals(AlarmRefreshScheduler.PERIODIC_WORK_NAME, capturedName)
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, capturedPolicy)
        assertEquals(NetworkType.CONNECTED, capturedRequest?.workSpec?.constraints?.requiredNetworkType)
        assertEquals(AlarmRefreshScheduler.PERIODIC_INTERVAL_MS, capturedRequest?.workSpec?.intervalDuration)
        assertEquals(1, alarmScheduledCount)
    }

    @Test
    fun scheduleExactOrFallbackInternal_usesExactWhenAllowed() {
        var exactCount = 0
        var inexactCount = 0

        AlarmRefreshScheduler.scheduleExactOrFallbackInternal(
            canScheduleExact = true,
            setExact = { exactCount += 1 },
            setInexact = { inexactCount += 1 }
        )

        assertEquals(1, exactCount)
        assertEquals(0, inexactCount)
    }

    @Test
    fun scheduleExactOrFallbackInternal_fallsBackToInexactWhenNotAllowed() {
        var exactCount = 0
        var inexactCount = 0

        AlarmRefreshScheduler.scheduleExactOrFallbackInternal(
            canScheduleExact = false,
            setExact = { exactCount += 1 },
            setInexact = { inexactCount += 1 }
        )

        assertEquals(0, exactCount)
        assertEquals(1, inexactCount)
    }

    @Test
    fun scheduleExactOrFallbackInternal_fallsBackToInexactOnSecurityException() {
        var exactCount = 0
        var inexactCount = 0

        AlarmRefreshScheduler.scheduleExactOrFallbackInternal(
            canScheduleExact = true,
            setExact = {
                exactCount += 1
                throw SecurityException("Exact alarm permission denied")
            },
            setInexact = { inexactCount += 1 }
        )

        assertEquals(1, exactCount)
        assertEquals(1, inexactCount)
    }

    @Test
    fun computePostAlarmDisplayDelayMs_addsFiveSecondsAndClampsToMinDelay() {
        val nowMs = 1_000_000L
        val futureAlarmMs = nowMs + 10L * 60L * 1000L
        assertEquals(
            10L * 60L * 1000L + AlarmRefreshScheduler.POST_ALARM_DISPLAY_DELAY_MS,
            AlarmRefreshScheduler.computePostAlarmDisplayDelayMs(futureAlarmMs, nowMs)
        )

        val pastAlarmMs = nowMs - 60_000L
        assertEquals(
            AlarmRefreshScheduler.MIN_POST_ALARM_DELAY_MS,
            AlarmRefreshScheduler.computePostAlarmDisplayDelayMs(pastAlarmMs, nowMs)
        )
    }

    @Test
    fun buildPostAlarmSyncWorkRequest_setsSixtySecondDelayNonExpeditedAndNetworkConstraint() {
        val request = AlarmRefreshScheduler.buildPostAlarmSyncWorkRequest()
        val workSpec = request.workSpec

        assertFalse(workSpec.expedited)
        assertEquals(60_000L, workSpec.initialDelay)
        assertEquals(BackoffPolicy.LINEAR, workSpec.backoffPolicy)
        assertEquals(WorkRequest.MIN_BACKOFF_MILLIS, workSpec.backoffDelayDuration)
        assertEquals(NetworkType.CONNECTED, workSpec.constraints.requiredNetworkType)
    }

    @Test
    fun shortTimeoutOkHttpClient_enforcesSevenSecondCallTimeout() {
        val client = AlexaDirectClient.shortTimeoutOkHttpClient()
        assertEquals(4_000, client.connectTimeoutMillis)
        assertEquals(5_000, client.readTimeoutMillis)
        assertEquals(4_000, client.writeTimeoutMillis)
        assertEquals(7_000, client.callTimeoutMillis)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }
}
