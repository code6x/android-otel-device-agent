package dev.code6x.otelagent

import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.export.SendFailure
import java.util.concurrent.ConcurrentHashMap

/**
 * The app's own failures since [startMs] (Unix ms), as counters. An attribute holds only a name
 * from a fixed list, never the text of an error: that can hold the URL or a header value.
 */
class AgentErrors(private val startMs: Long) {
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

    /** One point for each of [names] (the collectors that are on), and for each kind of failure of [signals]. */
    fun readings(names: Collection<String>, signals: Collection<Signal>): List<Reading> {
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
