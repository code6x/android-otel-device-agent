package dev.code6x.otelagent

import dev.code6x.otelagent.collect.EnvironmentCollector
import dev.code6x.otelagent.collect.EnvironmentSensor
import dev.code6x.otelagent.collect.EnvironmentSensor.HUMIDITY
import dev.code6x.otelagent.collect.EnvironmentSensor.LIGHT
import dev.code6x.otelagent.collect.EnvironmentSensor.PRESSURE
import dev.code6x.otelagent.collect.EnvironmentSensor.TEMPERATURE
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.SensorRound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class EnvironmentTest {
    /** Sensors that give [answers] as soon as they are on. */
    private class Fake(val answers: Map<EnvironmentSensor, List<Float>>) : SensorRound.Switch {
        lateinit var round: SensorRound
        val on: MutableSet<EnvironmentSensor> = ConcurrentHashMap.newKeySet()
        val asked = CopyOnWriteArrayList<EnvironmentSensor>()
        var broken: EnvironmentSensor? = null
        var refused: EnvironmentSensor? = null
        var now = 1_000_000L

        override fun on(sensor: EnvironmentSensor): Boolean {
            check(sensor != broken) { "broken" }
            asked += sensor
            if (sensor == refused) return false
            on += sensor
            answers[sensor]?.forEach { round.got(sensor, it) }
            return true
        }

        override fun off(sensor: EnvironmentSensor) {
            on -= sensor
        }
    }

    private fun fake(vararg answers: Pair<EnvironmentSensor, List<Float>>) = Fake(answers.toMap()).also { f -> f.round = SensorRound(f) { f.now } }

    /** The numbers are those of Android's Sensor.TYPE_ constants. */
    @Test fun sensorsAndUnits() {
        assertEquals(listOf(5 to "lx", 6 to "hPa", 13 to "Cel", 12 to "1"), listOf(LIGHT, PRESSURE, TEMPERATURE, HUMIDITY).map { it.type to it.def.unit })
        assertTrue(Metrics.ALL.containsAll(EnvironmentSensor.entries.map { it.def }))
        assertEquals(
            mapOf("device.environment.illuminance" to 120.0, "device.environment.pressure" to 1013.25, "device.environment.temperature" to -4.5, "device.environment.humidity" to 0.5),
            EnvironmentCollector.readings(mapOf(LIGHT to 120f, PRESSURE to 1013.25f, TEMPERATURE to -4.5f, HUMIDITY to 50f)).associate { it.def.name to it.value },
        )
    }

    @Test(timeout = 10_000) fun theFirstPossibleValueCounts() {
        val f = fake(LIGHT to listOf(Float.NaN, -1e30f, Float.POSITIVE_INFINITY, -1f, 0f, 7f), PRESSURE to listOf(1000f))
        assertEquals(mapOf(LIGHT to 0f, PRESSURE to 1000f), f.round.read(listOf(LIGHT, PRESSURE), 60_000))
        assertEquals(emptySet<EnvironmentSensor>(), f.on)
    }

    /** The other thread waits until the light sensor is off: with a sensor that stays on, this never ends. */
    @Test(timeout = 10_000) fun aSensorIsOffWhileOthersAreStillWaitedFor() {
        val f = fake(LIGHT to listOf(5f))
        val t = thread(isDaemon = true) {
            while (PRESSURE !in f.asked || LIGHT in f.on) Thread.sleep(5)
            f.round.got(PRESSURE, 1000f)
        }
        assertEquals(mapOf(LIGHT to 5f, PRESSURE to 1000f), f.round.read(listOf(LIGHT, PRESSURE), 60_000))
        t.join()
    }

    @Test(timeout = 10_000) fun aSensorThatDoesNotAnswerEndsAtTheLimit() {
        val f = fake(PRESSURE to listOf(1000f))
        val start = System.nanoTime()
        assertEquals(mapOf(PRESSURE to 1000f), f.round.read(listOf(LIGHT, PRESSURE), 80))
        assertTrue(System.nanoTime() - start >= 80_000_000)
        assertEquals("it is off", emptySet<EnvironmentSensor>(), f.on)
        f.round.got(LIGHT, 9f)
        assertEquals("a late value is not kept", mapOf(PRESSURE to 1000f), f.round.read(listOf(LIGHT, PRESSURE), 1))
    }

    @Test(timeout = 10_000) fun allAreOffAfterAFault() {
        val f = fake()
        f.broken = PRESSURE
        assertThrows(IllegalStateException::class.java) { f.round.read(listOf(LIGHT, PRESSURE), 60_000) }
        assertEquals(emptySet<EnvironmentSensor>(), f.on)
    }

    @Test(timeout = 10_000) fun doesNotWaitForASensorThatCannotBeTurnedOn() {
        val f = fake(PRESSURE to listOf(1000f))
        f.refused = LIGHT
        assertEquals(mapOf(PRESSURE to 1000f), f.round.read(listOf(LIGHT, PRESSURE), 60_000))
    }

    @Test(timeout = 10_000) fun aSilentSensorIsAskedOnlyNowAndThen() {
        val f = fake(PRESSURE to listOf(1000f))
        fun read(times: Int): Int {
            f.asked.clear()
            repeat(times) {
                f.round.read(listOf(LIGHT, PRESSURE), 1)
                f.now += 60_000
            }
            assertEquals(times, f.asked.count { it == PRESSURE })
            return f.asked.count { it == LIGHT }
        }
        assertEquals("three times, then not for an hour", 3, read(62))
        assertEquals("then once in an hour", 2, read(120))
        f.round.forget()
        assertEquals(3, read(10))
    }
}
