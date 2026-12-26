package dev.code6x.otelagent

import dev.code6x.otelagent.collect.AppExit
import dev.code6x.otelagent.collect.ExitReasons
import dev.code6x.otelagent.collect.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class ExitReasonsTest {
    private fun exit(timeMs: Long, reason: Int = 3, importance: Int = 125, status: Int = 0) =
        AppExit(timeMs, reason, importance, status)

    @Test fun reasonNames() {
        val names = listOf(
            "unknown", "exit_self", "signaled", "low_memory", "crash", "crash_native", "anr",
            "initialization_failure", "permission_change", "excessive_resource_usage", "user_requested",
            "user_stopped", "dependency_died", "other", "freezer", "package_state_change", "package_updated",
        )
        assertEquals(names, (0..16).map { ExitReasons.reasonName(it) })
        // A reason of a later Android version.
        assertEquals("unknown", ExitReasons.reasonName(17))
        assertEquals("unknown", ExitReasons.reasonName(-1))
    }

    @Test fun importanceNames() {
        val names = mapOf(
            100 to "foreground", 125 to "foreground_service", 200 to "visible", 230 to "perceptible",
            300 to "service", 325 to "top_sleeping", 350 to "cant_save_state", 400 to "cached",
            500 to "empty", 1000 to "gone", 0 to "unknown", 999 to "unknown",
        )
        for ((value, name) in names) assertEquals(name, ExitReasons.importanceName(value))
    }

    @Test fun logRecordHasOnlyFixedNamesAndNumbers() {
        assertEquals(
            LogEntry(
                "device.agent.exit",
                "app stopped: signaled",
                mapOf(
                    "device.agent.exit.reason" to "signaled",
                    "device.agent.exit.importance" to "foreground_service",
                    "device.agent.exit.status" to "9",
                ),
                5000,
            ),
            ExitReasons.log(exit(5000, reason = 2, status = 9)),
        )
    }

    @Test fun firstRunSendsAllOldestFirst() {
        val sent = mutableListOf<Long>()
        val saved = ExitReasons.send(listOf(exit(30), exit(10), exit(20)), null) { sent += it.timeMs }
        assertEquals(listOf(10L, 20L, 30L), sent)
        assertEquals(30L, saved)
    }

    @Test fun eachExitIsSentOnce() {
        val sent = mutableListOf<Long>()
        val saved = ExitReasons.send(listOf(exit(20), exit(10)), null) { sent += it.timeMs }
        // The next start: Android still has the old exits.
        assertEquals(saved, ExitReasons.send(listOf(exit(20), exit(10)), saved) { sent += it.timeMs })
        assertEquals(listOf(10L, 20L), sent)
        assertEquals(30L, ExitReasons.send(listOf(exit(30), exit(20), exit(10)), saved) { sent += it.timeMs })
        assertEquals(listOf(10L, 20L, 30L), sent)
    }

    @Test fun nothingNewKeepsTheSavedTime() {
        assertEquals(null, ExitReasons.send(emptyList(), null) { error("nothing to send") })
        assertEquals(50L, ExitReasons.send(listOf(exit(40)), 50) { error("nothing to send") })
    }

    @Test fun anExitThatWasNotQueuedIsSentAtTheNextStart() {
        val exits = listOf(exit(30), exit(20), exit(10))
        val sent = mutableListOf<Long>()
        val saved = ExitReasons.send(exits, null) {
            if (it.timeMs == 20L) throw java.io.IOException("disk full")
            sent += it.timeMs
        }
        assertEquals(10L, saved)
        assertEquals(30L, ExitReasons.send(exits, saved) { sent += it.timeMs })
        assertEquals(listOf(10L, 20L, 30L), sent)
    }

    @Test fun exitsOfTheSameTimeAreNotLost() {
        val exits = listOf(exit(10, reason = 4), exit(10, reason = 6))
        var calls = 0
        val saved = ExitReasons.send(exits, null) { if (++calls == 2) throw java.io.IOException("disk full") }
        assertEquals(null, saved)
    }
}
