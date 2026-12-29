package dev.code6x.otelagent.collect

import android.content.Context
import android.os.Handler
import dev.code6x.otelagent.config.AgentConfig
import java.io.IOException

/** One OTLP log record a collector wants sent. [timeMs] is the time of the event. */
data class LogEntry(val event: String, val body: String, val attributes: Map<String, String>, val timeMs: Long)

/** A collector cannot read now, and that is no fault: the text says what is missing. */
open class NotAvailable(text: String) : IOException("not available: $text")

/** A group of readings that can be turned on or off, with its own interval. */
interface Collector {
    val name: String
    fun collect(): List<Reading>

    /** Log records made by the last [collect]; each is returned once. */
    fun takeLogs(): List<LogEntry> = emptyList()

    /** There is a new config, or battery save mode started or ended: something that still runs may have to stop. */
    fun configChanged() = Unit

    /** The service ends. */
    fun close() = Unit
}

object Collectors {
    /**
     * [config] gives the config in use at each reading. [handler] is the thread of the readings;
     * [readAgain] there: this collector has something new before its next reading.
     */
    fun create(context: Context, shell: Shell, handler: Handler, readAgain: (String) -> Unit, config: () -> AgentConfig): List<Collector> {
        val c = context.applicationContext
        return listOf(
            BatteryCollector(c) { config().batteryCurrentUnit },
            PowerCollector(c),
            BootCollector(c),
            NetworkCollector(c),
            DeviceCollector(c),
            ThermalCollector(c),
            LocationCollector(c, handler, { config().let { if (it.collector(LocationCollector.NAME).enabled) it.location else null } }) { readAgain(LocationCollector.NAME) },
            EnvironmentCollector(c),
            MotionCollector(c, handler, { config().collector(MotionCollector.NAME).intervalSeconds }) { readAgain(MotionCollector.NAME) },
            AppsCollector(shell) { config().packages("apps") },
            BootReasonCollector(c, shell),
            BatteryStatsCollector(c, shell) { config().collector("batterystats").intervalSeconds },
            ThermalSensorsCollector(shell),
            AppExitsCollector(c.getSharedPreferences(AppExitsCollector.NAME, Context.MODE_PRIVATE), shell) { config().packages(AppExitsCollector.NAME) },
            AppUsageCollector(shell) { config().packages(AppUsageCollector.NAME) },
            AppBatteryCollector(shell) { config().packages(AppBatteryCollector.NAME) },
            BatteryCapacityCollector(shell),
            StorageHealthCollector(shell),
            ThermalZonesCollector(shell),
            ChargerCollector(shell),
        )
    }
}
