package dev.code6x.otelagent.collect

import android.content.SharedPreferences
import android.content.res.Resources
import android.os.Build
import java.io.IOException
import java.text.ParseException
import java.util.Locale

/** One end of a process of a listed app. */
data class AppEnd(val pkg: String, val process: String, val pid: Int, val subreason: String, val exit: AppExit)

/**
 * How often and why each configured app ended (`dumpsys activity exit-info`, Android 11+): a counter
 * by reason, and one log record for each end. Android keeps the last 16 ends of an app, so with more
 * in one interval some are not seen.
 */
class AppExitsCollector(
    private val prefs: SharedPreferences,
    private val shell: Shell,
    private val sdk: Int = Build.VERSION.SDK_INT,
    private val clock: () -> (String) -> Long? = ::systemClock,
    private val packages: () -> List<String>,
) : Collector {
    override val name = NAME
    private var logs = emptyList<LogEntry>()

    override fun collect(): List<Reading> {
        val pkgs = packages().distinct()
        if (pkgs.isEmpty() || sdk < 30) return emptyList()
        val ends = shell.read(ShellCommand.EXIT_INFO) { parse(it, pkgs.toSet(), clock()) }
        val now = System.currentTimeMillis()
        val newLogs = mutableListOf<LogEntry>()
        val edit = prefs.edit()
        var changed = false
        val readings = pkgs.flatMap { pkg ->
            val old = State.parse(prefs.getString(pkg, null))
            val (state, new) = update(old, ends.filter { it.pkg == pkg }, now)
            if (state != old) {
                edit.putString(pkg, state.text())
                changed = true
            }
            newLogs += new.map(::log)
            readings(pkg, state)
        }
        // commit, not apply: the process may be killed at any time, and then a log record would be sent twice.
        if (changed) edit.commit()
        logs = newLogs
        return readings
    }

    override fun takeLogs(): List<LogEntry> = logs.also { logs = emptyList() }

    /** An end that was seen before. */
    data class Seen(val pid: Int, val timeMs: Long)

    /**
     * What is kept for an app: the counters since [startMs], and the ends seen before. Not only the
     * newest time: after the clock was set back, an end would count again or not at all.
     */
    data class State(val startMs: Long, val counts: Map<String, Int>, val seen: List<Seen>) {
        fun text(): String = listOf(
            "$startMs",
            counts.entries.joinToString(",") { "${it.key}=${it.value}" },
            seen.joinToString(",") { "${it.pid}=${it.timeMs}" },
        ).joinToString(";")

        companion object {
            fun parse(text: String?): State? {
                val (start, counts, seen) = text?.split(';')?.takeIf { it.size == 3 } ?: return null
                fun items(s: String) = s.split(',').filter { it.isNotEmpty() }.map { it.substringBefore('=') to it.substringAfter('=') }
                return State(
                    start.toLong(),
                    items(counts).associate { it.first to it.second.toInt() },
                    items(seen).map { Seen(it.first.toInt(), it.second.toLong()) },
                )
            }
        }
    }

    companion object {
        const val NAME = "app_exits"

        /** These are sent as 0 too, so an alert sees the first one as a change. */
        private val ALWAYS = listOf("crash", "crash_native", "anr", "low_memory")

        /** Ends kept that Android does not list any more. */
        private const val KEEP = 50

        /**
         * Android notes a crash when it shows "App keeps stopping", and again when that dialog closes
         * (by itself after 5 minutes): with a new time in the same record, or in a second one. So the
         * same process id within this time is the same end.
         */
        private const val SAME_END_MS = 10 * 60_000L

        /**
         * The new state and the ends that are new. The first time ([old] is null) all ends that Android
         * still has are new, but only later ones are counted: the counter starts now.
         */
        fun update(old: State?, ends: List<AppEnd>, nowMs: Long): Pair<State, List<AppEnd>> {
            val seen = old?.seen.orEmpty().toMutableList()
            val counts = old?.counts.orEmpty().toMutableMap()
            val new = mutableListOf<AppEnd>()
            for (e in ends.sortedBy { it.exit.timeMs }) {
                val known = seen.any { it.pid == e.pid && kotlin.math.abs(it.timeMs - e.exit.timeMs) <= SAME_END_MS }
                val s = Seen(e.pid, e.exit.timeMs)
                if (s !in seen) seen += s
                if (known) continue
                new += e
                if (old != null) counts.merge(ExitReasons.reasonName(e.exit.reason), 1, Int::plus)
            }
            val listed = ends.map { Seen(it.pid, it.exit.timeMs) }.toSet()
            // Not later than now: the clock may have been ahead at the first reading.
            val start = minOf(old?.startMs ?: nowMs, nowMs)
            return State(start, counts, seen.filter { it !in listed }.takeLast(KEEP) + seen.filter { it in listed }) to new
        }

        fun readings(pkg: String, state: State): List<Reading> = (ALWAYS + state.counts.keys).distinct().map {
            Reading(
                Metrics.APP_EXITS, (state.counts[it] ?: 0).toDouble(),
                mapOf("app.package" to pkg, "device.app.exit.reason" to it), state.startMs,
            )
        }

        fun log(e: AppEnd): LogEntry {
            val reason = ExitReasons.reasonName(e.exit.reason)
            val attrs = mapOf(
                "app.package" to e.pkg,
                "device.app.exit.process" to e.process,
                "device.app.exit.reason" to reason,
                "device.app.exit.subreason" to e.subreason,
                "device.app.exit.importance" to ExitReasons.importanceName(e.exit.importance),
                "device.app.exit.status" to e.exit.status.toString(),
            )
            return LogEntry("device.app.exit", "app ${e.pkg} ended: $reason", attrs, e.exit.timeMs)
        }

        /**
         * Reads a time as the system prints it: in the language of the phone, for example with Persian
         * digits. With the class that the system uses, so another calendar is no problem either.
         */
        fun systemClock(): (String) -> Long? {
            val format = android.icu.text.SimpleDateFormat(TIME_FORMAT, Resources.getSystem().configuration.locales[0])
            return { text ->
                try {
                    format.parse(text)?.time
                } catch (_: ParseException) {
                    null
                }
            }
        }

        const val TIME_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS"
        private const val HEADER = "ACTIVITY MANAGER PROCESS EXIT INFO"

        /** One field: `name=value`, or `name=value (TEXT)`. Only the timestamp has a space in its value. */
        private val FIELD = Regex("""(\w+)=((?<=timestamp=)\S+ \S+|\S+)(?: \(([^)]*)\))?""")
        private val LINES = listOf("timestamp=", "pid=", "process=", "reason=", "subreason=", "status=", "importance=")

        /**
         * The ends of the processes `package` and `package:name` of [packages]. Android 11 and 12 print
         * each field on its own line, later versions print some together. Only numbers and Android's own
         * names for a reason: the description can name other apps, so it is not read.
         * Throws when the output is not complete: old ends would count as new at the next reading.
         */
        fun parse(lines: Sequence<String>, packages: Set<String>, time: (String) -> Long?): List<AppEnd> {
            // One end can be listed under two packages: an app, and one that loads its code.
            val out = linkedSetOf<AppEnd>()
            val fields = mutableMapOf<String, String>()
            var header = false
            for (raw in lines) {
                val line = raw.trim()
                if (line.startsWith(HEADER)) header = true
                if (line.startsWith("*** SERVICE") && "DUMP TIMEOUT" in line) throw IOException("the output is cut")
                if (line.startsWith("ApplicationExitInfo #")) fields.clear()
                if (LINES.none { line.startsWith(it) }) continue
                for (m in FIELD.findAll(line.substringBefore(" description="))) {
                    fields[m.groupValues[1]] = m.groupValues[2]
                    if (m.groupValues[1] == "subreason") fields["subreason"] = m.groupValues[3]
                }
                // The last one that is needed.
                val importance = fields["importance"]?.toIntOrNull() ?: continue
                if (fields["process"]?.substringBefore(':') in packages) end(fields, importance, time)?.let { out += it }
                fields.clear()
            }
            if (!header) throw IOException("no \"$HEADER\" in the output")
            return out.toList()
        }

        private fun end(f: Map<String, String>, importance: Int, time: (String) -> Long?): AppEnd? {
            val process = f["process"] ?: return null
            val pid = f["pid"]?.toIntOrNull() ?: return null
            val exit = AppExit(
                f["timestamp"]?.let(time) ?: return null,
                f["reason"]?.toIntOrNull() ?: 0, importance, f["status"]?.toIntOrNull() ?: 0,
            )
            // Android 11 has none.
            val subreason = f["subreason"].orEmpty().lowercase(Locale.ROOT).replace(' ', '_').ifEmpty { "unknown" }
            return AppEnd(process.substringBefore(':'), process, pid, subreason, exit)
        }
    }
}
