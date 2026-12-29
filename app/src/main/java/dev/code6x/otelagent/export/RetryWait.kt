package dev.code6x.otelagent.export

/**
 * After a send that failed, the next ones wait: 30 seconds at first, then longer and longer. A receiver can be
 * gone for days, and each try can keep the radio of the phone on.
 *
 * [clock] gives milliseconds, and also counts while the CPU sleeps.
 */
class RetryWait(private val clock: () -> Long) {
    /** Failed sends one after the other; 0: nothing waits. */
    private var failures = 0
    private var lastTryMs = 0L

    /** Counts the calls of [end]. */
    private var ends = 0

    /** How long the next send waits, counted from the start of the last one. */
    val seconds: Long
        @Synchronized get() = if (failures == 0) 0 else STEPS_SECONDS[minOf(failures, STEPS_SECONDS.size) - 1]

    /** Runs [drain], or returns null when it is too early. For one thread. */
    fun send(drain: () -> SendResult): SendResult? {
        val start = clock()
        val endsBefore = synchronized(this) {
            if (failures > 0 && start - lastTryMs < seconds * 1000 - EARLY_MS) return null
            ends
        }
        var result: SendResult? = null // It stays null after an exception, for example for a header that Java does not take.
        try {
            return drain().also { result = it }
        } finally {
            synchronized(this) {
                // Not when the wait was ended during this send: it may have failed because of the old network or config.
                if (ends == endsBefore) failed(result, start)
            }
        }
    }

    /** The next send may start at once: something has changed. */
    @Synchronized
    fun end() {
        failures = 0
        ends++
    }

    private fun failed(result: SendResult?, start: Long) {
        lastTryMs = start
        failures = when {
            result == null -> failures + 1
            !result.blocked -> 0
            result.sent + result.dropped > 0 -> 1
            else -> failures + 1
        }
    }

    companion object {
        val STEPS_SECONDS = listOf(30L, 60, 120, 240, 480, 900)

        /** A timer that comes a little early must not make the wait one more interval longer. */
        const val EARLY_MS = 5_000L
    }
}
