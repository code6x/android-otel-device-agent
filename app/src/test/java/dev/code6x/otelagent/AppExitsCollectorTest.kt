package dev.code6x.otelagent

import dev.code6x.otelagent.collect.AppEnd
import dev.code6x.otelagent.collect.AppExit
import dev.code6x.otelagent.collect.AppExitsCollector
import dev.code6x.otelagent.collect.AppExitsCollector.State
import dev.code6x.otelagent.collect.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.TimeZone

/** The samples are real output of emulators with Android 11 and 15 (2026-12-26), cut to a few packages. */
class AppExitsCollectorTest {
    private val zone = TimeZone.getTimeZone("GMT+02:00")
    private val clock = "com.android.deskclock"

    private fun parse(text: String, vararg packages: String) =
        AppExitsCollector.parse(text.lineSequence(), packages.toSet(), zone)

    private fun sample(android: Int) = javaClass.getResource("/shell/exit-info-android$android.txt")!!.readText()

    private fun ms(time: String) = Instant.parse(time).toEpochMilli()

    private fun end(timeMs: Long, reason: Int = 4) = AppEnd("com.example.a", "com.example.a", "unknown", AppExit(timeMs, reason, 100, 0))

    @Test fun android15() {
        val expected = listOf(
            AppEnd(clock, clock, "kill_background", AppExit(ms("2026-12-26T14:40:07.801Z"), 10, 400, 0)),
            AppEnd(clock, clock, "force_stop", AppExit(ms("2026-12-26T14:39:58.157Z"), 10, 100, 0)),
            AppEnd(clock, clock, "unknown", AppExit(ms("2026-12-26T14:39:49.437Z"), 4, 100, 0)),
        )
        assertEquals(expected, parse(sample(15), clock))
    }

    @Test fun android11HasOneFieldPerLineAndNoSubreason() {
        val expected = listOf(
            AppEnd(clock, clock, "unknown", AppExit(ms("2026-12-26T14:40:32.587Z"), 10, 400, 0)),
            AppEnd(clock, clock, "unknown", AppExit(ms("2026-12-26T14:40:22.750Z"), 10, 100, 0)),
            AppEnd(clock, clock, "unknown", AppExit(ms("2026-12-26T14:40:06.261Z"), 4, 100, 0)),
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

    private fun block(process: String, description: String = "null") = """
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
        assertEquals(AppEnd("com.example.a", "com.example.a", "unknown", AppExit(ms("2026-12-24T18:32:38.355Z"), 2, 125, 9)), e)
        assertTrue(AppExitsCollector.log(e).toString().contains("com.example.b").not())
    }

    @Test fun brokenTextIsSkipped() {
        assertTrue(parse("Bad activity command, or no activities match: exit-info", clock).isEmpty())
        val noTime = block("com.example.a").replace(Regex("timestamp=\\S+ \\S+"), "timestamp=soon")
        assertTrue(parse(noTime, "com.example.a").isEmpty())
        // The first end is cut: nothing of it goes into the next one.
        val cut = block("com.example.b").lineSequence().take(5).joinToString("\n") + "\n        ApplicationExitInfo #1:\n          importance=100"
        assertTrue(parse(cut, "com.example.b").isEmpty())
    }

    @Test fun theFirstReadingSendsOldEndsButDoesNotCountThem() {
        val (state, new) = AppExitsCollector.update(null, listOf(end(20), end(10)), 100)
        assertEquals(listOf(10L, 20L), new.map { it.exit.timeMs })
        assertEquals(State(100, emptyMap(), listOf(10, 20)), state)
    }

    @Test fun eachEndCountsOnce() {
        val first = AppExitsCollector.update(null, listOf(end(10)), 100).first
        val (second, new) = AppExitsCollector.update(first, listOf(end(120, 6), end(110), end(110), end(10)), 200)
        assertEquals(listOf(110L, 110L, 120L), new.map { it.exit.timeMs })
        assertEquals(State(100, mapOf("crash" to 2, "anr" to 1), listOf(10, 110, 120)), second)
        assertEquals(second to emptyList<AppEnd>(), AppExitsCollector.update(second, listOf(end(120, 6), end(110), end(10)), 300))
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
        val full = State(100, mapOf("crash" to 2, "anr" to 1), listOf(10, 20))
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
        val e = AppEnd("com.example.a", "com.example.a:remote", "force_stop", AppExit(5000, 10, 125, 0))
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
}
