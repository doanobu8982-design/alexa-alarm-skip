package jp.personal.alexaalarmskips

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun safeLogInfo(tag: String, msg: String) {
    try {
        Log.i(tag, msg)
    } catch (_: RuntimeException) {
        // Ignore unmocked android.util.Log in pure JVM unit tests
    }
}

internal fun safeLogWarn(tag: String, msg: String, tr: Throwable? = null) {
    try {
        if (tr != null) Log.w(tag, msg, tr) else Log.w(tag, msg)
    } catch (_: RuntimeException) {
        // Ignore unmocked android.util.Log in pure JVM unit tests
    }
}

sealed class RefreshOutcome {
    data class Success(val nextAlarmWhenMs: Long?) : RefreshOutcome()
    object NoCookie : RefreshOutcome()
    data class AuthExpired(val reason: String) : RefreshOutcome()
    data class TransientError(val errorSummary: String, val throwable: Throwable) : RefreshOutcome()
}

internal interface RefreshHistoryStore {
    fun recordAttemptStart(trigger: String, attemptMs: Long)
    fun recordNoCookie(trigger: String, attemptMs: Long)
    fun recordSuccess(
        trigger: String,
        attemptMs: Long,
        widgetSummaryJson: String,
        alarmsPayloadJson: String,
        updatedMs: Long
    )
    fun recordAuthExpired(trigger: String, attemptMs: Long)
    fun recordError(trigger: String, attemptMs: Long, result: String, errorSummary: String)
}

object AlarmRefreshExecutor {
    private const val TAG = "AlarmRefreshExecutor"
    private const val COOKIE_FILE_NAME = "alexa-cookie.json"
    private const val PRE_ALARM_OFFSET_MS = 5L * 60L * 1000L
    private const val MIN_PRE_ALARM_LEAD_MS = 30_000L
    private const val MAX_ERROR_MESSAGE_LEN = 120

    const val KEY_LAST_BG_TRIGGER = "last_bg_trigger"
    const val KEY_LAST_BG_ATTEMPT_MS = "last_bg_attempt_ms"
    const val KEY_LAST_BG_RESULT = "last_bg_result"
    const val KEY_LAST_BG_ERROR = "last_bg_error"

    const val TRIGGER_ALARM_PERIODIC = "alarm_periodic"
    const val TRIGGER_ALARM_PRE = "alarm_pre"
    const val TRIGGER_WORKER = "worker"
    const val TRIGGER_DEBUG = "debug"

    const val RESULT_OK = "ok"
    const val RESULT_NO_COOKIE = "no_cookie"
    const val RESULT_AUTH_EXPIRED = "auth_expired"
    const val RESULT_ERROR_FALLBACK_WORKER = "error_fallback_worker"
    const val RESULT_ERROR = "error"

    private val SENSITIVE_TOKEN_REGEX = Regex(
        """(?i)(cookie|csrf|refreshToken|accessToken|loginCookie|localCookie|session-token|session-id|at-[a-z0-9-]+|Atzr\|[^\s;,"']+)=?\s*[:=]?\s*([^\s;,"']+)"""
    )
    private val BEARER_REGEX = Regex("""(?i)Bearer\s+\S+""")

    fun executeRefresh(
        context: Context,
        trigger: String,
        forceRefresh: Boolean = false,
        useShortTimeout: Boolean = false
    ): RefreshOutcome {
        return executeRefresh(
            context = context,
            trigger = trigger,
            forceRefresh = forceRefresh,
            useShortTimeout = useShortTimeout,
            mockUrl = null
        )
    }

    internal fun executeRefresh(
        context: Context,
        trigger: String,
        forceRefresh: Boolean,
        useShortTimeout: Boolean,
        mockUrl: String?
    ): RefreshOutcome {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(
            AlarmWidgetProvider.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val store = SharedPrefsHistoryStore(prefs)
        val httpClient = if (useShortTimeout) {
            AlexaDirectClient.shortTimeoutOkHttpClient()
        } else {
            AlexaDirectClient.defaultOkHttpClient()
        }

        return executeRefreshInternal(
            trigger = trigger,
            forceRefresh = forceRefresh,
            cookieFileProvider = { resolveCookieFile(appContext) },
            fetchAndDrain = { cookieFile ->
                val client = AlexaDirectClient(cookieFile, httpClient)
                drainPendingMutations(
                    prefs = prefs,
                    client = client,
                    mockUrl = mockUrl,
                    onDeferredInFlight = {
                        AlarmRefreshScheduler.enqueueDeferredFallbackRefresh(appContext)
                    }
                )
                client.fetchAndBuildSummary(
                    forceRefresh = forceRefresh,
                    persistCookie = true
                )
            },
            historyStore = store,
            updateWidgets = { AlarmWidgetProvider.updateAllWidgets(appContext) },
            schedulePreAlarm = { whenMs ->
                AlarmRefreshScheduler.schedulePreAlarmRefresh(appContext, whenMs)
            },
            cancelPreAlarm = {
                AlarmRefreshScheduler.cancelPreAlarm(appContext)
            }
        )
    }

    internal fun executeRefreshInternal(
        trigger: String,
        forceRefresh: Boolean,
        cookieFileProvider: () -> File?,
        fetchAndDrain: (File) -> FetchResult,
        historyStore: RefreshHistoryStore,
        updateWidgets: () -> Unit,
        schedulePreAlarm: (Long) -> Unit,
        cancelPreAlarm: () -> Unit,
        nowProvider: () -> Long = { System.currentTimeMillis() }
    ): RefreshOutcome {
        val attemptMs = nowProvider()
        historyStore.recordAttemptStart(trigger, attemptMs)

        val cookieFile = cookieFileProvider()
        if (cookieFile == null) {
            safeLogInfo(TAG, "alexa-cookie.json not found; skipping background refresh (trigger=$trigger)")
            historyStore.recordNoCookie(trigger, attemptMs)
            return RefreshOutcome.NoCookie
        }

        return try {
            val result = fetchAndDrain(cookieFile)
            val nowMs = nowProvider()

            historyStore.recordSuccess(
                trigger = trigger,
                attemptMs = attemptMs,
                widgetSummaryJson = result.widgetSummaryJson.toString(),
                alarmsPayloadJson = result.alarmsPayloadJson.toString(),
                updatedMs = nowMs
            )

            updateWidgets()

            val nextAlarm = result.widgetSummaryJson.optJSONObject("nextAlarm")
            val whenMs = nextAlarm?.optLong("whenMs", 0L) ?: 0L
            val preAlarmTriggerMs = whenMs - PRE_ALARM_OFFSET_MS
            if (whenMs > 0L && preAlarmTriggerMs > nowMs + MIN_PRE_ALARM_LEAD_MS) {
                schedulePreAlarm(whenMs)
            } else {
                cancelPreAlarm()
            }

            safeLogInfo(
                TAG,
                "Background refresh succeeded (trigger=$trigger, forceRefresh=$forceRefresh): " +
                    "totalCount=${result.widgetSummaryJson.optInt("totalCount")}, " +
                    "refreshedCookie=${result.refreshedCookie}, checkedAt=${result.widgetSummaryJson.optString("checkedAt")}"
            )
            RefreshOutcome.Success(whenMs.takeIf { it > 0L })
        } catch (authEx: AlexaAuthException) {
            safeLogWarn(TAG, "Authentication expired during background refresh (trigger=$trigger, status=${authEx.statusCode})")
            historyStore.recordAuthExpired(trigger, attemptMs)
            updateWidgets()
            RefreshOutcome.AuthExpired("status=${authEx.statusCode}")
        } catch (e: Exception) {
            val summary = sanitizeErrorSummary(e)
            safeLogWarn(TAG, "Background refresh failed (trigger=$trigger, error=$summary)")
            historyStore.recordError(trigger, attemptMs, RESULT_ERROR, summary)
            RefreshOutcome.TransientError(summary, e)
        }
    }

    fun markFallbackWorker(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(
            AlarmWidgetProvider.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString(KEY_LAST_BG_RESULT, RESULT_ERROR_FALLBACK_WORKER)
            .apply()
    }

    internal fun sanitizeErrorSummary(e: Throwable): String {
        val rawMsg = (e.message ?: "")
            .replace(Regex("[\\r\\n]+"), " ")
            .replace(BEARER_REGEX, "Bearer [REDACTED]")
            .replace(SENSITIVE_TOKEN_REGEX) { match ->
                val key = match.groupValues[1]
                "$key=[REDACTED]"
            }
            .trim()
        val className = e.javaClass.simpleName.ifBlank { "Exception" }
        return if (rawMsg.isEmpty()) {
            className
        } else {
            "$className:${rawMsg.take(MAX_ERROR_MESSAGE_LEN)}"
        }
    }

    internal fun resolveCookieFile(context: Context): File? {
        val prefs = context.getSharedPreferences(AlarmWidgetProvider.PREFS_NAME, Context.MODE_PRIVATE)
        val savedPath = prefs.getString(AlarmWidgetProvider.KEY_COOKIE_FILE_PATH, null)
        if (!savedPath.isNullOrBlank()) {
            val savedFile = File(savedPath)
            if (savedFile.exists() && savedFile.isFile) {
                return savedFile
            }
        }

        val roots = linkedSetOf<File>().apply {
            add(context.filesDir)
            context.filesDir.parentFile?.let { add(it) }
        }
        for (root in roots) {
            findCookieFile(root, maxDepth = 2)?.let { return it }
        }
        return null
    }

    private fun findCookieFile(dir: File, maxDepth: Int): File? {
        if (!dir.exists() || !dir.isDirectory) return null
        val direct = File(dir, COOKIE_FILE_NAME)
        if (direct.exists() && direct.isFile) {
            return direct
        }
        if (maxDepth <= 0) return null
        val children = dir.listFiles() ?: return null
        for (child in children) {
            if (child.isDirectory) {
                findCookieFile(child, maxDepth - 1)?.let { return it }
            }
        }
        return null
    }

    fun drainPendingMutations(
        prefs: SharedPreferences,
        client: AlexaDirectClient,
        mockUrl: String? = null,
        nowProvider: () -> Long = { System.currentTimeMillis() },
        onDeferredInFlight: (() -> Unit)? = null
    ): Int {
        var processed = 0
        var hasDeferredInFlight = false
        while (true) {
            var targetIndex = -1
            val targetJob = synchronized(AlarmWidgetPlugin.MUTATION_LOCK) {
                val queue = AlarmWidgetPlugin.readPendingMutationsArray(prefs)
                var found: JSONObject? = null
                for (i in 0 until queue.length()) {
                    val candidate = queue.optJSONObject(i) ?: continue
                    val candidateOpId = candidate.optString("opId", "")
                    if (AlarmWidgetPlugin.isWebMutationInFlight(candidateOpId, nowProvider())) {
                        hasDeferredInFlight = true
                        continue
                    }
                    targetIndex = i
                    found = candidate
                    break
                }
                found
            } ?: break

            val opId = targetJob.optString("opId", "")
            val action = targetJob.optString("action", "")
            when (action) {
                "skip" -> client.skipAlarm(targetJob, mockUrl = mockUrl, persistCookie = true)
                "restore" -> client.restoreAlarm(targetJob, mockUrl = mockUrl, persistCookie = true)
                else -> Log.w(TAG, "Unknown pending mutation action: $action (opId=$opId)")
            }

            synchronized(AlarmWidgetPlugin.MUTATION_LOCK) {
                val current = AlarmWidgetPlugin.readPendingMutationsArray(prefs)
                val next = JSONArray()
                for (i in 0 until current.length()) {
                    val item = current.optJSONObject(i) ?: continue
                    if (opId.isNotBlank() && item.optString("opId", "") == opId) {
                        continue
                    }
                    if (opId.isBlank() && i == targetIndex) {
                        continue
                    }
                    next.put(item)
                }
                prefs.edit()
                    .putString(AlarmWidgetProvider.KEY_PENDING_MUTATIONS_JSON, next.toString())
                    .commit()
            }
            processed += 1
        }
        if (hasDeferredInFlight) {
            val remaining = synchronized(AlarmWidgetPlugin.MUTATION_LOCK) {
                AlarmWidgetPlugin.readPendingMutationsArray(prefs).length()
            }
            if (remaining > 0) {
                onDeferredInFlight?.invoke()
            }
        }
        return processed
    }

    private class SharedPrefsHistoryStore(
        private val prefs: SharedPreferences
    ) : RefreshHistoryStore {
        override fun recordAttemptStart(trigger: String, attemptMs: Long) {
            prefs.edit()
                .putString(KEY_LAST_BG_TRIGGER, trigger)
                .putLong(KEY_LAST_BG_ATTEMPT_MS, attemptMs)
                .apply()
        }

        override fun recordNoCookie(trigger: String, attemptMs: Long) {
            prefs.edit()
                .putString(KEY_LAST_BG_TRIGGER, trigger)
                .putLong(KEY_LAST_BG_ATTEMPT_MS, attemptMs)
                .putString(KEY_LAST_BG_RESULT, RESULT_NO_COOKIE)
                .putString(KEY_LAST_BG_ERROR, "")
                .apply()
        }

        override fun recordSuccess(
            trigger: String,
            attemptMs: Long,
            widgetSummaryJson: String,
            alarmsPayloadJson: String,
            updatedMs: Long
        ) {
            prefs.edit()
                .putString(AlarmWidgetProvider.KEY_WIDGET_SUMMARY_JSON, widgetSummaryJson)
                .putString(AlarmWidgetProvider.KEY_CACHED_ALARMS_PAYLOAD_JSON, alarmsPayloadJson)
                .putLong(AlarmWidgetProvider.KEY_LAST_BG_UPDATED_MS, updatedMs)
                .putBoolean(AlarmWidgetProvider.KEY_AUTH_EXPIRED, false)
                .putString(KEY_LAST_BG_TRIGGER, trigger)
                .putLong(KEY_LAST_BG_ATTEMPT_MS, attemptMs)
                .putString(KEY_LAST_BG_RESULT, RESULT_OK)
                .putString(KEY_LAST_BG_ERROR, "")
                .apply()
        }

        override fun recordAuthExpired(trigger: String, attemptMs: Long) {
            prefs.edit()
                .putBoolean(AlarmWidgetProvider.KEY_AUTH_EXPIRED, true)
                .putString(KEY_LAST_BG_TRIGGER, trigger)
                .putLong(KEY_LAST_BG_ATTEMPT_MS, attemptMs)
                .putString(KEY_LAST_BG_RESULT, RESULT_AUTH_EXPIRED)
                .putString(KEY_LAST_BG_ERROR, "")
                .apply()
        }

        override fun recordError(trigger: String, attemptMs: Long, result: String, errorSummary: String) {
            prefs.edit()
                .putString(KEY_LAST_BG_TRIGGER, trigger)
                .putLong(KEY_LAST_BG_ATTEMPT_MS, attemptMs)
                .putString(KEY_LAST_BG_RESULT, result)
                .putString(KEY_LAST_BG_ERROR, errorSummary)
                .apply()
        }
    }
}
