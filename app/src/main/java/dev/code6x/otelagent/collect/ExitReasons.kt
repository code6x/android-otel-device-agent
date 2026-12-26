package dev.code6x.otelagent.collect

import android.annotation.TargetApi
import android.app.ActivityManager
import android.content.Context

/** One end of an app process, as Android keeps it. Only numbers: the description can hold private data. */
data class AppExit(val timeMs: Long, val reason: Int, val importance: Int, val status: Int)

/** Why Android stopped the app: one log record per exit (Android 11+). */
object ExitReasons {
    /** By the number of `ApplicationExitInfo.REASON_*`. */
    private val REASONS = listOf(
        "unknown", "exit_self", "signaled", "low_memory", "crash", "crash_native", "anr",
        "initialization_failure", "permission_change", "excessive_resource_usage", "user_requested",
        "user_stopped", "dependency_died", "other", "freezer", "package_state_change", "package_updated",
    )

    fun reasonName(reason: Int): String = REASONS.getOrElse(reason) { "unknown" }

    /** By the values of `ActivityManager.RunningAppProcessInfo.IMPORTANCE_*`. */
    fun importanceName(importance: Int): String = when (importance) {
        100 -> "foreground"
        125 -> "foreground_service"
        200 -> "visible"
        230 -> "perceptible"
        300 -> "service"
        325 -> "top_sleeping"
        350 -> "cant_save_state"
        400 -> "cached"
        500 -> "empty"
        1000 -> "gone"
        else -> "unknown"
    }

    fun log(e: AppExit): LogEntry {
        val reason = reasonName(e.reason)
        val attrs = mapOf(
            "device.agent.exit.reason" to reason,
            "device.agent.exit.importance" to importanceName(e.importance),
            "device.agent.exit.status" to e.status.toString(),
        )
        return LogEntry("device.agent.exit", "app stopped: $reason", attrs, e.timeMs)
    }

    /**
     * Gives [queue] each exit newer than [lastSentMs] (all when null), oldest first, and returns
     * the time to save: that of the newest one queued. It stops when [queue] throws, so that the
     * rest is sent at the next start.
     */
    fun send(exits: List<AppExit>, lastSentMs: Long?, queue: (AppExit) -> Unit): Long? {
        var saved = lastSentMs
        val new = exits.filter { lastSentMs == null || it.timeMs > lastSentMs }.sortedBy { it.timeMs }
        // Exits of the same time count as sent only together.
        for ((time, group) in new.groupBy { it.timeMs }) {
            try {
                group.forEach(queue)
            } catch (e: Exception) {
                break
            }
            saved = time
        }
        return saved
    }

    /** What Android still has for this app. */
    @TargetApi(30)
    fun read(context: Context): List<AppExit> =
        context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(null, 0, 0)
            .map { AppExit(it.timestamp, it.reason, it.importance, it.status) }
}
