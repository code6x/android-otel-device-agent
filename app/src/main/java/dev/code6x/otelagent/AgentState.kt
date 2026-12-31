package dev.code6x.otelagent

import android.os.Process
import android.os.SystemClock
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.config.Endpoints
import java.util.concurrent.ConcurrentHashMap

/** What the status screen shows. Lives in the app process. */
object AgentState {
    data class CollectorState(val timeMs: Long, val readings: List<Reading>, val error: String?)

    val collectors = ConcurrentHashMap<String, CollectorState>()

    /** Start of this process (wall clock). */
    @Volatile var processStartMs: Long = System.currentTimeMillis()
        private set

    /** Counted for the whole process, so a restart of the service does not set it back to 0. */
    val errors = AgentErrors(processStartMs)

    /** The clock had an old date when the process started, and is right now: see [ClockGate]. */
    fun clockSet() {
        processStartMs = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
        errors.startedAt(processStartMs)
        lastExportMs = 0
        lastLogExportMs = 0
    }

    @Volatile var lastReadingMs = 0L
    @Volatile var lastExportMs = 0L

    /** The screen, logcat and OpAMP read it from here, and a network error can hold the URL. */
    @Volatile var lastExportResult = ""
        set(value) { field = Endpoints.safeText(value) }

    /** The same for log records; 0 and empty when no log record was sent yet. */
    @Volatile var lastLogExportMs = 0L
    @Volatile var lastLogExportResult = ""
        set(value) { field = Endpoints.safeText(value) }
    @Volatile var timerMode = ""
    @Volatile var batterySave = "off"
    @Volatile var queueBytes = 0L
    @Volatile var queueFiles = 0
    @Volatile var opampStatus = "off"
    @Volatile var shizuku = "not used (no shell collector is on)"
}
