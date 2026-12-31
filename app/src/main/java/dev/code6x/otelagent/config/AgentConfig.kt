package dev.code6x.otelagent.config

import dev.code6x.otelagent.collect.AppNetworkHistory
import dev.code6x.otelagent.collect.EnvironmentCollector
import dev.code6x.otelagent.collect.LocationCollector
import dev.code6x.otelagent.collect.MotionCollector
import java.time.LocalDate

/** When the timer may wake the CPU for a reading. See the README for what each value costs. */
enum class WakePolicy(val key: String) {
    NEVER("never"),
    WHEN_CHARGING("when_charging"),
    ALWAYS("always"),
    ;

    /** True when this policy wakes the CPU, given whether the phone is on a charger. */
    fun wakes(charging: Boolean): Boolean = when (this) {
        NEVER -> false
        WHEN_CHARGING -> charging
        ALWAYS -> true
    }

    companion object {
        fun parse(key: String): WakePolicy? = entries.firstOrNull { it.key == key }
    }
}

/** When battery save mode is on: by itself (`auto`: Battery Saver or a low battery), never or always. */
enum class SavePolicy(val key: String) {
    AUTO("auto"),
    NEVER("never"),
    ALWAYS("always"),
    ;

    companion object {
        fun parse(key: String): SavePolicy? = entries.firstOrNull { it.key == key }
    }
}

/** How the body of a request is compressed. The names are the ones of OpenTelemetry. */
enum class Compression(val key: String) {
    NONE("none"),
    GZIP("gzip"),
    ;

    companion object {
        fun parse(key: String): Compression? = entries.firstOrNull { it.key == key }
    }
}

/** How the shell collectors run their commands. Only the local config can set it. */
enum class ShellAccess(val key: String, val text: String) {
    SHIZUKU("shizuku", "through Shizuku (default)"),
    ROOT("root", "as root, with su"),
    AUTO("auto", "as root when it is given, else through Shizuku"),
    ;

    companion object {
        fun parse(key: String): ShellAccess? = entries.firstOrNull { it.key == key }
    }
}

/** Where a position comes from: only from what others asked for, or also from requests of the app itself. */
enum class LocationMode(val key: String) {
    PASSIVE("passive"),
    ACTIVE("active"),
    ;

    companion object {
        fun parse(key: String): LocationMode? = entries.firstOrNull { it.key == key }
    }
}

/** The collector `location`. `active` asks for a position when the newest one is older than [maxAgeSeconds]. */
data class LocationConfig(
    val mode: LocationMode = LocationMode.PASSIVE,
    val maxAgeSeconds: Int = 900,
    /** The same after a move of the phone: shorter. 0: a move changes nothing. */
    val moveMaxAgeSeconds: Int = 0,
    /** A new position nearer than this to the last one keeps the place of the last one. 0: off. */
    val minDistanceMetres: Int = 0,
    /** The `precision` is `precise` (GPS too) and not `approximate`. */
    val precise: Boolean = false,
)

/** What the app does when there is a newer version of itself. */
enum class UpdateMode(val key: String) {
    OFF("off"),
    NOTIFY("notify"),
    INSTALL("install"),
    ;

    companion object {
        fun parse(key: String): UpdateMode? = entries.firstOrNull { it.key == key }
    }
}

/** The self-update from GitHub. With [metered] it also uses a metered network. */
data class SelfUpdateConfig(
    val mode: UpdateMode = UpdateMode.OFF,
    val intervalSeconds: Int = 86400,
    val metered: Boolean = false,
)

/** Unit of the raw BATTERY_PROPERTY_CURRENT_NOW value. Android says µA; some phones give mA. */
enum class CurrentUnit(val key: String) {
    AUTO("auto"),
    MICRO_A("uA"),
    MILLI_A("mA"),
    ;

    companion object {
        fun parse(key: String): CurrentUnit? = entries.firstOrNull { it.key == key }
    }
}

data class ExporterConfig(
    /** Full URL of the OTLP/HTTP metrics endpoint. Empty: data stays in the queue. */
    val endpoint: String,
    /** Full URL of the OTLP/HTTP logs endpoint (boot records). Empty: no log records. */
    val logsEndpoint: String,
    val protocol: String,
    val headers: Map<String, String>,
    val timeoutSeconds: Int,
    val compression: Compression = Compression.NONE,
)

data class CollectorConfig(val enabled: Boolean, val intervalSeconds: Int)

/** Battery save mode. While it is on, [intervalSeconds] is the shortest interval and [wakePolicy] is used. */
data class BatterySaveConfig(
    val policy: SavePolicy,
    /** Percent; at or below it `auto` turns the mode on. 0: only Android's Battery Saver counts. */
    val level: Int,
    val intervalSeconds: Int,
    val wakePolicy: WakePolicy,
)

data class BufferConfig(val maxBytes: Long, val maxAgeSeconds: Long)

/** The OpAMP server. The client runs only when enabled and the endpoint is set. */
data class OpampConfig(
    val enabled: Boolean,
    val endpoint: String,
    val headers: Map<String, String> = emptyMap(),
    /** Only for a server with `http(s)://`. In use is [AgentConfig.opampPollSeconds]. */
    val pollIntervalSeconds: Int = 30,
) {
    val on: Boolean get() = enabled && endpoint.isNotEmpty()

    /** Seconds between two pings on a WebSocket; 0: none. On battery each ping would keep the radio busy. */
    fun pingSeconds(charging: Boolean): Int = if (charging && endpoint.startsWith("ws")) PING_SECONDS else 0

    private companion object {
        /** A dead connection is found after two of these, and opened again 30 seconds later. */
        const val PING_SECONDS = 20
    }
}

data class AgentConfig(
    val exporter: ExporterConfig,
    val deviceId: String,
    val attributes: Map<String, String>,
    val collectors: Map<String, CollectorConfig>,
    val buffer: BufferConfig,
    val wakePolicy: WakePolicy,
    val batterySave: BatterySaveConfig,
    val batteryCurrentUnit: CurrentUnit = CurrentUnit.AUTO,
    /** `collectors > NAME > packages`, by collector name: the packages it looks for. */
    val packages: Map<String, List<String>> = emptyMap(),
    val opamp: OpampConfig = OpampConfig(enabled = true, endpoint = ""),
    val appNetworkBackfillStart: LocalDate? = null,
    val shellAccess: ShellAccess = ShellAccess.SHIZUKU,
    val location: LocationConfig = LocationConfig(),
    val selfUpdate: SelfUpdateConfig = SelfUpdateConfig(),
) {
    fun collector(name: String): CollectorConfig =
        collectors[name] ?: CollectorConfig(enabled = false, intervalSeconds = DEFAULT_INTERVAL)

    fun packages(collector: String): List<String> = packages[collector].orEmpty()

    /** What is in effect while battery save mode is on. */
    fun inSaveMode(): AgentConfig = copy(
        collectors = collectors.mapValues { (_, c) -> c.copy(intervalSeconds = maxOf(c.intervalSeconds, batterySave.intervalSeconds)) },
        wakePolicy = batterySave.wakePolicy,
        // A position from others is still free.
        location = location.copy(mode = LocationMode.PASSIVE),
    )

    /**
     * Seconds from a message to the OpAMP server to the next poll. Each export sends a message too, so in battery
     * save mode ([saving]) the poll is so late that the export comes first. When nothing is exported, only a poll
     * can bring a new config: then it is not later than [MAX_LONE_POLL].
     */
    fun opampPollSeconds(saving: Boolean): Int = when {
        exporter.endpoint.isEmpty() || collectors.values.none { it.enabled } -> minOf(opamp.pollIntervalSeconds, MAX_LONE_POLL)
        saving -> ConfigLoader.MAX_INTERVAL
        else -> opamp.pollIntervalSeconds
    }

    /** True when the timer may wake the CPU at some time, in save mode or outside it. */
    val mayWake: Boolean
        get() = wakePolicy != WakePolicy.NEVER ||
            batterySave.policy != SavePolicy.NEVER && batterySave.wakePolicy != WakePolicy.NEVER

    companion object {
        const val DEFAULT_INTERVAL = 60
        private const val MAX_LONE_POLL = 900
        /** Collectors that run shell commands, see [ShellAccess]. All are off by default. */
        val SHELL_COLLECTORS = listOf(
            "apps", "boot_reason", "batterystats", "thermal_sensors", "app_exits", "app_usage", "app_battery", "battery_capacity",
            // only with root
            "storage_health", "thermal_zones", "charger",
        )
        /** Those with a list of packages. */
        val PACKAGE_COLLECTORS = listOf("apps", "app_exits", "app_usage", "app_battery")
        val COLLECTORS = listOf(
            "battery", "power", "boot", "network", "device", "thermal", AppNetworkHistory.NAME,
            LocationCollector.NAME, EnvironmentCollector.NAME, MotionCollector.NAME,
        ) + SHELL_COLLECTORS
    }
}

class ConfigException(message: String) : Exception(message)
