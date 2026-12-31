package dev.code6x.otelagent

import dev.code6x.otelagent.AgentErrors.Signal
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.export.SendFailure
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class AgentErrorsTest {
    private val errors = AgentErrors(5_000)

    private fun collector(name: String, count: Double) =
        Reading(Metrics.AGENT_COLLECTOR_FAILURES, count, mapOf("device.agent.collector" to name), 5_000)

    private fun send(signal: String, type: String, count: Double) =
        Reading(Metrics.AGENT_SEND_FAILURES, count, mapOf("device.agent.signal" to signal, "error.type" to type), 5_000)

    private val kinds = listOf("no_connection", "timeout", "tls", "http_3xx", "http_4xx", "http_5xx", "other")

    @Test fun zeroBeforeTheFirstFailure() {
        assertEquals(
            listOf(collector("battery", 0.0)) + kinds.map { send("metrics", it, 0.0) },
            errors.readings(9_000, listOf("battery"), listOf(Signal.METRICS)),
        )
    }

    @Test fun failuresAreCounted() {
        repeat(2) { errors.collectorFailed("apps") }
        errors.collectorFailed("off")
        repeat(3) { errors.sendFailed(Signal.METRICS, SendFailure.TIMEOUT) }
        errors.sendFailed(Signal.LOGS, SendFailure.HTTP_5XX)
        errors.lastSendMs = 1_700_000_000_999
        assertEquals(
            // A collector that is off now has no point.
            listOf(collector("battery", 0.0), collector("apps", 2.0)) +
                kinds.map { send("metrics", it, if (it == "timeout") 3.0 else 0.0) } +
                kinds.map { send("logs", it, if (it == "http_5xx") 1.0 else 0.0) } +
                Reading(Metrics.AGENT_LAST_SEND, 1_700_000_000.0),
            errors.readings(9_000, listOf("battery", "apps"), Signal.entries),
        )
    }

    @Test fun aClockThatIsSetBackMovesTheStartOnce() {
        fun start(nowMs: Long) = errors.readings(nowMs, listOf("battery"), emptyList()).single().startMs
        assertEquals(listOf(5_000L, 3_000L, 3_000L, 3_000L), listOf(9_000L, 3_000L, 4_000L, 9_000L).map(::start))
    }

    @Test fun theStartIsCorrectedWhenTheClockIsSet() {
        errors.lastSendMs = 6_000
        errors.startedAt(8_000)
        assertEquals(8_000L, errors.readings(9_000, listOf("battery"), emptyList()).single().startMs)
    }

    @Test fun kindsOfFailures() {
        val expected = mapOf(
            UnknownHostException("no.example.com") to "no_connection",
            ConnectException("refused") to "no_connection",
            NoRouteToHostException() to "no_connection",
            SocketException("reset") to "no_connection",
            SocketTimeoutException() to "timeout",
            SSLHandshakeException("bad certificate") to "tls",
            // The texts of Android's HTTP and TLS code.
            SSLException("Read error: ssl=0x7: I/O error during system call, Connection reset by peer") to "no_connection",
            SSLException("x") to "tls",
            IOException("unexpected end of stream", EOFException()) to "no_connection",
            EOFException() to "no_connection",
            IOException("x") to "other",
        )
        for ((e, key) in expected) assertEquals(e.toString(), key, SendFailure.of(e).key)
        val codes = mapOf(301 to "http_3xx", 399 to "http_3xx", 400 to "http_4xx", 429 to "http_4xx", 500 to "http_5xx", 599 to "http_5xx", -1 to "other", 100 to "other", 600 to "other")
        for ((code, key) in codes) assertEquals("$code", key, SendFailure.of(code).key)
    }
}
