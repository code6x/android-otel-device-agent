package dev.code6x.otelagent.collect

/** One metric: name, unit (UCUM, as OpenTelemetry uses) and description. */
data class MetricDef(val name: String, val unit: String, val description: String)

/**
 * One value read by a collector: a gauge, or with [startMs] (Unix ms) a counter:
 * a running total since that time (a cumulative, monotonic sum).
 */
data class Reading(
    val def: MetricDef,
    val value: Double,
    val attributes: Map<String, String> = emptyMap(),
    val startMs: Long? = null,
)

/** Every metric the app sends. docs/metrics.md lists them all. */
object Metrics {
    // battery
    val BATTERY_CHARGE = MetricDef("hw.battery.charge", "1", "Battery level, 0 to 1")
    val BATTERY_VOLTAGE = MetricDef("device.battery.voltage", "V", "Battery voltage")
    val BATTERY_TEMPERATURE = MetricDef("device.battery.temperature", "Cel", "Battery temperature")
    val BATTERY_CURRENT = MetricDef("device.battery.current", "A", "Battery current; positive is into the battery on most phones")
    val BATTERY_CHARGE_COUNTER = MetricDef("device.battery.charge_counter", "A.h", "Remaining battery charge")
    val BATTERY_CAPACITY = MetricDef("device.battery.capacity", "A.h", "Charge the full battery can hold, as Android learned it from the battery hardware")
    val BATTERY_CYCLES = MetricDef("device.battery.cycle_count", "{cycle}", "Battery charge cycles (Android 14+)")
    val BATTERY_TIME_LEFT = MetricDef("hw.battery.time_left", "s", "Time left until the battery is full; only while it charges (Android 9+)")
    val BATTERY_STATUS = MetricDef("device.battery.status", "1", "1 for the current battery status, 0 for the others")
    val BATTERY_PLUG = MetricDef("device.battery.plug", "1", "1 for the current power source, 0 for the others")
    val BATTERY_HEALTH = MetricDef("device.battery.health", "1", "1 for the current battery health, 0 for the others")

    // power
    val SCREEN_ON = MetricDef("device.screen.on", "1", "1 when the screen is on")
    val POWER_SAVE = MetricDef("device.power.save_mode", "1", "1 when battery saver is on")
    val IDLE = MetricDef("device.power.idle", "1", "1 when the device is in idle (Doze) mode")

    // boot
    val UPTIME = MetricDef("system.uptime", "s", "Time since boot, deep sleep included")
    val BOOT_COUNT = MetricDef("device.boot.count", "{boot}", "Boots since the phone was set up")
    val BOOT_TIME = MetricDef("device.boot.time", "s", "Time of the last boot, Unix seconds")

    // network
    val NETWORK_CONNECTED = MetricDef("device.network.connected", "1", "1 when there is an active network")
    val NETWORK_TYPE = MetricDef("device.network.type", "1", "1 for each transport of the active network, 0 for the others")
    val WIFI_CONNECTED = MetricDef("device.wifi.connected", "1", "1 when Wi-Fi is connected")
    val WIFI_RSSI = MetricDef("device.wifi.rssi", "dBm", "Wi-Fi signal strength")
    val WIFI_LINK_SPEED = MetricDef("device.wifi.link_speed", "Mbit/s", "Wi-Fi link speed")
    val MOBILE_SIGNAL = MetricDef("device.mobile.signal_strength", "dBm", "Mobile signal strength by radio type, of the SIM set for mobile data (Android 10+)")
    val NETWORK_IO = MetricDef("system.network.io", "By", "Bytes since boot by network interface; a counter (Android 12+)")

    val APP_NETWORK_IO = MetricDef("device.app.network.io", "By", "Bytes transferred by an app in a completed network usage window")
    val APP_NETWORK_ENABLED = MetricDef("device.agent.app_network.enabled", "1", "1 when app network usage is available; 0 without Usage access")

    // device
    val MEMORY_LIMIT = MetricDef("system.memory.limit", "By", "Total RAM")
    val MEMORY_USAGE = MetricDef("system.memory.usage", "By", "RAM by state: free (available to apps) and used")
    val MEMORY_LOW = MetricDef("device.memory.low", "1", "1 when the system is low on memory")
    val FS_LIMIT = MetricDef("system.filesystem.limit", "By", "Total size of the file system")
    val FS_USAGE = MetricDef("system.filesystem.usage", "By", "File system space by state: free and used")

    // thermal
    val THERMAL_STATUS = MetricDef("device.thermal.status", "1", "Thermal status: 0 none, 1 light, 2 moderate, 3 severe, 4 critical, 5 emergency, 6 shutdown")
    val THERMAL_HEADROOM = MetricDef("device.thermal.headroom", "1", "Thermal headroom; 1.0 is where severe throttling starts")

    // location (off by default)
    val LOCATION_LATITUDE = MetricDef("device.location.latitude", "deg", "Latitude of the newest known position (WGS 84)")
    val LOCATION_LONGITUDE = MetricDef("device.location.longitude", "deg", "Longitude of the newest known position (WGS 84)")
    val LOCATION_TIME = MetricDef("device.location.time", "s", "When this position was measured, Unix seconds")
    val LOCATION_ACCURACY = MetricDef("device.location.accuracy", "m", "The phone is within this distance of the position with a probability of 68 %")
    val LOCATION_ALTITUDE = MetricDef("device.location.altitude", "m", "Altitude above the WGS 84 ellipsoid (not above sea level)")
    val LOCATION_SPEED = MetricDef("device.location.speed", "m/s", "Speed at the time of the position")
    val LOCATION_BEARING = MetricDef("device.location.bearing", "deg", "Direction of the movement, 0 to 360, 0 is north")

    // environment
    val ENVIRONMENT_ILLUMINANCE = MetricDef("device.environment.illuminance", "lx", "Light at the front of the phone")
    val ENVIRONMENT_PRESSURE = MetricDef("device.environment.pressure", "hPa", "Air pressure at the place of the phone (not at sea level)")
    val ENVIRONMENT_TEMPERATURE = MetricDef("device.environment.temperature", "Cel", "Temperature of the air around the phone")
    val ENVIRONMENT_HUMIDITY = MetricDef("device.environment.humidity", "1", "Relative humidity of the air, 0 to 1")

    // motion
    val MOTION_COUNT = MetricDef("device.motion.count", "{move}", "How often the phone was moved")

    // shell collectors (off by default)
    val APP_RUNNING = MetricDef("device.app.running", "1", "1 when the app (package) has a running process")
    val BOOT_REASON = MetricDef("device.boot.reason", "1", "Always 1; the attributes hold the boot and last shutdown reason")
    val THERMAL_TEMPERATURE = MetricDef("device.thermal.temperature", "Cel", "Temperature of each thermal sensor")
    val APP_EXITS = MetricDef("device.app.exits", "{exit}", "How often a process of the app (package) ended, by reason; a counter (Android 11+)")
    val APP_CPU_TIME = MetricDef("device.app.cpu.time", "s", "CPU time of all processes of the app (package); a counter")
    val APP_MEMORY_USAGE = MetricDef("device.app.memory.usage", "By", "RAM of all processes of the app (package), with the parts shared with other processes")
    val APP_BATTERY_USAGE = MetricDef("device.app.battery.usage", "A.h", "Battery charge the app (package) used since Android last reset its battery statistics; an estimate of Android")

    // collectors that need root (off by default)
    val STORAGE_LIFE_USED = MetricDef("device.storage.life_used", "1", "Used part of the expected life time of the storage chip, in steps of 0.1; 1.1 is more than expected")
    val STORAGE_RESERVE = MetricDef("device.storage.reserve", "1", "1 for the current state of the reserved blocks of the storage chip, 0 for the others")
    val THERMAL_ZONE_TEMPERATURE = MetricDef("device.thermal.zone.temperature", "Cel", "Temperature of each thermal zone of the kernel")
    val CHARGER_VOLTAGE = MetricDef("device.charger.voltage", "V", "Voltage of each connected power source")
    val CHARGER_CURRENT = MetricDef("device.charger.current", "A", "Current of each connected power source")

    // the agent itself (sent with every reading)
    val AGENT_START_TIME = MetricDef("device.agent.start_time", "s", "Start time of the app process, Unix seconds; a new value is a new process")
    val AGENT_QUEUE_SIZE = MetricDef("device.agent.queue.size", "By", "Bytes waiting in the disk queue")
    val AGENT_QUEUE_DROPPED = MetricDef("device.agent.queue.dropped", "{file}", "Queue files dropped (size cap, max age, or refused by the receiver) since the service started")
    val AGENT_COLLECTOR_FAILURES = MetricDef("device.agent.collector.failures", "{failure}", "Readings of each collector that failed; a counter")
    val AGENT_SEND_FAILURES = MetricDef("device.agent.send.failures", "{failure}", "Sends that failed, by kind; a counter")
    val AGENT_LAST_SEND = MetricDef("device.agent.send.last_success", "s", "Time of the last send of metrics that the receiver took, Unix seconds")
    val AGENT_WAKE = MetricDef("device.agent.wake", "1", "1 when the timer wakes the CPU for readings (wake_policy)")
    val AGENT_BATTERY_SAVE = MetricDef("device.agent.battery_save", "1", "1 when battery save mode is on: longer intervals (battery_save)")
    val AGENT_BATTERY_SAVE_REASON = MetricDef("device.agent.battery_save.reason", "1", "1 for the reason why battery save mode is on, 0 for the others; all are 0 while it is off")
    val AGENT_SHIZUKU = MetricDef("device.agent.shizuku", "1", "1 for the current Shizuku state, 0 for the others; sent when a shell collector uses Shizuku")
    val AGENT_SHELL = MetricDef("device.agent.shell", "1", "1 for the way the shell collectors use, or why root is not used, 0 for the others; sent when a shell collector is on and shell.access is root or auto")

    val ALL = listOf(
        BATTERY_CHARGE, BATTERY_VOLTAGE, BATTERY_TEMPERATURE, BATTERY_CURRENT, BATTERY_CHARGE_COUNTER,
        BATTERY_CAPACITY, BATTERY_CYCLES, BATTERY_TIME_LEFT, BATTERY_STATUS, BATTERY_PLUG, BATTERY_HEALTH,
        SCREEN_ON, POWER_SAVE, IDLE,
        UPTIME, BOOT_COUNT, BOOT_TIME,
        NETWORK_CONNECTED, NETWORK_TYPE, WIFI_CONNECTED, WIFI_RSSI, WIFI_LINK_SPEED,
        MOBILE_SIGNAL, NETWORK_IO,
        APP_NETWORK_IO, APP_NETWORK_ENABLED,
        MEMORY_LIMIT, MEMORY_USAGE, MEMORY_LOW, FS_LIMIT, FS_USAGE,
        THERMAL_STATUS, THERMAL_HEADROOM,
        LOCATION_LATITUDE, LOCATION_LONGITUDE, LOCATION_TIME, LOCATION_ACCURACY, LOCATION_ALTITUDE, LOCATION_SPEED, LOCATION_BEARING,
        ENVIRONMENT_ILLUMINANCE, ENVIRONMENT_PRESSURE, ENVIRONMENT_TEMPERATURE, ENVIRONMENT_HUMIDITY, MOTION_COUNT,
        APP_RUNNING, BOOT_REASON, THERMAL_TEMPERATURE, APP_EXITS,
        APP_CPU_TIME, APP_MEMORY_USAGE, APP_BATTERY_USAGE,
        STORAGE_LIFE_USED, STORAGE_RESERVE, THERMAL_ZONE_TEMPERATURE, CHARGER_VOLTAGE, CHARGER_CURRENT,
        AGENT_START_TIME, AGENT_QUEUE_SIZE, AGENT_QUEUE_DROPPED,
        AGENT_COLLECTOR_FAILURES, AGENT_SEND_FAILURES, AGENT_LAST_SEND, AGENT_WAKE, AGENT_BATTERY_SAVE, AGENT_BATTERY_SAVE_REASON, AGENT_SHIZUKU, AGENT_SHELL,
    )
}

internal fun flag(b: Boolean) = if (b) 1.0 else 0.0

/** A state metric: one point per possible state, 1 for the current one, 0 for the others. */
internal fun states(def: MetricDef, attr: String, all: List<String>, current: Set<String>): List<Reading> =
    all.map { Reading(def, flag(it in current), mapOf(attr to it)) }
