package dev.code6x.otelagent

import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.code6x.otelagent.collect.AppEnd
import dev.code6x.otelagent.collect.AppExit
import dev.code6x.otelagent.collect.AppExitsCollector
import dev.code6x.otelagent.collect.AppExitsCollector.Seen
import dev.code6x.otelagent.collect.AppExitsCollector.State
import dev.code6x.otelagent.collect.AppNetworkHistory
import dev.code6x.otelagent.collect.Collectors
import dev.code6x.otelagent.collect.LogEntry
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.collect.Shell
import dev.code6x.otelagent.collect.ShellCommand
import dev.code6x.otelagent.config.AgentConfig
import dev.code6x.otelagent.config.ConfigLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Locale
import java.util.TimeZone

/** The samples are real output of emulators with Android 11 and 15 (2026-12-26), cut to a few packages. */
class AppExitsCollectorTest {
    // The zone of the samples. Not the one of the computer that runs the tests.
    private val format = SimpleDateFormat(AppExitsCollector.TIME_FORMAT, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("GMT+05:00") }
    private fun time(text: String): Long? = format.parse(text, ParsePosition(0))?.time
    private val clock = "com.android.deskclock"

    private fun parse(text: String, vararg packages: String) =
        AppExitsCollector.parse(text.lineSequence(), packages.toSet(), ::time)

    private fun sample(android: Int) = javaClass.getResource("/shell/exit-info-android$android.txt")!!.readText()

    private fun ms(time: String) = Instant.parse(time).toEpochMilli()

    /** Each end has its own process id, unless the test says something else. */
    private fun end(timeMs: Long, reason: Int = 4, pid: Int = timeMs.toInt()) =
        AppEnd("com.example.a", "com.example.a", pid, "unknown", AppExit(timeMs, reason, 100, 0))

    private fun seen(vararg times: Long) = times.map { Seen(it.toInt(), it) }

    @Test fun android15() {
        val expected = listOf(
            AppEnd(clock, clock, 2081, "kill_background", AppExit(ms("2026-12-26T11:40:07.801Z"), 10, 400, 0)),
            AppEnd(clock, clock, 1924, "force_stop", AppExit(ms("2026-12-26T11:39:58.157Z"), 10, 100, 0)),
            AppEnd(clock, clock, 1618, "unknown", AppExit(ms("2026-12-26T11:39:49.437Z"), 4, 100, 0)),
        )
        assertEquals(expected, parse(sample(15), clock))
    }

    @Test fun android11HasOneFieldPerLineAndNoSubreason() {
        val expected = listOf(
            AppEnd(clock, clock, 2569, "unknown", AppExit(ms("2026-12-26T11:40:32.587Z"), 10, 400, 0)),
            AppEnd(clock, clock, 2210, "unknown", AppExit(ms("2026-12-26T11:40:22.750Z"), 10, 100, 0)),
            AppEnd(clock, clock, 1388, "unknown", AppExit(ms("2026-12-26T11:40:06.261Z"), 4, 100, 0)),
        )
        assertEquals(expected, parse(sample(11), clock))
    }

    @Test fun onlyListedPackages() {
        assertTrue(parse(sample(15), "com.example.a").isEmpty())
        assertTrue(parse(sample(15)).isEmpty())
        assertEquals(listOf(6), parse(sample(15), "com.android.systemui").map { it.exit.reason })
        // A name that only starts the same.
        assertTrue(parse(sample(15), "com.android.desk").isEmpty())
    }

    private val header = "ACTIVITY MANAGER PROCESS EXIT INFO (dumpsys activity exit-info)\n"

    private fun block(process: String, description: String = "null") = header + """
        |  package: com.example.a
        |    Historical Process Exit for uid=10290
        |        ApplicationExitInfo #0:
        |          timestamp=2026-12-24 20:32:38.355 pid=6299 realUid=10290 packageUid=10290 definingUid=10290 user=0
        |          process=$process reason=2 (SIGNALED) subreason=0 (UNKNOWN) status=9
        |          importance=125 pss=0,00 rss=0,00 description=$description state=empty trace=null
        |""".trimMargin()

    @Test fun aProcessBelongsToThePackageInItsName() {
        val e = parse(block("com.example.a:remote"), "com.example.a", "com.example.web").single()
        assertEquals("com.example.a:remote", e.process)
        assertEquals("com.example.a", e.pkg)
        assertEquals(9, e.exit.status)
        // An app that shows a web page: the process is of the web view, and that is not listed here.
        assertTrue(parse(block("com.example.web:sandboxed_process0:org.example.Service:0"), "com.example.a").isEmpty())
        // The same end below two packages counts once.
        assertEquals(1, parse(block("com.example.a") + block("com.example.a"), "com.example.a").size)
    }

    @Test fun theDescriptionIsNotRead() {
        val text = "stop process=com.example.b reason=4 (X) status=7 importance=100 description=timestamp=1"
        val e = parse(block("com.example.a", text), "com.example.a", "com.example.b").single()
        assertEquals(AppEnd("com.example.a", "com.example.a", 6299, "unknown", AppExit(ms("2026-12-24T15:32:38.355Z"), 2, 125, 9)), e)
        assertTrue(AppExitsCollector.log(e).toString().contains("com.example.b").not())
    }

    @Test fun brokenTextIsSkipped() {
        val noTime = block("com.example.a").replace(Regex("timestamp=\\S+ \\S+"), "timestamp=soon")
        assertTrue(parse(noTime, "com.example.a").isEmpty())
        // The first end is cut: nothing of it goes into the next one.
        val cut = block("com.example.b").lineSequence().take(6).joinToString("\n") + "\n        ApplicationExitInfo #1:\n          importance=100"
        assertTrue(parse(cut, "com.example.b").isEmpty())
    }

    @Test fun outputThatIsNotCompleteIsAnError() {
        assertTrue(parse(header, clock).isEmpty())
        for (text in listOf("", "Bad activity command, or no activities match: exit-info", block("com.example.a") + "\n*** SERVICE 'activity' DUMP TIMEOUT (10000ms) EXPIRED ***")) {
            assertThrows(IOException::class.java) { parse(text, "com.example.a") }
        }
    }

    @Test fun theFirstReadingSendsOldEndsButDoesNotCountThem() {
        val (state, new) = AppExitsCollector.update(null, listOf(end(20), end(10)), 100)
        assertEquals(listOf(10L, 20L), new.map { it.exit.timeMs })
        assertEquals(State(100, emptyMap(), seen(10, 20)), state)
    }

    @Test fun eachEndCountsOnce() {
        val first = AppExitsCollector.update(null, listOf(end(10)), 100).first
        val (second, new) = AppExitsCollector.update(first, listOf(end(120, 6), end(111), end(110), end(10)), 200)
        assertEquals(listOf(110L, 111L, 120L), new.map { it.exit.timeMs })
        assertEquals(State(100, mapOf("crash" to 2, "anr" to 1), seen(10, 110, 111, 120)), second)
        assertEquals(second to emptyList<AppEnd>(), AppExitsCollector.update(second, listOf(end(120, 6), end(111), end(110), end(10)), 300))
    }

    @Test fun aCrashThatAndroidNotesTwiceCountsOnce() {
        val start = State(0, emptyMap(), emptyList())
        // Android 11 to 15: the time changes in the same record when the crash dialog closes.
        val (dialog, first) = AppExitsCollector.update(start, listOf(end(1_000, pid = 7)), 60_000)
        assertEquals(1, first.size)
        val (closed, second) = AppExitsCollector.update(dialog, listOf(end(301_000, pid = 7)), 360_000)
        assertTrue(second.isEmpty())
        assertEquals(mapOf("crash" to 1), closed.counts)
        // Later versions: a second record with the same process id.
        val (both, new) = AppExitsCollector.update(start, listOf(end(301_000, pid = 7), end(1_000, pid = 7)), 360_000)
        assertEquals(listOf(1_000L), new.map { it.exit.timeMs })
        assertEquals(mapOf("crash" to 1), both.counts)
        assertTrue(AppExitsCollector.update(both, listOf(end(301_000, pid = 7), end(1_000, pid = 7)), 420_000).second.isEmpty())
        // The same process id much later, for example after a reboot, is another process.
        assertEquals(1, AppExitsCollector.update(both, listOf(end(1_000_000, pid = 7)), 1_100_000).second.size)
    }

    @Test fun theCounterDoesNotStartInTheFuture() {
        // The clock was ahead at the first reading.
        val first = AppExitsCollector.update(null, emptyList(), 9_000).first
        val second = AppExitsCollector.update(first, emptyList(), 1_000).first
        assertEquals(1_000L, second.startMs)
        assertEquals(1_000L, AppExitsCollector.update(second, emptyList(), 2_000).first.startMs)
    }

    @Test fun aClockThatWasSetBackChangesNothing() {
        val first = AppExitsCollector.update(null, listOf(end(5000)), 6000).first
        // The clock is now before the end of 5000. That one is not new, but the one of 1000 is.
        val (second, new) = AppExitsCollector.update(first, listOf(end(1000), end(5000)), 1100)
        assertEquals(listOf(1000L), new.map { it.exit.timeMs })
        assertTrue(AppExitsCollector.update(second, listOf(end(1000), end(5000)), 1200).second.isEmpty())
    }

    @Test fun endsThatAreNotListedForAWhileAreNotNewLater() {
        val first = AppExitsCollector.update(null, listOf(end(10), end(20)), 100).first
        val empty = AppExitsCollector.update(first, emptyList(), 200).first
        assertTrue(AppExitsCollector.update(empty, listOf(end(10), end(20)), 300).second.isEmpty())
    }

    @Test fun theListOfSeenEndsDoesNotGrowForever() {
        var state = AppExitsCollector.update(null, emptyList(), 0).first
        for (i in 1L..500) state = AppExitsCollector.update(state, (i..i + 15).map { end(it) }, i).first
        assertEquals(66, state.seen.size)
        assertEquals(mapOf("crash" to 515), state.counts)
    }

    @Test fun theStateSurvivesARestart() {
        val full = State(100, mapOf("crash" to 2, "anr" to 1), seen(10, 20))
        assertEquals(full, State.parse(full.text()))
        val empty = State(100, emptyMap(), emptyList())
        assertEquals(empty, State.parse(empty.text()))
        assertNull(State.parse(null))
        assertNull(State.parse("other"))
    }

    @Test fun theBadReasonsAreAlwaysSent() {
        val r = AppExitsCollector.readings("com.example.a", State(100, mapOf("user_requested" to 3, "crash" to 1), emptyList()))
        assertEquals(
            mapOf("crash" to 1.0, "crash_native" to 0.0, "anr" to 0.0, "low_memory" to 0.0, "user_requested" to 3.0),
            r.associate { it.attributes["device.app.exit.reason"] to it.value },
        )
        assertTrue(r.all { it.startMs == 100L && it.attributes["app.package"] == "com.example.a" })
    }

    @Test fun logRecord() {
        val e = AppEnd("com.example.a", "com.example.a:remote", 7, "force_stop", AppExit(5000, 10, 125, 0))
        assertEquals(
            LogEntry(
                "device.app.exit",
                "app com.example.a ended: user_requested",
                mapOf(
                    "app.package" to "com.example.a",
                    "device.app.exit.process" to "com.example.a:remote",
                    "device.app.exit.reason" to "user_requested",
                    "device.app.exit.subreason" to "force_stop",
                    "device.app.exit.importance" to "foreground_service",
                    "device.app.exit.status" to "0",
                ),
                5000,
            ),
            AppExitsCollector.log(e),
        )
    }

    /** Only what the collector uses. */
    private class Prefs(val saved: MutableMap<String, String> = mutableMapOf()) : SharedPreferences {
        var commits = 0
        override fun getString(key: String, def: String?): String? = saved[key] ?: def
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val new = mutableMapOf<String, String>()
            override fun putString(key: String, value: String?) = apply { new[key] = value!! }
            override fun commit(): Boolean { saved += new; commits++; return true }
            override fun apply() = error("not used")
            override fun putStringSet(key: String, values: MutableSet<String>?) = error("not used")
            override fun putInt(key: String, value: Int) = error("not used")
            override fun putLong(key: String, value: Long) = error("not used")
            override fun putFloat(key: String, value: Float) = error("not used")
            override fun putBoolean(key: String, value: Boolean) = error("not used")
            override fun remove(key: String) = error("not used")
            override fun clear() = error("not used")
        }
        override fun getAll() = error("not used")
        override fun getStringSet(key: String, def: MutableSet<String>?) = error("not used")
        override fun getInt(key: String, def: Int) = error("not used")
        override fun getLong(key: String, def: Long) = error("not used")
        override fun getFloat(key: String, def: Float) = error("not used")
        override fun getBoolean(key: String, def: Boolean) = error("not used")
        override fun contains(key: String) = error("not used")
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = error("not used")
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = error("not used")
    }

    private class FakeShell(var output: String) : Shell {
        val commands = mutableListOf<ShellCommand>()
        override fun check() = Unit
        override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T = parse(output.lineSequence()).also { commands += cmd }
    }

    private fun values(r: List<Reading>) =
        r.filter { it.value != 0.0 }.associate { "${it.attributes["app.package"]} ${it.attributes["device.app.exit.reason"]}" to it.value }

    @Test fun aWholeReading() {
        val prefs = Prefs()
        val shell = FakeShell(sample(15).lineSequence().take(10).joinToString("\n"))
        fun collector(sdk: Int = 30) = AppExitsCollector(prefs, shell, sdk, { ::time }) { listOf(clock, "com.android.systemui", clock) }

        // The first reading: old ends are sent as log records and not counted.
        val c = collector()
        assertEquals(8, c.collect().size)
        assertEquals(listOf("com.android.systemui"), c.takeLogs().map { it.attributes["app.package"] })
        assertTrue(c.takeLogs().isEmpty())

        // New ends of the other app, each app has its own counter.
        shell.output = sample(15)
        assertEquals(mapOf("$clock crash" to 1.0, "$clock user_requested" to 2.0), values(c.collect()))
        assertEquals(listOf("crash", "user_requested", "user_requested"), c.takeLogs().map { it.attributes["device.app.exit.reason"] })
        assertEquals(2, prefs.commits)

        // After a restart of the app: the same counters, nothing is new, and nothing is written.
        val later = collector()
        assertEquals(mapOf("$clock crash" to 1.0, "$clock user_requested" to 2.0), values(later.collect()))
        assertTrue(later.takeLogs().isEmpty())
        assertEquals(2, prefs.commits)
        assertEquals(setOf(ShellCommand.EXIT_INFO), shell.commands.toSet())
        assertEquals(3, shell.commands.size)

        // Android 10 does not know the command.
        assertTrue(collector(sdk = 29).collect().isEmpty())
        assertEquals(3, shell.commands.size)
    }

    @Test fun anErrorChangesNothing() {
        val prefs = Prefs()
        val shell = FakeShell("")
        val c = AppExitsCollector(prefs, shell, 35, { ::time }) { listOf(clock) }
        assertThrows(IOException::class.java) { c.collect() }
        assertTrue(prefs.saved.isEmpty())
        // The first good reading is still the first one: its old ends do not count.
        shell.output = sample(15)
        assertTrue(values(c.collect()).isEmpty())
    }

    @Test fun eachCollectorOfTheConfigIsThere() {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = Prefs()
        }
        val names = Collectors.create(context, FakeShell("")) { ConfigLoader.load(emptyList()).config }.map { it.name }
        // App network usage has its own schedule.
        assertEquals(AgentConfig.COLLECTORS.toSet() - AppNetworkHistory.NAME, names.toSet())
    }
}
