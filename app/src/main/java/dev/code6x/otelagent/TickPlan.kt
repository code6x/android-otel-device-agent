package dev.code6x.otelagent

/**
 * Which collectors read on a tick, and when the next tick is. Each collector has its own
 * interval; one timer runs to the next due time. Times are elapsedRealtime milliseconds.
 */
class TickPlan {
    private val nextDue = HashMap<String, Long>()
    private var plugDue: Long? = null
    private var plugReadAt: Long? = null
    private var saveDue: Long? = null
    private var saveAt: Long? = null
    private var pingAt: Long? = null
    private val extra = mutableSetOf<String>()

    /** True until what [plugChanged] or [saveMayChange] put off is done: the CPU must be awake for it and its send. */
    val waits get() = plugDue != null || saveDue != null

    /** Forget all due times: every enabled collector reads on the next tick. */
    fun reset() = nextDue.clear()

    /** As above, only for these collectors. */
    fun reset(names: List<String>) {
        nextDue.keys.removeAll(names.toSet())
    }

    /** The collector [name] also reads on the next tick. Its normal due time stays, as for [plugChanged]. */
    fun readAgain(name: String) {
        extra += name
    }

    /**
     * The charger was connected or taken off: the battery is due at [now], or [GAP_MS] after the
     * last such reading. So a loose cable gives few readings, and the last state is always read.
     * The normal due times stay: else the battery would for ever be read, and sent, apart from the others.
     */
    fun plugChanged(now: Long) {
        plugDue = plugReadAt?.let { maxOf(now, it + GAP_MS) } ?: now
    }

    /**
     * Battery save mode goes on or off for the reason [change] (null: no change). True: do it now, and
     * all collectors are due. False: not now. All of them read at each such change, so a loose cable
     * on a low battery must not do it each time: [GAP_MS] after the last change there is a tick that
     * checks again. A change of the config does not count: a person made it.
     */
    fun saveMayChange(now: Long, change: SaveReason?): Boolean {
        saveDue = null
        if (change == null) return false
        if (change != SaveReason.CONFIG) {
            val next = saveAt?.let { it + GAP_MS }
            if (next != null && now < next - SLACK_MS) {
                saveDue = next
                return false
            }
            saveAt = now
        }
        reset()
        return true
    }

    /**
     * The WebSocket to the OpAMP server must be opened again for a plug change. 0: do it now; else the milliseconds
     * to wait, so that a loose cable does not do it each time.
     */
    fun pingWait(now: Long): Long {
        val wait = pingAt?.let { it + GAP_MS - now } ?: 0
        if (wait > 0) return wait
        pingAt = now
        return 0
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
        plugDue?.let {
            if (BATTERY in due || now >= it - SLACK_MS) {
                plugDue = null
                plugReadAt = now
                extra += BATTERY
            }
        }
        val more = extra.filter { it in intervals && it !in due }
        extra.clear()
        return due + more
    }

    /**
     * Milliseconds from [now] to the next tick, or null when there is nothing to do. [tookMs]: how long this
     * tick was busy, without sleep. The pause is at least as long (a minute at most), so collectors that need longer than their
     * interval do not keep the phone busy all the time.
     */
    fun nextDelay(now: Long, intervals: Map<String, Int>, tookMs: Long = 0): Long? {
        val times = intervals.keys.map { nextDue[it] ?: now } + listOfNotNull(plugDue.takeIf { BATTERY in intervals }, saveDue)
        return times.minOrNull()?.let { maxOf(minOf(tookMs, PAUSE_MS), it - now) }
    }

    companion object {
        const val SLACK_MS = 2000L
        const val GAP_MS = 30_000L
        private const val PAUSE_MS = 60_000L
        private const val BATTERY = "battery"
    }
}
