package dev.code6x.otelagent

import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.export.SendFailure
import java.util.concurrent.ConcurrentHashMap

/**
 * The app's own failures since [startMs] (Unix ms), as counters. [readings] is for one thread. An attribute holds only a name
 * from a fixed list, never the text of an error: that can hold the URL or a header value.
 */
class AgentErrors(private var startMs: Long) {
    enum class Signal(val key: String) { METRICS("metrics"), LOGS("logs") }

    private val collectors = ConcurrentHashMap<String, Long>()
    private val sends = ConcurrentHashMap<Pair<Signal, SendFailure>, Long>()

    /** Time of the last send of metrics that the receiver took; 0 when there was none. */
    @Volatile var lastSendMs = 0L

    fun collectorFailed(name: String) {
        collectors.merge(name, 1L, Long::plus)
    }

    fun sendFailed(signal: Signal, failure: SendFailure) {
        sends.merge(signal to failure, 1L, Long::plus)
    }

    /** The clock was wrong until now: this is the right time of the start. The time of a send before this is not known. */
    fun startedAt(ms: Long) {
        startMs = ms
        lastSendMs = 0
    }

    /** One point for each of [names] (the collectors that are on), and for each kind of failure of [signals]. */
    fun readings(nowMs: Long, names: Collection<String>, signals: Collection<Signal>): List<Reading> {
        // After the clock was set back: a start that is not after the readings, and stays the same.
        startMs = minOf(startMs, nowMs)
        val out = names.mapTo(mutableListOf()) {
            Reading(Metrics.AGENT_COLLECTOR_FAILURES, (collectors[it] ?: 0L).toDouble(), mapOf("device.agent.collector" to it), startMs)
        }
        for (signal in signals) for (failure in SendFailure.entries) {
            val attributes = mapOf("device.agent.signal" to signal.key, "error.type" to failure.key)
            out += Reading(Metrics.AGENT_SEND_FAILURES, (sends[signal to failure] ?: 0L).toDouble(), attributes, startMs)
        }
        if (lastSendMs > 0) out += Reading(Metrics.AGENT_LAST_SEND, (lastSendMs / 1000).toDouble())
        return out
    }
}
