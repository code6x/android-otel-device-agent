package dev.code6x.otelagent.collect

import android.app.AlarmManager
import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.Log

/**
 * Counts how often the phone was moved, with [MoveSensor]. A move is sent at once, also when the phone sleeps.
 * [intervalSeconds] is the interval in use. All on the thread of [handler].
 */
class MotionCollector(
    private val context: Context,
    private val handler: Handler,
    private val intervalSeconds: () -> Int,
    private val onMove: () -> Unit,
) : Collector {
    override val name = NAME

    private var startMs: Long? = null
    private var count = 0
    private val sensor = MoveSensor(context, handler) {
        Log.i(TAG, "motion: the phone was moved")
        count++
        rest.moved(SystemClock.elapsedRealtime())
        onMove()
    }
    private val alarms by lazy { context.getSystemService(AlarmManager::class.java) }
    private val alarm = AlarmManager.OnAlarmListener {
        try {
            rest.alarm()
        } catch (e: RuntimeException) {
            Log.w(TAG, "motion: ${e.javaClass.simpleName}")
        }
    }
    private val rest: MotionRest = MotionRest(object : MotionRest.Hands {
        override fun arm() = sensor.arm()
        override fun disarm() = sensor.disarm()

        // Not exact, so it needs no permission: it does not matter if the rest is longer.
        override fun setAlarm(at: Long) = alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, "otelagent:motion", alarm, handler)
        override fun stopAlarm() = alarms.cancel(alarm)
    })

    override fun collect(): List<Reading> {
        if (!sensor.exists) throw NotAvailable("this phone has no sensor for significant motion")
        rest.reading(SystemClock.elapsedRealtime(), intervalSeconds())
        // When the clock was set back, a start in the future would look like a new counter each time.
        val now = System.currentTimeMillis()
        startMs = minOf(startMs ?: now, now)
        return listOf(Reading(Metrics.MOTION_COUNT, count.toDouble(), startMs = startMs))
    }

    /** The next reading starts it again, with the interval that is then in use. */
    override fun configChanged() = rest.off()

    override fun close() = rest.close()

    companion object {
        const val NAME = "motion"
        private const val TAG = "OtelAgent"
    }
}

/**
 * When the sensor is on. After a move it rests for the interval, and a minute at least: on the way it would else report a
 * move, and wake the phone, every few seconds. No Android calls here, so that unit tests can check it.
 */
class MotionRest(private val hands: Hands) {
    interface Hands {
        fun arm()
        fun disarm()
        fun setAlarm(at: Long)
        fun stopAlarm()
    }

    private var movedMs: Long? = null
    private var alarmSet = false
    private var closed = false

    /** The sensor reported a move, and is off now. */
    fun moved(now: Long) {
        movedMs = now
    }

    /** At each reading, also the one that a move starts. */
    fun reading(now: Long, intervalSeconds: Int) {
        if (closed) return
        val until = movedMs?.let { it + maxOf(REST_MS, intervalSeconds * 1000L) } ?: 0
        if (now >= until) {
            stopAlarm()
            hands.arm()
        } else if (!alarmSet) {
            alarmSet = true
            hands.setAlarm(until)
        }
    }

    /** The rest is over. An alarm that was on its way here when it was stopped does not count. */
    fun alarm() {
        if (!alarmSet) return
        alarmSet = false
        hands.arm()
    }

    fun off() {
        stopAlarm()
        hands.disarm()
    }

    fun close() {
        closed = true
        off()
    }

    private fun stopAlarm() {
        if (alarmSet) hands.stopAlarm()
        alarmSet = false
    }

    private companion object {
        const val REST_MS = 60_000L
    }
}
