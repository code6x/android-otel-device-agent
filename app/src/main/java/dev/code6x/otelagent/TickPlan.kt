package dev.code6x.otelagent

/**
 * Which collectors read on a tick, and when the next tick is. Each collector has its own
 * interval; one timer runs to the next due time. Times are elapsedRealtime milliseconds.
 */
class TickPlan {
    private val nextDue = HashMap<String, Long>()
    private var plugDue: Long? = null
    private var plugReadAt: Long? = null

    /** True until the reading of [plugChanged] is made: the CPU must be awake for it and its send. */
    val plugWaits get() = plugDue != null

    /** Forget all due times: every enabled collector reads on the next tick. */
    fun reset() = nextDue.clear()

    /** As above, only for these collectors. */
    fun reset(names: List<String>) {
        nextDue.keys.removeAll(names.toSet())
    }

    /**
     * The charger was connected or taken off: the battery is due at [now], or [PLUG_GAP_MS] after the
     * last such reading. So a loose cable gives few readings, and the last state is always read.
     * The normal due times stay: else the battery would for ever be read, and sent, apart from the others.
     */
    fun plugChanged(now: Long) {
        if (plugDue == null) plugDue = plugReadAt?.let { maxOf(now, it + PLUG_GAP_MS) } ?: now
    }

    /**
     * The collectors due at [now], from [intervals] (enabled collectors only, seconds).
     * A collector is due a little early ([SLACK_MS]), so a timer that fires early still reads.
     */
    fun due(now: Long, intervals: Map<String, Int>): List<String> {
        nextDue.keys.retainAll(intervals.keys)
        val due = intervals.keys.filter { k -> nextDue[k].let { it == null || now >= it - SLACK_MS } }
        due.forEach { nextDue[it] = now + intervals.getValue(it) * 1000L }
        if (BATTERY !in intervals) plugDue = null
        val plug = plugDue ?: return due
        if (BATTERY !in due && now < plug - SLACK_MS) return due
        plugDue = null
        plugReadAt = now
        return if (BATTERY in due) due else due + BATTERY
    }

    /** Milliseconds to the next tick, or null when no collector is enabled. */
    fun nextDelay(now: Long, intervals: Map<String, Int>): Long? {
        val times = intervals.keys.map { nextDue[it] ?: now } + listOfNotNull(plugDue.takeIf { BATTERY in intervals })
        return times.minOrNull()?.let { maxOf(0L, it - now) }
    }

    companion object {
        const val SLACK_MS = 2000L
        const val PLUG_GAP_MS = 30_000L
        private const val BATTERY = "battery"
    }
}
