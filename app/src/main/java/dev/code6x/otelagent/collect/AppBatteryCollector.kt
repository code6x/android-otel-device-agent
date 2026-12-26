package dev.code6x.otelagent.collect

import java.io.IOException

/**
 * Battery charge that each configured app used since Android last reset its battery statistics, as
 * Android estimates it (`dumpsys batterystats -c`). It counts only while the phone is on battery.
 */
class AppBatteryCollector(private val shell: Shell, private val packages: () -> List<String>) : Collector {
    override val name = NAME

    override fun collect(): List<Reading> {
        val pkgs = packages().distinct()
        if (pkgs.isEmpty()) return emptyList()
        val used = shell.read(ShellCommand.BATTERY_USAGE) { parse(it, pkgs.toSet()) }
        // A gauge, not a counter: Android divides the use of the radio between the apps again and
        // again, so the value of an app can also go down.
        return pkgs.mapNotNull { pkg ->
            used[pkg]?.let { Reading(Metrics.APP_BATTERY_USAGE, it / 1000, mapOf("app.package" to pkg)) }
        }
    }

    companion object {
        const val NAME = "app_battery"

        /** User ids of a second user or a work profile: 100000 * user + the id of the app. */
        private const val PER_USER = 100_000

        /**
         * mAh by package, for those of [packages] that are in the statistics. Reads these lines
         * (after them come more fields); the other 60,000 are history and details:
         *
         *     9,0,i,uid,10290,com.example.a            the app with this id is this package
         *     9,0,l,bt,0,93607657,...                  the head of the statistics
         *     9,10290,l,pwi,uid,0.0142,0,0,0.0299      this id used 0.0142 mAh
         */
        fun parse(lines: Sequence<String>, packages: Set<String>): Map<String, Double> {
            val ids = mutableMapOf<String, Int>()
            val used = mutableMapOf<Int, Double>()
            var head = false
            for (line in lines) {
                if (line.startsWith("*** SERVICE") && "DUMP TIMEOUT" in line) throw IOException("the output is cut")
                if (",uid," !in line && ",l,bt," !in line) continue
                val f = line.trim().split(',')
                if (f.size < 6) continue
                when {
                    f[2] == "l" && f[3] == "bt" -> head = true
                    f[2] == "i" && f[3] == "uid" && f[5] in packages -> ids[f[5]] = f[4].toIntOrNull() ?: continue
                    f[2] == "l" && f[3] == "pwi" && f[4] == "uid" -> {
                        val id = (f[1].toIntOrNull() ?: continue) % PER_USER
                        used[id] = (used[id] ?: 0.0) + (f[5].toDoubleOrNull() ?: continue)
                    }
                }
            }
            if (!head) throw IOException("no battery statistics in the output")
            return ids.mapValues { used[it.value] ?: 0.0 }
        }
    }
}
