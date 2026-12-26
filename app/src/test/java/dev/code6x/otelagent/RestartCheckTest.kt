package dev.code6x.otelagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RestartCheckTest {
    private val done = mutableListOf<String>()

    private fun run(wanted: Boolean, running: Boolean, start: () -> Unit = {}): List<String> {
        RestartCheck.run(
            wanted, running,
            cancelJob = { done += "cancel job" },
            start = { done += "start"; start() },
            refused = { done += "refused: ${it.message}" },
        )
        return done
    }

    @Test fun startsAWantedServiceThatDoesNotRun() =
        assertEquals(listOf("start"), run(wanted = true, running = false))

    @Test fun doesNothingWhileTheServiceRuns() =
        assertEquals(emptyList<String>(), run(wanted = true, running = true))

    @Test fun afterStopItOnlyCancelsTheJob() =
        assertEquals(listOf("cancel job"), run(wanted = false, running = false))

    @Test fun neverStartsWhenNotWantedAlsoWhileTheServiceStillRuns() =
        assertEquals(listOf("cancel job"), run(wanted = false, running = true))

    /** Android 12+: ForegroundServiceStartNotAllowedException is an IllegalStateException. */
    @Test fun aRefusedStartIsReportedAndDoesNotCrash() =
        assertEquals(
            listOf("start", "refused: not allowed"),
            run(wanted = true, running = false) { throw IllegalStateException("not allowed") },
        )

    @Test fun anotherErrorIsNotHidden() {
        assertThrows(SecurityException::class.java) {
            run(wanted = true, running = false) { throw SecurityException("a bug") }
        }
        assertEquals(listOf("start"), done)
    }
}
