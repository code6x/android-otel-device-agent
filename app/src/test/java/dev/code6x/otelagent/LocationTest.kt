package dev.code6x.otelagent

import dev.code6x.otelagent.collect.Fix
import dev.code6x.otelagent.collect.HeldPlace
import dev.code6x.otelagent.collect.LocationCollector
import dev.code6x.otelagent.collect.LocationPlan
import dev.code6x.otelagent.config.ConfigException
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.Layers
import dev.code6x.otelagent.config.LoadedConfig
import dev.code6x.otelagent.config.LocationConfig
import dev.code6x.otelagent.config.LocationMode
import dev.code6x.otelagent.config.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationTest {
    private val active = LocationConfig(LocationMode.ACTIVE, maxAgeSeconds = 900)

    private fun local(location: String) = Source.LOCAL_FILE to """{"collectors": {"location": $location}}"""
    private fun load(vararg layers: Pair<Source, String>) = ConfigLoader.load(layers.toList())

    @Test fun offAndPassiveByDefault() {
        val c = load().config
        assertFalse(c.collector("location").enabled)
        assertEquals(LocationConfig(LocationMode.PASSIVE, 900, precise = false), c.location)
    }

    @Test fun values() {
        val c = load(local("""{"enabled": true, "mode": "active", "max_age": 60, "precision": "precise"}""")).config
        assertTrue(c.collector("location").enabled)
        assertEquals(LocationConfig(LocationMode.ACTIVE, 60, precise = true), c.location)
        val moves = load(local("""{"move_max_age": 60, "min_distance": 50}""")).config.location
        assertEquals(LocationConfig(moveMaxAgeSeconds = 60, minDistanceMetres = 50), moves)
        for (bad in listOf("""{"move_max_age": 59}""", """{"move_max_age": 86401}""", """{"min_distance": -1}""", """{"mode": "gps"}""", """{"precision": "exact"}""", """{"max_age": 9}""", """{"max_age": 86401}""", """{"mode": ""}""")) {
            val e = assertThrows(bad, ConfigException::class.java) { load(local(bad)) }
            assertTrue(e.message, e.message!!.startsWith("collectors > location > "))
        }
    }

    /** The place of the phone is private: no server and no admin turns it on, or makes it more exact. */
    @Test fun onlyTheLocalConfigTurnsItOnOrChangesIt() {
        val all = """{"exporter": {"endpoint": "http://example.com"}, "collectors": {"location":
            {"enabled": true, "interval": 30, "mode": "active", "max_age": 10, "move_max_age": 60, "min_distance": 5, "precision": "precise"}}}"""
        fun check(l: LoadedConfig, on: Boolean, warnings: Int) {
            assertEquals(on, l.config.collector("location").enabled)
            assertEquals(LocationConfig(), l.config.location)
            assertEquals(30, l.config.collector("location").intervalSeconds)
            assertEquals(warnings, l.warnings.count { "only the local config can turn on or change the location" in it })
        }
        check(load(Source.OPAMP to all), on = false, warnings = 6)
        check(load(Source.MANAGED to all), on = false, warnings = 6)
        check(load(Source.MANAGED to all, Source.OPAMP to all), on = false, warnings = 12)
        check(load(local("""{"enabled": true}"""), Source.OPAMP to all), on = true, warnings = 6)
        // Also when the document comes back as the config in use.
        val back = ConfigLoader.effectiveJson(load(Source.LOCAL_FILE to all).entries)
        assertFalse(load(Source.OPAMP to back).config.collector("location").enabled)
    }

    @Test fun othersMayTurnItOffAndSetTheInterval() {
        for (s in listOf(Source.MANAGED, Source.OPAMP)) {
            val l = load(local("""{"enabled": true}"""), s to """{"collectors": {"location": {"enabled": false}}}""")
            assertFalse(l.config.collector("location").enabled)
            assertEquals(emptyList<String>(), l.warnings)
        }
        val l = load(Source.MANAGED to Layers.managedToJson(mapOf(Layers.KEY_INTERVAL to 120))!!)
        assertEquals(120, l.config.collector("location").intervalSeconds)
        assertEquals(emptyList<String>(), l.warnings)
    }

    @Test fun theQuestionBeforeAnImportSaysIt() {
        val on = """{"collectors": {"location": {"enabled": true}}}"""
        assertTrue(ConfigLoader.preview(on).startsWith("LOCATION: "))
        assertFalse(ConfigLoader.preview("""{"collectors": {"location": {"mode": "active"}}}""").contains("LOCATION"))
        val both = """{"shell": {"access": "root"}, "collectors": {"location": {"enabled": true}}}"""
        assertEquals(listOf("ROOT", "LOCATION"), ConfigLoader.preview(both).lines().take(2).map { it.substringBefore(':') })
    }

    @Test fun batterySaveModeMakesNoRequests() {
        val c = load(local("""{"enabled": true, "mode": "active"}""")).config
        assertEquals(LocationMode.ACTIVE, c.location.mode)
        assertEquals(LocationConfig(LocationMode.PASSIVE, 900), c.inSaveMode().location)
        assertTrue(c.inSaveMode().collector("location").enabled)
    }

    @Test fun passiveNeverAsks() {
        val p = LocationPlan()
        assertFalse(p.asks(LocationConfig(), 10_000_000, null))
        assertFalse(p.asks(LocationConfig(), 10_000_000, 0))
    }

    @Test fun activeAsksOnlyWhenTheNewestPositionIsTooOld() {
        val p = LocationPlan()
        assertFalse("a new one from another app saves the request", p.asks(active, 1_000_000, 105_000))
        assertTrue(p.asks(active, 1_000_000, 100_000))
        assertFalse("it has just asked", p.asks(active, 1_060_000, 100_000))
        assertFalse("another app got one meanwhile", p.asks(active, 1_900_000, 1_500_000))
        assertTrue(p.asks(active, 2_400_000, 1_500_000))
    }

    /** With an interval as long as max_age, each reading asks, although the answer comes after the reading. */
    @Test fun anAnswerCountsFromItsRequest() {
        for (seconds in listOf(60, 300, 900)) for (answer in listOf(100L, 5000, 29_000, 58_000)) {
            val p = LocationPlan()
            var fix: Long? = null
            for (now in 0L..seconds * 10_000L step seconds * 1000L) {
                assertTrue("$seconds s, answer after $answer ms, at $now", p.asks(active.copy(maxAgeSeconds = seconds), now, fix))
                fix = now + answer
                p.ended(fix, found = true)
                assertFalse(p.asks(active.copy(maxAgeSeconds = seconds), fix, fix))
            }
        }
    }

    /** Also with a max_age that is not much longer than a request. */
    @Test fun afterAnAnswerPositionsOfOtherAppsSaveRequests() {
        val p = LocationPlan()
        val minute = active.copy(maxAgeSeconds = 60)
        assertTrue(p.asks(minute, 1_000_000, null))
        p.ended(1_004_000, found = true)
        assertFalse(p.asks(minute, 1_004_000, 1_004_000))
        for (now in 1_060_000L..1_600_000L step 60_000) assertFalse("at $now", p.asks(minute, now, now - 100))
        assertTrue("the other app has stopped", p.asks(minute, 1_660_000, 1_600_000))
    }

    /** On a phone without a network source nobody is asked before the change to precise. */
    @Test fun anotherPrecisionAsksAtOnce() {
        val p = LocationPlan()
        assertTrue(p.asks(active.copy(precise = false), 1_000_000, null))
        assertFalse(p.asks(active.copy(precise = false), 1_060_000, null))
        assertTrue(p.asks(active.copy(precise = true), 1_070_000, null))
        assertFalse(p.asks(active.copy(precise = true), 1_130_000, null))
    }

    /** Android can answer with an old position, and a request can take longer than max_age. */
    @Test fun anAnswerDoesNotStartTheNextRequest() {
        val p = LocationPlan()
        val short = active.copy(maxAgeSeconds = 10)
        assertTrue(p.asks(short, 1_000_000, 5000))
        p.ended(1_012_000, found = true)
        assertFalse(p.asks(short, 1_012_000, 5000))
        assertTrue("the next normal reading asks", p.asks(short, 1_020_000, 5000))
    }

    @Test fun aRequestThatFindsNothingIsNotMadeAgainAtOnce() {
        val p = LocationPlan()
        val asked = (0L..3_600_000L step 60_000).filter { p.asks(active, it, null) }
        assertEquals(listOf(0L, 900_000L, 1_800_000L, 2_700_000L, 3_600_000L), asked)
    }

    @Test fun whomItAsks() {
        val all = listOf("passive", "network", "fused", "gps")
        assertEquals(listOf("fused", "network"), LocationPlan.providers(true, 31, all))
        assertEquals(listOf("gps", "network"), LocationPlan.providers(true, 30, all))
        assertEquals(listOf("gps"), LocationPlan.providers(true, 35, listOf("passive", "gps")))
        // Never one that can start the GPS.
        for (sdk in listOf(26, 30, 35)) assertEquals(listOf("network"), LocationPlan.providers(false, sdk, all))
        assertEquals(emptyList<String>(), LocationPlan.providers(false, 35, listOf("passive", "gps", "fused")))
    }

    @Test fun approximateIsNeverExact() {
        val exact = Fix(1.23456, -2.34567, 7000, 5, accuracy = 3f, altitude = 100.0, speed = 1.5f, bearing = 90f)
        assertEquals(Fix(1.23, -2.35, 7000, 5, accuracy = 1000f), exact.approximate())
        assertEquals(2500f, exact.copy(accuracy = 2500f).approximate().accuracy)
        assertEquals(1000f, exact.copy(accuracy = null).approximate().accuracy)
        assertEquals(
            mapOf("device.location.latitude" to 1.23, "device.location.longitude" to -2.35, "device.location.time" to 7.0, "device.location.accuracy" to 1000.0),
            LocationCollector.readings(exact, precise = false).associate { it.def.name to it.value },
        )
    }

    @Test fun theTimeComesFromTheAge() {
        val wall = 1_700_000_000_000
        fun age(fixWall: Long, fixElapsed: Long) = LocationPlan.age(wall, 500_000, fixWall, fixElapsed)
        assertEquals(60_000, age(wall - 60_000, 440_000))
        assertEquals("the GPS clock is two hours behind", 60_000, age(wall - 7_200_000, 440_000))
        assertEquals(0, age(wall, 500_000))
        assertEquals("the clocks are read one after the other", 0, age(wall, 500_010))
        // Seen on an emulator: the time since the boot is the wall clock.
        assertEquals(60_000, age(wall - 60_000, wall - 60_000))
        assertEquals(60_000, age(wall - 60_000, 0))
        // Both are wrong. A position is never older than the boot: Android forgets it then.
        assertEquals(0, age(wall + 5000, wall))
        assertEquals(0, age(wall - 7_200_000, 0))
    }

    @Test fun theTimeFollowsACorrectionOfTheClock() {
        val fix = Fix(1.0, 2.0, timeMs = 1_000_000, elapsedMs = 50_000)
        assertEquals("no change by a few milliseconds", fix, LocationPlan.onClock(fix, 1_010_020, 60_000))
        assertEquals(fix.copy(timeMs = 9_000_000), LocationPlan.onClock(fix, 9_010_000, 60_000))
    }

    @Test fun onlyWhatThePositionHasIsSent() {
        val full = Fix(1.5, -2.25, 1_700_000_000_999, 5, accuracy = 12.5f, altitude = 100.0, speed = 1.5f, bearing = 90f)
        assertEquals(
            mapOf(
                "device.location.latitude" to 1.5,
                "device.location.longitude" to -2.25,
                "device.location.time" to 1_700_000_000.0,
                "device.location.accuracy" to 12.5,
                "device.location.altitude" to 100.0,
                "device.location.speed" to 1.5,
                "device.location.bearing" to 90.0,
            ),
            LocationCollector.readings(full, precise = true).associate { it.def.name to it.value },
        )
        assertEquals(
            listOf("device.location.latitude", "device.location.longitude", "device.location.time"),
            LocationCollector.readings(Fix(0.0, 0.0, 1000, 1), precise = true).map { it.def.name },
        )
        // A place is a value and never an attribute, or each place would be a time series of its own.
        assertTrue(LocationCollector.readings(full, precise = true).all { it.attributes.isEmpty() })
    }

    private val moving = active.copy(maxAgeSeconds = 14_400, moveMaxAgeSeconds = 300)

    @Test fun aMoveMakesTheNextRequestSooner() {
        val p = LocationPlan()
        assertTrue(p.asks(moving, 1_000_000, null))
        p.ended(1_004_000, found = true)
        assertFalse(p.asks(moving, 1_004_000, 1_004_000))
        assertFalse("no move", p.asks(moving, 2_000_000, 1_004_000))
        assertNull(p.lookAt(moving, 2_000_000, 1_004_000))
        p.moved()
        assertTrue("old enough: at once", p.asks(moving, 2_000_000, 1_004_000))
        assertFalse("the next one needs a new move", p.hasMoved)
        assertNull(p.lookAt(moving, 2_001_000, 1_004_000))
    }

    @Test fun aMoveSoonAfterAPositionWaits() {
        val p = LocationPlan()
        assertTrue(p.asks(moving, 1_000_000, null))
        p.moved()
        p.ended(1_004_000, found = true)
        assertFalse(p.asks(moving, 1_004_000, 1_004_000))
        assertEquals(1_304_000L, p.lookAt(moving, 1_004_000, 1_004_000))
        assertFalse(p.asks(moving, 1_100_000, 1_004_000))
        assertEquals("another app has a newer one", 1_450_000L, p.lookAt(moving, 1_200_000, 1_150_000))
        assertTrue(p.asks(moving, 1_450_000, 1_150_000))
    }

    /** In a tunnel each request takes a minute and finds nothing: there is still a pause between them. */
    @Test fun movesWithoutAPositionLeaveAPause() {
        val p = LocationPlan()
        val short = moving.copy(moveMaxAgeSeconds = 60)
        assertTrue(p.asks(short, 1_000_000, null))
        p.moved()
        p.ended(1_060_000, found = false)
        assertEquals(1_120_000L, p.lookAt(short, 1_060_000, null))
        assertTrue("a request that found nothing does not hold up the next one", p.asks(short, 1_120_000, null))
    }

    @Test fun movesCountOnlyForActiveRequestsWithTheirOwnAge() {
        val p = LocationPlan()
        assertTrue(p.asks(moving, 0, null))
        p.moved()
        for (cfg in listOf(moving.copy(moveMaxAgeSeconds = 0), moving.copy(mode = LocationMode.PASSIVE))) {
            assertNull(p.lookAt(cfg, 1_000_000, 0))
            assertFalse(p.asks(cfg, 1_000_000, 0))
        }
        assertEquals("never later than max_age", 900_000L, p.lookAt(moving.copy(maxAgeSeconds = 900, moveMaxAgeSeconds = 3600), 10_000, 0))
    }

    @Test fun distances() {
        fun d(a: Double, b: Double, c: Double, e: Double) = LocationPlan.distance(Fix(a, b, 1, 1), Fix(c, e, 1, 1))
        assertEquals(0.0, d(10.0, 20.0, 10.0, 20.0), 0.0)
        assertEquals("one degree north", 111_195.0, d(0.0, 0.0, 1.0, 0.0), 1.0)
        assertEquals("one degree east at 60 degrees north is half of that", 55_597.0, d(60.0, 10.0, 60.0, 11.0), 5.0)
        assertEquals("over the date line", 111.2, d(0.0, 179.9995, 0.0, -179.9995), 0.1)
        assertEquals("the other side of the earth", 20_015_087.0, d(0.0, 0.0, 0.0, 180.0), 1.0)
    }

    @Test fun smallJumpsKeepThePlace() {
        val p = HeldPlace()
        val a = Fix(10.0, 20.0, timeMs = 1000, elapsedMs = 1, accuracy = 5f, altitude = 100.0)
        val near = Fix(10.0002, 20.0, timeMs = 2000, elapsedMs = 2, accuracy = 9f, altitude = 130.0, speed = 1f)
        assertEquals(a, p.of(a, 50))
        assertEquals(near.copy(latitude = 10.0, altitude = 100.0), p.of(near, 50))
        assertNull("no old value for what is not there", p.of(near.copy(altitude = null), 50).altitude)
        assertEquals("the altitude is not forgotten", 100.0, p.of(near, 50).altitude!!, 0.0)
        assertEquals("small steps", 10.0, p.of(near.copy(latitude = 10.0004), 50).latitude, 0.0)
        val far = near.copy(latitude = 10.0005)
        assertEquals("add up", far, p.of(far, 50))
        assertEquals("from the new place now", 10.0005, p.of(near, 50).latitude, 0.0)
        assertEquals("off", near, p.of(near, 0))
    }

    /** The first position is often from the network, and the GPS comes later. */
    @Test fun aMuchBetterPositionReplacesThePlace() {
        val p = HeldPlace()
        fun at(latitude: Double, accuracy: Float?) = Fix(latitude, 20.0, 1, 1, accuracy)
        p.of(at(10.0, null), 50)
        assertEquals(10.0001, p.of(at(10.0001, 45f), 50).latitude, 0.0)
        assertEquals(10.0001, p.of(at(10.0002, 30f), 50).latitude, 0.0)
        assertEquals(10.0003, p.of(at(10.0003, 5f), 50).latitude, 0.0)
        assertEquals(10.0003, p.of(at(10.0001, 45f), 50).latitude, 0.0)
        assertEquals(10.0003, p.of(at(10.0001, null), 50).latitude, 0.0)
        // The first altitude counts, also when the place came without one.
        assertEquals(130.0, p.of(at(10.0001, 9f).copy(altitude = 130.0), 50).altitude!!, 0.0)
        assertEquals(130.0, p.of(at(10.0001, 9f).copy(altitude = 85.0), 50).altitude!!, 0.0)
    }
}
