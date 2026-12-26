package dev.code6x.otelagent

import dev.code6x.otelagent.collect.MotionRest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTest {
    private class Phone : MotionRest.Hands {
        var sensor = false
        var alarmAt: Long? = null
        val rest = MotionRest(this)
        var now = 1_000_000L

        override fun arm() { sensor = true }
        override fun disarm() { sensor = false }
        override fun setAlarm(at: Long) { alarmAt = at }
        override fun stopAlarm() { alarmAt = null }

        /** As Android does it: the sensor goes off, then the app reads. */
        fun move(interval: Int) {
            check(sensor)
            sensor = false
            rest.moved(now)
            rest.reading(now, interval)
        }

        fun ring() {
            now = alarmAt!!
            alarmAt = null
            rest.alarm()
        }
    }

    @Test fun theSensorRestsForTheIntervalAndAMinuteAtLeast() {
        for ((interval, rest) in listOf(10 to 60_000L, 60 to 60_000L, 900 to 900_000L)) {
            val p = Phone()
            p.rest.reading(p.now, interval)
            assertTrue(p.sensor)
            assertNull(p.alarmAt)
            p.move(interval)
            assertFalse(p.sensor)
            assertEquals(p.now + rest, p.alarmAt)
            p.rest.reading(p.now + 10_000, interval)
            assertFalse("a normal reading does not end the rest", p.sensor)
            p.rest.reading(p.now + rest, interval)
            assertTrue("but it does after it", p.sensor)
            assertNull(p.alarmAt)
        }
    }

    /** On a phone that sleeps there is no normal reading for hours: only moves and alarms. */
    @Test fun eachMoveIsFollowedByAnAlarmWithoutNormalReadings() {
        val p = Phone()
        p.rest.reading(p.now, 60)
        repeat(5) {
            p.move(60)
            assertEquals("move $it", p.now + 60_000, p.alarmAt)
            p.ring()
            assertTrue("move $it", p.sensor)
            p.now += 1000
        }
    }

    @Test fun offIsOffAlsoWhenAnAlarmIsOnItsWay() {
        val p = Phone()
        p.rest.reading(p.now, 60)
        p.move(60)
        p.rest.off()
        assertNull(p.alarmAt)
        p.rest.alarm()
        assertFalse(p.sensor)
        p.rest.reading(p.now + 60_000, 60)
        assertTrue("on again", p.sensor)
        p.rest.off()
        assertFalse(p.sensor)
    }

    @Test fun nothingStartsAfterTheEndOfTheService() {
        val p = Phone()
        p.rest.reading(p.now, 60)
        p.move(60)
        p.rest.close()
        p.rest.alarm()
        p.rest.reading(p.now + 600_000, 60)
        assertFalse(p.sensor)
        assertNull(p.alarmAt)
    }
}
