package dev.code6x.otelagent

import dev.code6x.otelagent.export.FileQueue
import dev.code6x.otelagent.export.Poster
import dev.code6x.otelagent.export.QueueSender
import dev.code6x.otelagent.export.RetryWait
import dev.code6x.otelagent.export.SendResult
import dev.code6x.otelagent.export.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class RetryWaitTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 5_000_000L
    private val wait = RetryWait { now }
    private val blocked = SendResult(0, 0, 9, "no way", blocked = true)
    private val good = SendResult(9, 0, 0, null)

    /** Asks each 30 seconds for [minutes], as the service does. Returns the seconds of the tries, from now. */
    private fun tries(minutes: Int, result: () -> SendResult): List<Long> {
        val start = now
        val out = mutableListOf<Long>()
        repeat(minutes * 2) {
            wait.send { out += (now - start) / 1000; result() }
            now += 30_000
        }
        return out
    }

    @Test fun theTriesBecomeFewerUpToTheLongestWait() {
        assertEquals(listOf(0L, 30, 90, 210, 450, 930, 1410, 1890, 2370), tries(47) { blocked })
        assertEquals(480, wait.seconds)
    }

    @Test fun aGoodSendEndsTheWait() {
        tries(10) { blocked }
        now += 900_000
        wait.send { good }
        assertEquals(0, wait.seconds)
        assertEquals("each time again", listOf(0L, 30, 60, 90), tries(2) { good })
    }

    @Test fun aChangeEndsTheWait() {
        tries(60) { blocked }
        assertNull(wait.send { good })
        wait.end()
        assertEquals("from the start again", listOf(0L, 30, 90), tries(3) { blocked })
    }

    /** The send still runs on the old network when the new one comes. */
    @Test fun aChangeDuringAFailedSendCounts() {
        tries(60) { blocked }
        now += 900_000
        wait.send { wait.end(); blocked }
        assertEquals(good, wait.send { good })
    }

    @Test fun theWaitCountsFromTheStartOfTheSend() {
        wait.send { now += 25_000; blocked }
        assertEquals(good, wait.send { good })
    }

    /** Files went out before the failure: the receiver was there a moment ago. */
    @Test fun aSendThatDidSomethingStartsTheWaitFromTheShortest() {
        tries(60) { blocked }
        now += 900_000
        wait.send { SendResult(3, 0, 6, "HTTP 503", blocked = true) }
        assertEquals(30, wait.seconds)
        now += 30_000
        wait.send { SendResult(0, 1, 6, "HTTP 503", blocked = true) }
        assertEquals(30, wait.seconds)
    }

    @Test fun anExceptionWaitsToo() {
        repeat(2) {
            assertThrows(IllegalArgumentException::class.java) { wait.send { throw IllegalArgumentException("a header") } }
            now += 30_000
        }
        assertEquals(60, wait.seconds)
        assertNull(wait.send { good })
    }

    private fun sender(files: Int, poster: Poster): Pair<FileQueue, QueueSender> {
        val q = FileQueue(tmp.newFolder(), 1_000_000, 3_600_000_000) { now }
        repeat(files) { q.add(byteArrayOf(1)); now++ }
        return q to QueueSender(q, poster)
    }

    private val target = Target("http://example.com/v1/metrics", emptyMap(), 5)

    @Test fun noDataIsLostWhileTheReceiverIsGone() {
        var back = false
        val (q, sender) = sender(9) { _, _ -> if (back) 200 else throw UnknownHostException("example.com") }
        tries(60) { sender.drain(target) }
        assertEquals(9, q.files().size)
        back = true
        val sent = mutableListOf<Int>()
        val seconds = tries(8) { sender.drain(target).also { sent += it.sent } }
        assertEquals("all in the first try", 9, sent.first())
        assertTrue("$seconds", seconds.first() < 480)
    }

    /** The CPU wakes only for the readings, and the send starts after them: not always at the same second. */
    @Test fun aSleepingPhoneWaitsAboutAQuarterOfAnHourAtMost() {
        for (interval in listOf(60, 300, 420, 480, 600, 840, 900)) {
            wait.end()
            val tries = mutableListOf<Long>()
            repeat(4 * 3600 / interval) {
                val late = if (it % 2 == 0) 8_000 else 1_000
                now += late
                wait.send { tries += now; blocked }
                now += interval * 1000L - late
            }
            val longest = tries.zipWithNext { a, b -> b - a }.max()
            assertTrue("readings every $interval s: $longest ms", longest <= 16 * 60_000 + 7_000)
        }
    }

    @Test fun noDataGetsTooOldDuringAWait() {
        wait.configChanged(maxAgeSeconds = 300)
        tries(60) { blocked }
        assertEquals(150, wait.seconds)
        wait.configChanged(maxAgeSeconds = 60)
        assertEquals("a new config ends the wait", good, wait.send { good })
        assertEquals("as often as the service asks", 20, tries(10) { blocked }.size)
        wait.configChanged(maxAgeSeconds = 604_800)
        tries(60) { blocked }
        assertEquals(480, wait.seconds)
    }

    /** A slow network first gets smaller requests, with no longer wait. Only when one file is too much, it waits. */
    @Test fun aSmallerRequestIsTriedSoon() {
        val sizes = mutableListOf<Int>()
        val (_, sender) = sender(8) { _, body -> sizes += body.size; throw SocketTimeoutException() }
        assertEquals(listOf(0L, 30, 60, 90, 120, 180, 300), tries(6) { sender.drain(target) })
        assertEquals(listOf(8, 4, 2, 1, 1, 1, 1), sizes)
    }

    @Test fun aReceiverThatRefusesWaitsLonger() {
        val (q, sender) = sender(1) { _, _ -> 401 }
        assertEquals(listOf(0L, 30, 90), tries(3) { sender.drain(target) })
        assertEquals(1, q.files().size)
    }

    /** Without an endpoint nothing is tried, and nothing waits when there is one. */
    @Test fun noEndpointIsNoFailure() {
        val (_, sender) = sender(1) { _, _ -> 200 }
        wait.send { sender.drain(null) }
        assertEquals(1, wait.send { sender.drain(target) }?.sent)
    }
}
