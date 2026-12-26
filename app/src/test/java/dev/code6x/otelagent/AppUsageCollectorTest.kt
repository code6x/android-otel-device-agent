package dev.code6x.otelagent

import dev.code6x.otelagent.collect.AppUsageCollector
import dev.code6x.otelagent.collect.ProcessUsage
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.collect.Shell
import dev.code6x.otelagent.collect.ShellCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The samples are real output of emulators with Android 11 and 15 (2026-12-26). */
class AppUsageCollectorTest {
    private fun sample(android: Int) = javaClass.getResource("/shell/ps-usage-android$android.txt")!!.readText()

    private class FakeShell(var output: String = "") : Shell {
        val commands = mutableListOf<ShellCommand>()
        override fun check() = Unit
        override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T = parse(output.lineSequence()).also { commands += cmd }
    }

    private val a = "com.example.a"
    private val b = "com.example.b"
    private val shell = FakeShell()
    private var now = 1_000L
    private var list = listOf(a)
    private val collector = AppUsageCollector(shell, { now }) { list }

    /** A reading with these lines of `ps`: "PID TIME RSS NAME". */
    private fun read(vararg lines: String): List<Reading> {
        shell.output = (listOf("  PID     TIME+    RSS NAME", "    1   0:22.85   7928 init") + lines).joinToString("\n")
        return collector.collect()
    }

    private fun List<Reading>.cpu(pkg: String = a) = single { it.def.name == "device.app.cpu.time" && it.attributes["app.package"] == pkg }

    @Test fun samples() {
        for (android in listOf(11, 15)) {
            val text = sample(android)
            val ui = AppUsageCollector.parse(text.lineSequence(), setOf("com.android.systemui")).single()
            assertTrue("$android: $ui", ui.cpuMs in 1_000..600_000 && ui.rssKb in 50_000..1_000_000 && ui.pid > 100)
            // Each line but the header is understood.
            val names = text.lineSequence().drop(1).filter { it.isNotBlank() }.map { it.trim().split(Regex("\\s+"), 4)[3].substringBefore(':') }
            val processes = text.lineSequence().drop(1).filter { it.isNotBlank() }.count { !it.trim().split(Regex("\\s+"), 4)[3].contains(' ') }
            assertEquals(processes, AppUsageCollector.parse(text.lineSequence(), names.toSet()).size)
        }
    }

    @Test fun times() {
        val lines = sequenceOf(
            "  PID     TIME+    RSS NAME",
            "    1   0:22.85   7928 init",
            "    2   0:00.00      0 com.example.a",
            " 4785  10:11.13 369356 com.example.a:web",
            " 4786 1234:05.99 1 com.example.a",
            "32621 123456:07 196848 com.example.a   ",
            "    7   0:01.00     10 com.example.ab",
            "    8   0:01.00     10 com.example.b",
            "    9     -       - com.example.a",
        )
        assertEquals(
            listOf(
                ProcessUsage(2, a, 0, 0),
                ProcessUsage(4785, "$a:web", 611_130, 369356),
                ProcessUsage(4786, a, (1234 * 60 + 5) * 1000L + 990, 1),
                ProcessUsage(32621, a, (123456 * 60 + 7) * 1000L, 196848),
            ),
            AppUsageCollector.parse(lines, setOf(a)),
        )
    }

    @Test fun cpuStartsAtZeroAndGrowsWithAllProcesses() {
        val first = read("10 5:00.00 100 $a", "11 1:00.00 50 $a:web", "12 9:00.00 70 $b")
        assertEquals(0.0, first.cpu().value, 0.0)
        assertEquals(1_000L, first.cpu().startMs)
        val memory = first.single { it.def.name == "device.app.memory.usage" }
        assertEquals(150 * 1024.0, memory.value, 0.0)
        assertEquals(mapOf("app.package" to a), memory.attributes)
        assertEquals(null, memory.startMs)
        now = 61_000
        val second = read("10 5:01.50 100 $a", "11 1:00.25 50 $a:web", "12 9:30.00 70 $b").cpu()
        assertEquals(1.75, second.value, 1e-9)
        assertEquals(1_000L, second.startMs)
        assertEquals(setOf(ShellCommand.PROCESS_USAGE), shell.commands.toSet())
    }

    @Test fun aNewProcessCountsFromItsStart() {
        read("10 5:00.00 100 $a")
        // Another process id.
        assertEquals(3.0, read("20 0:03.00 100 $a").cpu().value, 1e-9)
        // The same process id with less time.
        assertEquals(5.0, read("20 0:02.00 100 $a").cpu().value, 1e-9)
        // The same process id with another name.
        assertEquals(9.0, read("20 0:04.00 100 $a:web").cpu().value, 1e-9)
    }

    @Test fun anAppThatDoesNotRunKeepsItsCounterAndHasNoMemory() {
        read("10 5:00.00 100 $a")
        read("10 5:02.00 100 $a")
        val r = read("12 9:00.00 70 $b")
        assertEquals(listOf("device.app.cpu.time"), r.map { it.def.name })
        assertEquals(2.0, r.cpu().value, 1e-9)
        assertEquals(3.0, read("13 0:01.00 100 $a").cpu().value, 1e-9)
    }

    @Test fun eachPackageHasItsOwnCounter() {
        read("10 5:00.00 100 $a", "12 9:00.00 70 $b")
        now = 2_000
        list = listOf(a, b, a)
        val r = read("10 5:01.00 100 $a", "12 9:05.00 70 $b")
        assertEquals(4, r.size)
        assertEquals(1.0, r.cpu(a).value, 1e-9)
        assertEquals(0.0, r.cpu(b).value, 0.0)
        assertEquals(2_000L, r.cpu(b).startMs)
        // Taken off the list and back: it starts again.
        list = listOf(b)
        read("10 5:09.00 100 $a", "12 9:06.00 70 $b")
        now = 3_000
        list = listOf(a, b)
        val back = read("10 5:10.00 100 $a", "12 9:07.00 70 $b")
        assertEquals(0.0, back.cpu(a).value, 0.0)
        assertEquals(3_000L, back.cpu(a).startMs)
        assertEquals(2.0, back.cpu(b).value, 1e-9)
    }

    @Test fun aNameThatStartsTheSameIsAnotherApp() {
        list = listOf(a, "${a}b")
        read("10 5:00.00 100 $a", "11 6:00.00 200 ${a}b")
        val r = read("10 5:01.00 100 $a", "11 6:09.00 200 ${a}b")
        assertEquals(1.0, r.cpu(a).value, 1e-9)
        assertEquals(9.0, r.cpu("${a}b").value, 1e-9)
    }

    @Test fun aListThatIsNotCompleteChangesNothing() {
        read("10 600:00.00 100 $a")
        for (text in listOf("", "  PID     TIME+    RSS NAME\n  11   0:01.00     10 $b")) {
            shell.output = text
            assertThrows(IOException::class.java) { collector.collect() }
        }
        assertEquals(3.0, read("10 600:03.00 100 $a").cpu().value, 1e-9)
    }

    @Test fun withoutPackagesNothingRuns() {
        list = emptyList()
        assertTrue(collector.collect().isEmpty())
        assertTrue(shell.commands.isEmpty())
    }

    @Test fun theCounterDoesNotStartInTheFuture() {
        now = 9_000
        read("10 5:00.00 100 $a")
        now = 1_000
        assertEquals(1_000L, read("10 5:00.00 100 $a").cpu().startMs)
        now = 2_000
        assertEquals(1_000L, read("10 5:00.00 100 $a").cpu().startMs)
    }
}
