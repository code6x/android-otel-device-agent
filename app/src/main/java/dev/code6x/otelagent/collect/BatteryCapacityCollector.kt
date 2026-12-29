package dev.code6x.otelagent.collect

import java.io.IOException

/**
 * How much charge the battery can hold when it is full, as the battery hardware reports it to Android
 * (the "learned battery capacity" of `dumpsys batterystats`). A worn battery holds less than a new one.
 */
class BatteryCapacityCollector(private val shell: Shell) : Collector {
    override val name = NAME

    override fun collect(): List<Reading> = shell.read(ShellCommand.BATTERY_USAGE, ::parse)

    companion object {
        const val NAME = "battery_capacity"

        /**
         * Fields of the head line, from 0. The one before them ("estimated") is not used: Android makes it
         * from the charge counter and the level, or takes the size of a new battery.
         */
        private val LEARNED = listOf("min" to 13, "max" to 14)

        /**
         * Reads the head of the statistics; the fields are the same in Android 8 to 16. The 14th and 15th
         * are the lowest and the highest capacity since the last reset, in µAh; 0 or -1: the phone gives
         * none. In Android 8 and 9 the 14th is the first capacity since the reset (a bug of Android).
         *
         *     9,0,l,bt,0,125285,125285,125285,125285,1798299455941,0,0,10,3000000,3000000,0
         */
        fun parse(lines: Sequence<String>): List<Reading> {
            var head: List<String>? = null
            for (line in lines) {
                ShellParsers.checkNotCut(line)
                if (head != null || ",l,bt," !in line) continue
                val f = line.trim().split(',')
                if (f[2] == "l" && f[3] == "bt") head = f
            }
            val f = head ?: throw IOException("no battery statistics in the output")
            return LEARNED.mapNotNull { (which, field) ->
                val microAmpereHours = f.getOrNull(field)?.toLongOrNull() ?: return@mapNotNull null
                if (microAmpereHours <= 0) return@mapNotNull null
                Reading(Metrics.BATTERY_CAPACITY, microAmpereHours / 1e6, mapOf("device.battery.capacity.learned" to which))
            }
        }
    }
}
