package dev.code6x.otelagent.collect

// Collectors that read files of the kernel below /sys. Only root can read them. Which files there
// are differs between devices: a file that is missing sends nothing and is not an error.

/** Wear of the built-in storage, as the chip (UFS or eMMC) reports it. */
class StorageHealthCollector(private val shell: Shell) : Collector {
    override val name = "storage_health"

    override fun collect(): List<Reading> = shell.read(ShellCommand.STORAGE_HEALTH, ::map)

    companion object {
        /** The values 1, 2 and 3 of the chip. */
        private val RESERVE_STATES = listOf("normal", "warning", "urgent")

        /**
         * UFS: `.../eol_info:0x01`, `.../life_time_estimation_a:0x02`, `.../life_time_estimation_b:0x01`.
         * eMMC: `.../pre_eol_info:0x01`, `.../life_time:0x02 0x01` (a and b).
         */
        fun map(lines: Sequence<String>): List<Reading> {
            val files = lines.map { it.substringAfterLast('/') }.filter { ':' in it }
                .associate { it.substringBefore(':') to it.substringAfter(':').trim().split(' ') }
            val used = mapOf(
                "a" to hex(files["life_time_estimation_a"]?.first() ?: files["life_time"]?.first()),
                "b" to hex(files["life_time_estimation_b"]?.first() ?: files["life_time"]?.getOrNull(1)),
            )
            val out = mutableListOf<Reading>()
            for ((estimate, value) in used) {
                // 1: up to 10 % used, 10: up to 100 %, 11: more than the expected life time. 0: the chip does not say it.
                if (value in 1..11) out += Reading(Metrics.STORAGE_LIFE_USED, value!! / 10.0, mapOf("device.storage.life_estimate" to estimate))
            }
            val reserve = hex((files["eol_info"] ?: files["pre_eol_info"])?.first())
            if (reserve in 1..3) out += states(Metrics.STORAGE_RESERVE, "device.storage.reserve.state", RESERVE_STATES, setOf(RESERVE_STATES[reserve!! - 1]))
            return out
        }

        private fun hex(text: String?): Int? = text?.removePrefix("0x")?.toIntOrNull(16)
    }
}

/** Temperature of every thermal zone of the kernel. Most phones have more of them than Android shows. */
class ThermalZonesCollector(private val shell: Shell) : Collector {
    override val name = "thermal_zones"

    override fun collect(): List<Reading> = shell.read(ShellCommand.THERMAL_ZONES, ::map)

    companion object {
        /** Drivers use values far outside, for example -274 °C, for a sensor that is off or missing. */
        private val POSSIBLE = -100.0..200.0

        fun map(lines: Sequence<String>): List<Reading> =
            systemFiles(lines, "/sys/class/thermal/").mapNotNull { (zone, files) ->
                val sensor = files["type"] ?: return@mapNotNull null
                val celsius = files["temp"]?.toLongOrNull()?.let { it / 1000.0 }?.takeIf { it in POSSIBLE } ?: return@mapNotNull null
                // Two zones can have the same type, so the number is needed too.
                Reading(
                    Metrics.THERMAL_ZONE_TEMPERATURE, celsius,
                    mapOf("device.thermal.sensor" to sensor, "device.thermal.zone" to zone.removePrefix("thermal_zone")),
                )
            }
    }
}

/** Voltage, current and type of each power source that is connected, from the drivers of the charger. */
class ChargerCollector(private val shell: Shell) : Collector {
    override val name = "charger"

    override fun collect(): List<Reading> = shell.read(ShellCommand.CHARGER, ::map)

    companion object {
        /** The battery and its gauge; the collector `battery` is for them. */
        private val NOT_A_SOURCE = setOf("Battery", "BMS")
        private const val UNKNOWN = "Unknown"
        private val SELECTED = Regex("""\[(.+?)]""")

        fun map(lines: Sequence<String>): List<Reading> =
            systemFiles(lines, "/sys/class/power_supply/").flatMap { (name, files) ->
                val type = files["type"]
                // Without `online` it is not a source, but for example a second gauge of the battery.
                if (type == null || type in NOT_A_SOURCE || (files["online"] ?: "0") == "0") return@flatMap emptyList()
                // Qualcomm: `type` is always USB_PD, and `real_type` is the type in use.
                val used = usbType(files["usb_type"]) ?: files["real_type"]?.takeIf { it != UNKNOWN } ?: type
                val attributes = mapOf("device.charger.name" to name, "device.charger.type" to used)
                listOfNotNull(
                    files["voltage_now"]?.toLongOrNull()?.let { Reading(Metrics.CHARGER_VOLTAGE, volts(it), attributes) },
                    // The kernel has microamperes.
                    (files["current_now"] ?: files["input_current_now"])?.toLongOrNull()?.let { Reading(Metrics.CHARGER_CURRENT, it / 1e6, attributes) },
                )
            }

        /** The kernel has microvolts, but some drivers give millivolts: no source has less than 0.1 V. */
        private fun volts(value: Long): Double = if (value < 100_000) value / 1e3 else value / 1e6

        /** `Unknown SDP [DCP] CDP`: DCP. Some drivers have only the type itself. */
        private fun usbType(text: String?): String? =
            (text?.let { SELECTED.find(it)?.groupValues?.get(1) } ?: text?.takeIf { ' ' !in it })?.takeIf { it != UNKNOWN }
    }
}

/** Values by name and file, from the lines `[dir]NAME/FILE:VALUE`. A name can hold a colon. */
private fun systemFiles(lines: Sequence<String>, dir: String): Map<String, Map<String, String>> {
    val out = mutableMapOf<String, MutableMap<String, String>>()
    for (line in lines) {
        if (!line.startsWith(dir)) continue
        val file = line.removePrefix(dir).substringAfter('/', "")
        if (':' !in file) continue
        out.getOrPut(line.removePrefix(dir).substringBefore('/')) { mutableMapOf() }[file.substringBefore(':')] = file.substringAfter(':').trim()
    }
    return out
}
