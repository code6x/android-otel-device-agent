package dev.code6x.otelagent

import dev.code6x.otelagent.collect.AppBatteryCollector
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.collect.Shell
import dev.code6x.otelagent.collect.ShellCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The samples are real output of emulators with Android 11 and 15 on battery (2026-12-26), cut to a part of the lines. */
class AppBatteryCollectorTest {
    private fun sample(android: Int) = javaClass.getResource("/shell/batterystats-usage-android$android.txt")!!.readText()

    private fun parse(text: String, vararg packages: String) = AppBatteryCollector.parse(text.lineSequence(), packages.toSet())

    private val head = "9,0,l,bt,0,20140,20140,20140,20140,1798299455941,0,0,10,3000000,3000000,0"

    @Test fun samples() {
        assertEquals(mapOf("com.android.deskclock" to 0.000178, "com.android.systemui" to 0.000417), parse(sample(15), "com.android.deskclock", "com.android.systemui", "com.example.none"))
        assertEquals(mapOf("com.android.deskclock" to 0.0000438, "com.android.systemui" to 0.000109), parse(sample(11), "com.android.deskclock", "com.android.systemui"))
    }

    @Test fun usersAndSharedIds() {
        val text = """
            9,0,i,uid,10290,com.example.a
            9,0,i,uid,10291,com.example.b
            9,0,i,uid,10291,com.example.c
            9,0,i,uid,10292,com.example.d
            $head
            9,10290,l,pwi,uid,1.5,0,0,0.0299
            9,1010290,l,pwi,uid,322,0,0,0
            9,10291,l,pwi,uid,2,0,0,0
            9,10290,l,pwi,cpu,99,0,0,0
            9,10290,u,pwi,uid,99,0,0,0
        """.trimIndent()
        // a: the same app in a work profile counts too. b and c share an id. d used nothing.
        val expected = mapOf("com.example.a" to 323.5, "com.example.b" to 2.0, "com.example.d" to 0.0)
        assertEquals(expected, parse(text, "com.example.a", "com.example.b", "com.example.d"))
        assertTrue(parse(text, "com.example").isEmpty())
    }

    @Test fun linesThatAreBrokenAreSkipped() {
        val text = "9,0,i,uid,x,com.example.a\n9,0,i,uid,10290\n9,x,l,pwi,uid,1\n9,10290,l,pwi,uid\n9,0,i,uid,10290,com.example.a\n$head\n9,10290,l,pwi,uid,?\n9,10290,l,pwi,uid,3"
        assertEquals(mapOf("com.example.a" to 3.0), parse(text, "com.example.a"))
    }

    @Test fun outputThatIsNotCompleteIsAnError() {
        for (text in listOf("", "9,0,i,uid,10290,com.example.a", "$head\n*** SERVICE 'batterystats' DUMP TIMEOUT (25000ms) EXPIRED ***", "$head\nException occurred while dumping:\njava.lang.IllegalStateException")) {
            assertThrows(IOException::class.java) { parse(text, "com.example.a") }
        }
    }

    @Test fun aWholeReading() {
        val commands = mutableListOf<ShellCommand>()
        val shell = object : Shell {
            override fun check() = Unit
            override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T {
                commands += cmd
                return parse("9,0,i,uid,10290,com.example.a\n$head\n9,10290,l,pwi,uid,1500,0,0,0".lineSequence())
            }
        }
        var list = listOf("com.example.a", "com.example.none", "com.example.a")
        val collector = AppBatteryCollector(shell) { list }
        // No start time: a gauge.
        assertEquals(listOf(Reading(Metrics.APP_BATTERY_USAGE, 1.5, mapOf("app.package" to "com.example.a"))), collector.collect())
        assertEquals("A.h", Metrics.APP_BATTERY_USAGE.unit)
        assertEquals(listOf(ShellCommand.BATTERY_USAGE), commands)
        list = emptyList()
        assertTrue(collector.collect().isEmpty())
        assertEquals(1, commands.size)
    }
}
