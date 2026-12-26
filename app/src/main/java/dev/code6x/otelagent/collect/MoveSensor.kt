package dev.code6x.otelagent.collect

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.PowerManager

/**
 * Android's sensor for significant motion: the person with the phone walks or drives away. It needs little power and
 * no permission, and it wakes a phone that sleeps. It reports one move; for the next one it must be armed again.
 * All on the thread of [handler], also [onMove].
 */
class MoveSensor(context: Context, private val handler: Handler, private val onMove: () -> Unit) {
    private val manager: SensorManager? by lazy { context.getSystemService(SensorManager::class.java) }
    private val sensor: Sensor? by lazy { manager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }
    private val lock by lazy {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "otelagent:move").apply { setReferenceCounted(false) }
    }
    private var armed = false
    private var used = false

    private val listener = object : TriggerEventListener() {
        /** On the main thread. The system keeps the CPU awake only until this returns. */
        override fun onTrigger(event: TriggerEvent?) {
            lock.acquire(10_000)
            val posted = handler.post {
                armed = false
                onMove()
                if (lock.isHeld) lock.release()
            }
            if (!posted) lock.release()
        }
    }

    /** Not every phone has this sensor. */
    val exists: Boolean get() = sensor != null

    fun arm() {
        val s = sensor ?: return
        used = true
        if (!armed) armed = manager?.requestTriggerSensor(listener, s) == true
    }

    fun disarm() {
        // Not only when armed: a move that is still on its way here may have come before the last arm().
        if (!used) return
        armed = false
        manager?.cancelTriggerSensor(listener, sensor)
    }
}
