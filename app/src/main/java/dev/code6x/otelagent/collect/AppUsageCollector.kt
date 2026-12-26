package dev.code6x.otelagent.collect

import java.io.IOException

/** One line of `ps`: [cpuMs] is the CPU time since the process started, [rssKb] its RAM. */
data class ProcessUsage(val pid: Int, val name: String, val cpuMs: Long, val rssKb: Long)

/**
 * CPU time and memory of each configured app, all its processes together
 * (`ps -A -o PID,TIME+,RSS,NAME`). For the tick thread.
 */
class AppUsageCollector(
    private val shell: Shell,
    private val now: () -> Long = System::currentTimeMillis,
    private val packages: () -> List<String>,
) : Collector {
    override val name = NAME

    /** The CPU counter of an app since [startMs], and its processes at the last reading. */
    private class App(var startMs: Long, var cpuMs: Long, var processes: Map<Int, ProcessUsage>)

    // Only in memory: after a restart of this app the counters start again at 0, with a new start time.
    private val apps = mutableMapOf<String, App>()

    override fun collect(): List<Reading> {
        val pkgs = packages().distinct()
        apps.keys.retainAll(pkgs.toSet())
        if (pkgs.isEmpty()) return emptyList()
        val all = shell.read(ShellCommand.PROCESS_USAGE) { parse(it, pkgs.toSet()) }
        return pkgs.flatMap { pkg -> readings(pkg, all.filter { packageOf(it.name) == pkg }) }
    }

    private fun readings(pkg: String, processes: List<ProcessUsage>): List<Reading> {
        val app = apps[pkg]
        val byPid = processes.associateBy { it.pid }
        val state = if (app == null) {
            // The counter starts now: not with the CPU time from before.
            App(now(), 0, byPid)
        } else {
            for (p in processes) {
                // Less time than before, or another name: a new process has the old process id.
                val old = app.processes[p.pid]?.takeIf { it.name == p.name && it.cpuMs <= p.cpuMs }
                app.cpuMs += p.cpuMs - (old?.cpuMs ?: 0)
            }
            // Not later than now: the clock may have been ahead at the first reading.
            app.startMs = minOf(app.startMs, now())
            app.processes = byPid
            app
        }
        apps[pkg] = state
        val attrs = mapOf("app.package" to pkg)
        val cpu = Reading(Metrics.APP_CPU_TIME, state.cpuMs / 1000.0, attrs, state.startMs)
        if (processes.isEmpty()) return listOf(cpu)
        return listOf(cpu, Reading(Metrics.APP_MEMORY_USAGE, processes.sumOf { it.rssKb } * 1024.0, attrs))
    }

    companion object {
        const val NAME = "app_usage"

        /** `package` and `package:name` are processes of the package. */
        private fun packageOf(process: String) = process.substringBefore(':')

        // "29684 610:47.75 378520 com.example.a": the minutes have no limit; a very long time has no fraction.
        private val LINE = Regex("""^\s*(\d+)\s+(\d+):(\d\d)(?:\.(\d\d))?\s+(\d+)\s+(\S+)\s*$""")

        /**
         * The processes of [packages]. Throws when process 1 is not there: then `ps` did not see all, and
         * at the next reading a process that was missing would count again from its start.
         */
        fun parse(lines: Sequence<String>, packages: Set<String>): List<ProcessUsage> {
            var complete = false
            val out = lines.mapNotNull { line ->
                val (pid, min, s, cs, rss, name) = LINE.find(line)?.destructured ?: return@mapNotNull null
                if (pid == "1") complete = true
                if (packageOf(name) !in packages) return@mapNotNull null
                val cpuMs = (min.toLong() * 60 + s.toLong()) * 1000 + (cs.toLongOrNull() ?: 0) * 10
                ProcessUsage(pid.toInt(), name, cpuMs, rss.toLong())
            }.toList()
            if (!complete) throw IOException("the list of processes is not complete")
            return out
        }
    }
}
