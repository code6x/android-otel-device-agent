package dev.code6x.otelagent

import dev.code6x.otelagent.collect.BatteryCapacityCollector
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.collect.Shell
import dev.code6x.otelagent.collect.ShellCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class BatteryCapacityCollectorTest {
    private fun sample(android: Int) = javaClass.getResource("/shell/batterystats-usage-android$android.txt")!!.readText()

    private fun parse(text: String) = BatteryCapacityCollector.parse(text.lineSequence())

    private fun learned(min: Double, max: Double) = listOf(
        Reading(Metrics.BATTERY_CAPACITY, min, mapOf("device.battery.capacity.learned" to "min")),
        Reading(Metrics.BATTERY_CAPACITY, max, mapOf("device.battery.capacity.learned" to "max")),
    )

    @Test fun samples() {
        assertEquals(learned(3.0, 3.0), parse(sample(15)))
        assertEquals(learned(0.3, 0.3), parse(sample(11)))
    }

    @Test fun wornBattery() {
        // The estimated capacity (5000 mAh) is not sent. Android 8.0 has no field after the two.
        assertEquals(learned(2.006, 2.046), parse("9,0,l,bt,0,1,1,1,1,1798299455941,0,0,5000,2006000,2046000"))
    }

    @Test fun phoneWithoutTheValue() {
        val start = "9,0,l,bt,0,1,1,1,1,1798299455941,0,0,5000"
        assertTrue(parse("$start,0,0,0").isEmpty())
        assertTrue(parse("$start,-1,-1,0").isEmpty())
        assertTrue(parse(start).isEmpty())
        // The phone gave no value for a moment: only the lowest one is wrong.
        assertEquals(listOf(Reading(Metrics.BATTERY_CAPACITY, 2.046, mapOf("device.battery.capacity.learned" to "max"))), parse("$start,0,2046000,0"))
    }

    @Test fun badOutput() {
        assertThrows(IOException::class.java) { parse("") }
        assertThrows(IOException::class.java) { parse("Can't find service: batterystats") }
        // Free text of an app is not the head line.
        assertThrows(IOException::class.java) { parse("9,hsp,1,10148,\"a,l,bt,b\"") }
        val head = "9,0,l,bt,0,1,1,1,1,1798299455941,0,0,5000,2006000,2046000,0"
        for (cut in listOf("*** SERVICE 'batterystats' DUMP TIMEOUT (25000ms) EXPIRED ***", "Exception occurred while dumping:")) {
            assertEquals("the output is cut", assertThrows(IOException::class.java) { parse("$head\n$cut") }.message)
        }
    }

    @Test fun command() {
        val commands = mutableListOf<ShellCommand>()
        val shell = object : Shell {
            override fun check() = Unit
            override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T {
                commands += cmd
                return parse(sample(15).lineSequence())
            }
        }
        assertEquals(learned(3.0, 3.0), BatteryCapacityCollector(shell).collect())
        assertEquals(listOf(ShellCommand.BATTERY_USAGE), commands)
        assertEquals("A.h", Metrics.BATTERY_CAPACITY.unit)
    }
}
