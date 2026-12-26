package dev.code6x.otelagent.collect

import android.content.Context
import android.os.Build
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** One end of a process of a listed app. */
data class AppEnd(val pkg: String, val process: String, val subreason: String, val exit: AppExit)

/**
 * How often and why each configured app ended (`dumpsys activity exit-info`, Android 11+): a counter
 * by reason, and one log record for each end. Android keeps the last 16 ends of an app, so with more
 * in one interval some are not seen.
 */
class AppExitsCollector(
    private val context: Context,
    private val shell: Shell,
    private val packages: () -> List<String>,
) : Collector {
    override val name = NAME
    private var logs = emptyList<LogEntry>()

    override fun collect(): List<Reading> {
        val pkgs = packages().distinct()
        if (pkgs.isEmpty() || Build.VERSION.SDK_INT < 30) return emptyList()
        val ends = shell.read(ShellCommand.EXIT_INFO) { parse(it, pkgs.toSet(), TimeZone.getDefault()) }
        val prefs = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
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
        // commit, not apply: the process may be killed at any time, and then an end would count twice.
        if (changed) edit.commit()
        logs = newLogs
        return readings
    }

    override fun takeLogs(): List<LogEntry> = logs.also { logs = emptyList() }

    /**
     * What is kept for an app: the counters since [startMs], and the times of the ends seen before.
     * Not only the newest time: after the clock was set back, an end would count again or not at all.
     */
    data class State(val startMs: Long, val counts: Map<String, Int>, val seen: List<Long>) {
        fun text(): String =
            listOf("$startMs", counts.entries.joinToString(",") { "${it.key}=${it.value}" }, seen.joinToString(",")).joinToString(";")

        companion object {
            fun parse(text: String?): State? {
                val (start, counts, seen) = text?.split(';')?.takeIf { it.size == 3 } ?: return null
                fun items(s: String) = s.split(',').filter { it.isNotEmpty() }
                return State(
                    start.toLong(),
                    items(counts).associate { it.substringBefore('=') to it.substringAfter('=').toInt() },
                    items(seen).map { it.toLong() },
                )
            }
        }
    }

    companion object {
        const val NAME = "app_exits"

        /** These are sent as 0 too, so an alert sees the first one as a change. */
        private val ALWAYS = listOf("crash", "crash_native", "anr", "low_memory")

        /** Times kept of ends that Android does not list any more, or not for now (soon after a boot). */
        private const val KEEP = 50

        /**
         * The new state and the ends that are new. The first time ([old] is null) all ends that Android
         * still has are new, but only later ones are counted: the counter starts now.
         */
        fun update(old: State?, ends: List<AppEnd>, nowMs: Long): Pair<State, List<AppEnd>> {
            val seen = old?.seen.orEmpty()
            val new = ends.filter { it.exit.timeMs !in seen }.sortedBy { it.exit.timeMs }
            val counts = old?.counts.orEmpty().toMutableMap()
            if (old != null) for (e in new) counts.merge(ExitReasons.reasonName(e.exit.reason), 1, Int::plus)
            val listed = ends.map { it.exit.timeMs }.distinct().sorted()
            return State(old?.startMs ?: nowMs, counts, (seen - listed.toSet()).takeLast(KEEP) + listed) to new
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

        /** One field: `name=value`, or `name=value (TEXT)`. Only the timestamp has a space in its value. */
        private val FIELD = Regex("""(\w+)=(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}|\S+)(?: \(([^)]*)\))?""")
        private val LINES = listOf("timestamp=", "process=", "reason=", "subreason=", "status=", "importance=")

        /**
         * The ends of the processes `package` and `package:name` of [packages]. Android 11 and 12 print
         * each field on its own line, later versions print some together. Only numbers and Android's own
         * names for a reason: the description can name other apps, so it is not read.
         */
        fun parse(lines: Sequence<String>, packages: Set<String>, zone: TimeZone): List<AppEnd> {
            val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).apply { timeZone = zone }
            // One end can be listed under two packages: an app, and one that loads its code.
            val out = linkedSetOf<AppEnd>()
            val fields = mutableMapOf<String, String>()
            for (raw in lines) {
                val line = raw.trim()
                if (line.startsWith("ApplicationExitInfo #")) fields.clear()
                if (LINES.none { line.startsWith(it) }) continue
                for (m in FIELD.findAll(line.substringBefore(" description="))) {
                    fields[m.groupValues[1]] = m.groupValues[2]
                    if (m.groupValues[1] == "subreason") fields["subreason"] = m.groupValues[3]
                }
                // The last one that is needed.
                val importance = fields["importance"]?.toIntOrNull() ?: continue
                end(fields, importance, format)?.let { if (it.pkg in packages) out += it }
                fields.clear()
            }
            return out.toList()
        }

        private fun end(f: Map<String, String>, importance: Int, format: SimpleDateFormat): AppEnd? {
            val process = f["process"] ?: return null
            val time = f["timestamp"]?.let { format.parse(it, ParsePosition(0)) }?.time ?: return null
            val exit = AppExit(time, f["reason"]?.toIntOrNull() ?: 0, importance, f["status"]?.toIntOrNull() ?: 0)
            // Android 11 has none.
            val subreason = f["subreason"].orEmpty().lowercase(Locale.ROOT).replace(' ', '_').ifEmpty { "unknown" }
            return AppEnd(process.substringBefore(':'), process, subreason, exit)
        }
    }
}
