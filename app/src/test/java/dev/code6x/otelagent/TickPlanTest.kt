package dev.code6x.otelagent

import dev.code6x.otelagent.collect.PhonePower
import dev.code6x.otelagent.config.BatterySaveConfig
import dev.code6x.otelagent.config.SavePolicy
import dev.code6x.otelagent.config.WakePolicy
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

    @Test fun anExtraReadingLeavesTheNormalTimes() {
        val p = TickPlan()
        val iv = mapOf("battery" to 60, "location" to 60)
        p.due(0, iv)
        p.readAgain("location")
        assertEquals(listOf("location"), p.due(4000, iv))
        assertEquals(56_000L, p.nextDelay(4000, iv))
        assertEquals(emptyList<String>(), p.due(5000, iv))
        p.readAgain("location")
        assertEquals("once, with the others", listOf("battery", "location"), p.due(60_000, iv))
        assertEquals(emptyList<String>(), p.due(61_000, iv))
        // Turned off meanwhile.
        p.readAgain("location")
        assertEquals(emptyList<String>(), p.due(62_000, mapOf("battery" to 60)))
        assertEquals(emptyList<String>(), p.due(63_000, iv - "location"))
    }

    private val hourly = mapOf("battery" to 3600, "device" to 3600)

    @Test fun aPlugChangeReadsTheBatteryAtOnce() {
        val p = TickPlan()
        p.due(0, hourly)
        p.plugChanged(100_000)
        assertTrue(p.waits)
        assertEquals(0L, p.nextDelay(100_000, hourly))
        assertEquals(listOf("battery"), p.due(100_000, hourly))
        assertFalse(p.waits)
        assertEquals(3_500_000L, p.nextDelay(100_000, hourly))
        assertEquals(listOf("battery", "device"), p.due(3_600_000, hourly)) // still together: one send
    }

    @Test fun aPlugChangeWithAResetInTheSameTickKeepsAllTogether() {
        val p = TickPlan()
        p.due(0, hourly)
        p.plugChanged(100_000)
        p.reset() // battery save mode started
        assertEquals(listOf("battery", "device"), p.due(100_000, hourly))
        assertFalse(p.waits)
        assertEquals(listOf("battery", "device"), p.due(3_700_000, hourly))
    }

    @Test fun aLooseCableGivesFewReadingsAndTheLastStateIsRead() {
        val p = TickPlan()
        p.due(0, hourly)
        val read = (100_000L..130_000L step 1000).filter { p.plugChanged(it); p.due(it, hourly).isNotEmpty() }
        assertEquals(listOf(100_000L, 128_000L), read) // 30 s, less the slack
        p.plugChanged(131_000)
        assertTrue(p.waits)
        assertEquals(27_000L, p.nextDelay(131_000, hourly))
        assertEquals(listOf("battery"), p.due(158_000, hourly))
        assertFalse(p.waits)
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
        assertFalse(p.waits)
    }

    @Test fun aPlugChangeWithTheBatteryCollectorOffChangesNothing() {
        val p = TickPlan()
        val iv = mapOf("device" to 60)
        p.due(0, iv)
        p.plugChanged(1000)
        assertEquals(59_000L, p.nextDelay(1000, iv))
        assertEquals(emptyList<String>(), p.due(1000, iv))
        assertFalse(p.waits)
    }

    /** Also with the battery collector off: then nothing else waits. */
    @Test fun aLooseCableOpensTheWebSocketAgainOnlyAfterAPause() {
        val p = TickPlan()
        assertEquals(0L, p.pingWait(100_000))
        assertEquals(29_000L, p.pingWait(101_000))
        assertEquals(1_000L, p.pingWait(129_000))
        assertEquals(0L, p.pingWait(130_000))
        assertEquals(30_000L, p.pingWait(130_000))
    }

    @Test fun nothingWaitsWhenTheBatteryCollectorGoesOff() {
        val p = TickPlan()
        p.due(0, hourly)
        p.plugChanged(1000)
        p.due(1000, hourly)
        p.plugChanged(2000)
        assertTrue(p.waits)
        p.due(3000, mapOf("device" to 3600))
        assertFalse(p.waits)
    }

    private val saveAuto = BatterySaveConfig(SavePolicy.AUTO, level = 20, intervalSeconds = 900, wakePolicy = WakePolicy.NEVER)

    /** A phone with a low battery: the parts of the service that the charger and the timer start. */
    private inner class LowPhone(var saveReason: SaveReason?) {
        val p = TickPlan()
        val reads = mutableListOf<Pair<Long, List<String>>>()
        val changes = mutableListOf<Pair<Long, SaveReason?>>()

        fun tick(now: Long, charging: Boolean, cfg: BatterySaveConfig = saveAuto) {
            val c = BatterySave.check(cfg, PhonePower(charging = charging, saver = false, level = 10), saveReason, cfg)
            if (p.saveMayChange(now, c.change)) {
                saveReason = c.on
                changes += now to c.on
            }
            p.due(now, hourly).let { if (it.isNotEmpty()) reads += now to it }
        }

        fun plug(now: Long, charging: Boolean) {
            p.plugChanged(now)
            tick(now, charging)
        }
    }

    private val all = listOf("battery", "device")

    @Test fun aLooseCableWithALowBatteryGivesFewReadings() {
        val phone = LowPhone(SaveReason.LEVEL)
        phone.tick(0, charging = false)
        // 31 changes, one each second. The last one, at 130 000, connects the charger.
        for (s in 0..30) phone.plug(100_000L + s * 1000, charging = s % 2 == 0)
        assertTrue(phone.p.waits)
        assertEquals(29_000L, phone.p.nextDelay(130_000, hourly))
        phone.tick(159_000, charging = true)
        assertFalse(phone.p.waits)
        assertEquals(listOf(100_000L to null, 129_000L to SaveReason.LEVEL, 159_000L to null), phone.changes)
        // At 128 000 (30 s, less the slack) the mode is as the charger wants it: only the battery.
        assertEquals(listOf(0L to all, 100_000L to all, 128_000L to listOf("battery"), 129_000L to all, 159_000L to all), phone.reads)
    }

    @Test fun theLastStateOfSaveModeIsAlwaysReached() {
        val phone = LowPhone(SaveReason.LEVEL)
        phone.tick(0, charging = false)
        phone.plug(100_000, charging = true)
        phone.plug(101_000, charging = false)
        assertEquals(null, phone.saveReason)
        assertTrue(phone.p.waits)
        assertEquals(29_000L, phone.p.nextDelay(101_000, hourly))
        phone.tick(130_000, charging = false)
        assertEquals(listOf(100_000L to null, 130_000L to SaveReason.LEVEL), phone.changes)
        assertEquals(listOf(0L to all, 100_000L to all, 130_000L to all), phone.reads)
        assertFalse(phone.p.waits)
        assertEquals(3_600_000L, phone.p.nextDelay(130_000, hourly))
    }

    @Test fun aSaveChangeThatGoesBackIsNoChange() {
        val p = TickPlan()
        p.due(0, hourly)
        assertTrue(p.saveMayChange(1000, SaveReason.BATTERY_SAVER))
        p.due(1000, hourly)
        assertFalse(p.saveMayChange(5000, SaveReason.BATTERY_SAVER))
        assertTrue(p.waits)
        assertFalse(p.saveMayChange(9000, null))
        assertFalse(p.waits)
        assertEquals(emptyList<String>(), p.due(9000, hourly))
        assertEquals(3_592_000L, p.nextDelay(9000, hourly))
    }

    @Test fun aWaitingSaveChangeNeedsNoCollector() {
        val p = TickPlan()
        assertTrue(p.saveMayChange(0, SaveReason.LEVEL))
        assertFalse(p.saveMayChange(1000, SaveReason.CHARGER))
        assertEquals(29_000L, p.nextDelay(1000, emptyMap()))
        assertTrue(p.saveMayChange(30_000, SaveReason.CHARGER))
        assertNull(p.nextDelay(30_000, emptyMap()))
    }

    @Test fun aConfigChangeOfSaveModeNeverWaits() {
        val p = TickPlan()
        assertTrue(p.saveMayChange(0, SaveReason.LEVEL))
        assertTrue(p.saveMayChange(1000, SaveReason.CONFIG))
        assertTrue(p.saveMayChange(2000, SaveReason.CONFIG))
        assertFalse(p.waits)
        // And it does not start the 30 seconds.
        val q = TickPlan()
        assertTrue(q.saveMayChange(0, SaveReason.CONFIG))
        assertTrue(q.saveMayChange(1000, SaveReason.CHARGER))
    }

    @Test fun aSlowReadingDoesNotMoveTheNextOne() {
        val p = TickPlan()
        val iv = mapOf("battery" to 60, "apps" to 60)
        for (start in 0L..600_000L step 60_000) {
            assertEquals(listOf("battery", "apps"), p.due(start, iv))
            assertEquals(55_000L, p.nextDelay(start + 5000, iv, tookMs = 5000))
        }
    }

    @Test fun readingsLongerThanTheIntervalLeaveAPause() {
        val p = TickPlan()
        val iv = mapOf("apps" to 10)
        p.due(0, iv)
        assertEquals(6000L, p.nextDelay(6000, iv, tookMs = 6000))
        assertEquals(15_000L, p.nextDelay(15_000, iv, tookMs = 15_000))
        assertEquals(60_000L, p.nextDelay(200_000, iv, tookMs = 200_000))
        assertEquals("the phone slept in the middle", 1000L, p.nextDelay(7_200_000, iv, tookMs = 1000))
    }
}
