package dev.code6x.otelagent

import dev.code6x.otelagent.ClockGate.State
import org.junit.Assert.assertEquals
import org.junit.Test

class ClockGateTest {
    private val installed = 1_798_700_000_000 // 2026-12-31
    private val old = 1_743_489_600_000 // 2025-04-01
    private val gate = ClockGate(installed)

    @Test
    fun rightClock() {
        assertEquals(null, gate.state)
        assertEquals(State.RIGHT, gate.check(installed, 20_000))
    }

    @Test
    fun waitsUntilTheClockIsSet() {
        assertEquals(State.WAIT, gate.check(old, 20_000))
        assertEquals(State.WAIT, gate.check(old + 10_000, 30_000))
        assertEquals(State.RIGHT, gate.check(installed + 60_000, 32_000))
    }

    @Test
    fun waitsTenMinutesAfterTheStartOfTheDeviceAtMost() {
        assertEquals(State.WAIT, gate.check(old, 20_000))
        assertEquals(State.WAIT, gate.check(old + 579_999, 599_999))
        assertEquals(State.GAVE_UP, gate.check(old + 580_000, 600_000))
    }

    @Test
    fun aLaterChangeOfTheClockDoesNotStopTheReadings() {
        assertEquals(State.RIGHT, gate.check(installed + 1, 20_000))
        assertEquals(State.RIGHT, gate.check(old, 30_000))
    }
}
