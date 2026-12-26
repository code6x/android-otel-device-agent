package dev.code6x.otelagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TickPlanTest {
    @Test fun eachCollectorHasItsOwnInterval() {
        val p = TickPlan()
        val iv = mapOf("battery" to 30, "device" to 60)
        assertEquals(listOf("battery", "device"), p.due(0, iv))
        assertEquals(30_000L, p.nextDelay(0, iv))
        assertEquals(listOf("battery"), p.due(30_000, iv))
        assertEquals(listOf("battery", "device"), p.due(60_000, iv))
    }

    @Test fun aTimerThatFiresALittleEarlyStillReads() {
        val p = TickPlan()
        val iv = mapOf("battery" to 60)
        p.due(0, iv)
        assertEquals(listOf("battery"), p.due(59_000, iv))
        assertEquals(emptyList<String>(), p.due(100_000, iv)) // next due 119 000
    }

    @Test fun aCollectorTurnedOffIsNotRead() {
        val p = TickPlan()
        p.due(0, mapOf("battery" to 60, "thermal" to 60))
        assertEquals(listOf("battery"), p.due(60_000, mapOf("battery" to 60)))
        assertNull(p.nextDelay(60_000, emptyMap()))
    }

    @Test fun resetReadsAllAtOnce() {
        val p = TickPlan()
        val iv = mapOf("battery" to 60)
        p.due(0, iv)
        p.reset()
        assertEquals(0L, p.nextDelay(1000, iv))
        assertEquals(listOf("battery"), p.due(1000, iv))
    }

    @Test fun resetOfSomeReadsOnlyThese() {
        val p = TickPlan()
        val iv = mapOf("battery" to 60, "apps" to 60)
        p.due(0, iv)
        p.reset(listOf("apps", "boot_reason"))
        assertEquals(listOf("apps"), p.due(10_000, iv))
        assertEquals(50_000L, p.nextDelay(10_000, iv))
    }

    private val hourly = mapOf("battery" to 3600, "device" to 3600)

    @Test fun aPlugChangeReadsTheBatteryAtOnce() {
        val p = TickPlan()
        p.due(0, hourly)
        p.plugChanged(100_000)
        assertTrue(p.plugWaits)
        assertEquals(0L, p.nextDelay(100_000, hourly))
        assertEquals(listOf("battery"), p.due(100_000, hourly))
        assertFalse(p.plugWaits)
        assertEquals(3_500_000L, p.nextDelay(100_000, hourly))
        assertEquals(listOf("battery", "device"), p.due(3_600_000, hourly)) // still together: one send
    }

    @Test fun aPlugChangeWithAResetInTheSameTickKeepsAllTogether() {
        val p = TickPlan()
        p.due(0, hourly)
        p.plugChanged(100_000)
        p.reset() // battery save mode started
        assertEquals(listOf("battery", "device"), p.due(100_000, hourly))
        assertFalse(p.plugWaits)
        assertEquals(listOf("battery", "device"), p.due(3_700_000, hourly))
    }

    @Test fun aLooseCableGivesFewReadingsAndTheLastStateIsRead() {
        val p = TickPlan()
        p.due(0, hourly)
        val read = (100_000L..130_000L step 1000).filter { p.plugChanged(it); p.due(it, hourly).isNotEmpty() }
        assertEquals(listOf(100_000L, 128_000L), read) // 30 s, less the slack
        p.plugChanged(131_000)
        assertTrue(p.plugWaits)
        assertEquals(27_000L, p.nextDelay(131_000, hourly))
        assertEquals(listOf("battery"), p.due(158_000, hourly))
        assertFalse(p.plugWaits)
    }

    @Test fun aPlugChangeDoesNotMakeAReadingLater() {
        val p = TickPlan()
        val iv = mapOf("battery" to 10)
        p.due(0, iv)
        p.plugChanged(1000)
        p.due(1000, iv)
        p.plugChanged(2000) // could be read at 31 000, but is due at 10 000
        assertEquals(8000L, p.nextDelay(2000, iv))
        assertEquals(listOf("battery"), p.due(10_000, iv))
        assertFalse(p.plugWaits)
    }

    @Test fun aPlugChangeWithTheBatteryCollectorOffChangesNothing() {
        val p = TickPlan()
        val iv = mapOf("device" to 60)
        p.due(0, iv)
        p.plugChanged(1000)
        assertEquals(59_000L, p.nextDelay(1000, iv))
        assertEquals(emptyList<String>(), p.due(1000, iv))
        assertFalse(p.plugWaits)
    }

    @Test fun nothingWaitsWhenTheBatteryCollectorGoesOff() {
        val p = TickPlan()
        p.due(0, hourly)
        p.plugChanged(1000)
        p.due(1000, hourly)
        p.plugChanged(2000)
        assertTrue(p.plugWaits)
        p.due(3000, mapOf("device" to 3600))
        assertFalse(p.plugWaits)
    }
}
