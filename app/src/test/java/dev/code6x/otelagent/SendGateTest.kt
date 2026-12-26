package dev.code6x.otelagent

import dev.code6x.otelagent.export.SendGate
import dev.code6x.otelagent.export.SendLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SendGateTest {
    /** What the send thread still has to run. A test runs it step by step. */
    private val tasks = ArrayDeque<Runnable>()
    private val calls = mutableListOf<String>()
    private var during: () -> Unit = {}
    private var now = 1_000_000L
    private val gate = SendGate(
        { tasks += it },
        object : SendLock {
            override fun hold() { calls += "hold" }
            override fun release() { calls += "release" }
        },
        { now },
    ) {
        calls += "send"
        during()
    }

    /** Runs one send; [during] happens while it is on its way. */
    private fun run(during: () -> Unit = {}) {
        this.during = during
        tasks.removeFirst().run()
    }

    @Test fun aNormalSendHoldsTheLockUntilItIsDone() {
        gate.request(awake = true)
        run()
        assertEquals(listOf("hold", "send", "release"), calls)
        assertEquals(0, tasks.size)
    }

    @Test fun withoutAWakeUpThereIsNoLock() {
        gate.request(awake = false)
        run { gate.request(awake = false) }
        run()
        assertEquals(listOf("send", "send"), calls)
    }

    @Test fun atMostOneSendWaits() {
        gate.request(awake = true)
        run { repeat(12) { gate.request(awake = true) } }
        assertEquals(1, tasks.size)
        run()
        assertEquals(0, tasks.size)
    }

    /** A receiver that answers after 120 s, with a reading every 10 s. */
    @Test fun laterReadingsDoNotRenewTheLock() {
        gate.request(awake = true)
        run { repeat(12) { gate.request(awake = true) } }
        assertEquals(listOf("hold", "send"), calls.take(2))
        assertEquals("one more for the send that waited", 2, calls.count { it == "hold" })
    }

    @Test fun anOldSendDoesNotReleaseTheLockOfTheNextOne() {
        gate.request(awake = true)
        run { gate.request(awake = true) }
        assertEquals(listOf("hold", "send", "hold"), calls)
        run()
        assertEquals(listOf("hold", "send", "hold", "send", "release"), calls)
    }

    @Test fun aSendThatWaitsWithoutAWakeUpHasNoLock() {
        gate.request(awake = true)
        run { gate.request(awake = false) }
        run()
        assertEquals(listOf("hold", "send", "release", "send"), calls)
    }

    @Test fun aReadingThatWokeTheCpuGivesTheLockToASendWithoutOneOnce() {
        gate.request(awake = false)
        run { repeat(3) { gate.request(awake = true) } }
        assertEquals(listOf("send", "hold", "hold"), calls)
    }

    @Test fun aSendThatWaitsKeepsItsLockOnlyForItself() {
        gate.request(awake = true)
        run {
            gate.request(awake = true)
            gate.request(awake = false) // for example the network came back
        }
        assertEquals(listOf("hold", "send", "hold"), calls)
        run { gate.request(awake = false) }
        run()
        assertEquals(listOf("hold", "send", "hold", "send", "release", "send"), calls)
    }

    @Test fun aFileThatTookLongDoesNotRenewTheLock() {
        gate.request(awake = true)
        run {
            now += 30_000
            gate.fileDone()
            now += 9_999
            gate.fileDone()
            now += 10_000
            gate.fileDone()
        }
        assertEquals("the second file was quick", listOf("hold", "send", "hold", "release"), calls)
        calls.clear()
        // The time between two sends does not count.
        now += 600_000
        gate.request(awake = true)
        run { gate.fileDone() }
        assertEquals(listOf("hold", "send", "hold", "release"), calls)
    }

    @Test fun eachFileOfALongQueueHasItsOwnMinute() {
        gate.request(awake = true)
        run { repeat(3) { gate.fileDone() } }
        assertEquals(listOf("hold", "send", "hold", "hold", "hold", "release"), calls)
        calls.clear()
        gate.request(awake = false)
        run { gate.fileDone() }
        assertEquals(listOf("send"), calls)
    }

    @Test fun afterCloseNothingStartsAndTheLockIsFree() {
        gate.request(awake = true)
        run {
            gate.request(awake = true)
            gate.close()
            gate.fileDone()
            gate.request(awake = true)
        }
        assertEquals(listOf("hold", "send", "release"), calls)
        assertEquals(0, tasks.size)
    }

    @Test fun aSendThatFailsDoesNotBlockTheNextOne() {
        gate.request(awake = true)
        assertThrows(IllegalStateException::class.java) { run { error("test") } }
        gate.request(awake = true)
        run()
        assertEquals(listOf("hold", "send", "release", "hold", "send", "release"), calls)
    }
}
