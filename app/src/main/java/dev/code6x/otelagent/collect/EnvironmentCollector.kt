package dev.code6x.otelagent.collect

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The sensors for what is around the phone. [possible]: a sensor that is not ready can give any number, for
 * example -1e30. [scale]: from the unit of Android to the unit of the metric.
 */
enum class EnvironmentSensor(val type: Int, val def: MetricDef, val possible: ClosedFloatingPointRange<Float>, val scale: Double = 1.0) {
    LIGHT(Sensor.TYPE_LIGHT, Metrics.ENVIRONMENT_ILLUMINANCE, 0f..1_000_000f),
    PRESSURE(Sensor.TYPE_PRESSURE, Metrics.ENVIRONMENT_PRESSURE, 200f..1300f),
    TEMPERATURE(Sensor.TYPE_AMBIENT_TEMPERATURE, Metrics.ENVIRONMENT_TEMPERATURE, -90f..100f),
    HUMIDITY(Sensor.TYPE_RELATIVE_HUMIDITY, Metrics.ENVIRONMENT_HUMIDITY, 0f..100f, scale = 0.01),
}

/** Light, air pressure, temperature and humidity. Each sensor is on only until its first value. */
class EnvironmentCollector(private val context: Context) : Collector {
    override val name = NAME

    private val manager: SensorManager? by lazy { context.getSystemService(SensorManager::class.java) }
    private val round = SensorRound(Sensors(), SystemClock::elapsedRealtime)

    /** Without it the CPU can fall asleep before the sensors are off again, and they would stay on until it wakes. */
    private val lock by lazy {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "otelagent:sensors").apply { setReferenceCounted(false) }
    }

    override fun collect(): List<Reading> {
        val there = EnvironmentSensor.entries.filter { sensor(it) != null }
        if (there.isEmpty()) throw NotAvailable("this phone has none of the sensors for light, air pressure, temperature and humidity")
        lock.acquire(LIMIT_MS + 5000)
        val values = try {
            round.read(there, LIMIT_MS)
        } finally {
            if (lock.isHeld) lock.release()
        }
        if (values.isEmpty()) throw NotAvailable("no sensor gave a value")
        return readings(values)
    }

    override fun configChanged() = round.forget()

    private fun sensor(s: EnvironmentSensor): Sensor? = manager?.getDefaultSensor(s.type)

    /** One listener for all. Its values come on the main thread. */
    private inner class Sensors : SensorRound.Switch, SensorEventListener {
        private val main by lazy { Handler(Looper.getMainLooper()) }

        // Not slower: with the normal rate, some sensors may take almost a second for the first value.
        override fun on(sensor: EnvironmentSensor): Boolean =
            manager?.registerListener(this, sensor(sensor), SensorManager.SENSOR_DELAY_GAME, main) == true

        override fun off(sensor: EnvironmentSensor) {
            manager?.unregisterListener(this, sensor(sensor) ?: return)
        }

        override fun onSensorChanged(event: SensorEvent) {
            val s = EnvironmentSensor.entries.firstOrNull { it.type == event.sensor.type } ?: return
            event.values.firstOrNull()?.let { round.got(s, it) }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    companion object {
        const val NAME = "environment"

        /** The other collectors wait for this one: so not long. */
        const val LIMIT_MS = 1000L

        fun readings(values: Map<EnvironmentSensor, Float>): List<Reading> = values.map { (s, v) -> Reading(s.def, v * s.scale) }
    }
}

/** Turns sensors on, waits for one value of each, and turns them off. No Android calls here, so that unit tests can check it. */
class SensorRound(private val switch: Switch, private val clock: () -> Long) {
    interface Switch {
        /** False: this sensor cannot be turned on. */
        fun on(sensor: EnvironmentSensor): Boolean
        fun off(sensor: EnvironmentSensor)
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val waiting = mutableSetOf<EnvironmentSensor>()
    private val values = sortedMapOf<EnvironmentSensor, Float>()

    /** How many readings in a row had no value. */
    private val silent = HashMap<EnvironmentSensor, Int>()
    private val askedMs = HashMap<EnvironmentSensor, Long>()

    /** The values of the [sensors] that answer in [limitMs]. On return all are off. */
    fun read(sensors: List<EnvironmentSensor>, limitMs: Long): Map<EnvironmentSensor, Float> {
        val asked = sensors.filter { asks(it) }
        lock.withLock {
            values.clear()
            waiting.clear()
            waiting += asked
        }
        val on = asked.toMutableSet()
        try {
            for (s in asked) if (!switch.on(s)) lock.withLock { waiting -= s }
            var left = TimeUnit.MILLISECONDS.toNanos(limitMs)
            while (left > 0 && on.isNotEmpty()) {
                val done = lock.withLock {
                    while (left > 0 && waiting.containsAll(on)) left = changed.awaitNanos(left)
                    on - waiting
                }
                // At once: the others may need longer.
                for (s in done) {
                    switch.off(s)
                    on -= s
                }
            }
        } finally {
            // Also after a fault: a sensor that stays on uses the battery for nothing.
            on.forEach { switch.off(it) }
        }
        val out = lock.withLock {
            waiting.clear()
            values.toSortedMap()
        }
        for (s in asked) {
            silent[s] = if (s in out) 0 else (silent[s] ?: 0) + 1
            askedMs[s] = clock()
        }
        return out
    }

    /** A sensor gave a [value], on any thread. */
    fun got(sensor: EnvironmentSensor, value: Float) = lock.withLock {
        if (sensor in waiting && value in sensor.possible) {
            values[sensor] = value
            waiting -= sensor
            changed.signalAll()
        }
    }

    /** All sensors are asked again at the next reading. */
    fun forget() = silent.clear()

    /** Some phones list a sensor that never answers. The wait for it would keep the CPU awake for a second at each reading. */
    private fun asks(sensor: EnvironmentSensor): Boolean =
        (silent[sensor] ?: 0) < SILENT || clock() - (askedMs[sensor] ?: 0) >= RETRY_MS

    companion object {
        const val SILENT = 3
        const val RETRY_MS = 3_600_000L
    }
}
