package dev.code6x.otelagent

/**
 * A device without a battery for its clock starts with an old date, until it gets the time from the network or from GPS.
 * Values with that date would be lost, so the first reading waits until the clock is not before [notBeforeMs]: the last
 * install or update of the app. It waits until [maxWaitMs] after the start of the device at most, because some devices
 * never get the right time.
 */
class ClockGate(val notBeforeMs: Long, private val maxWaitMs: Long = 600_000) {
    enum class State { WAIT, RIGHT, GAVE_UP }

    var state: State? = null
        private set

    /** [elapsedMs]: since the start of the device. After the first answer that is not [State.WAIT] it stays the same: a later change of the clock does not stop the readings. */
    fun check(wallMs: Long, elapsedMs: Long): State {
        val s = state
        if (s != null && s != State.WAIT) return s
        return when {
            wallMs >= notBeforeMs -> State.RIGHT
            elapsedMs >= maxWaitMs -> State.GAVE_UP
            else -> State.WAIT
        }.also { state = it }
    }
}
