package dev.code6x.otelagent

import dev.code6x.otelagent.config.Endpoints
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentStateTest {
    @Test fun aQueryInATextWithoutAUrlIsHidden() {
        assertEquals("Invalid request /opamp?(hidden) here", Endpoints.safeText("Invalid request /opamp?token=secret here"))
    }

    @After fun reset() {
        AgentState.lastExportResult = ""
        AgentState.lastLogExportResult = ""
    }

    /** The screen, logcat and the OpAMP health report all read the results from here. */
    @Test fun exportResultsHoldNoSecretOfTheUrl() {
        val error = "sent 1, then: UnknownHostException: Invalid host: https://user:pass word@h.example/v1/metrics?key=secret"
        AgentState.lastExportResult = error
        AgentState.lastLogExportResult = error
        val safe = "sent 1, then: UnknownHostException: Invalid host: https://(hidden)@h.example/v1/metrics?(hidden)"
        assertEquals(safe, AgentState.lastExportResult)
        assertEquals(safe, AgentState.lastLogExportResult)

        AgentState.lastExportResult = "sent 0, then: MalformedURLException: Invalid URL: INVALID_PORT for http://user:secret/x@h.example/"
        assertEquals(
            "sent 0, then: MalformedURLException: Invalid URL: INVALID_PORT for (hidden: not a valid URL)",
            AgentState.lastExportResult,
        )
        for (text in listOf("ok, sent 3", "sent 0, then: HTTP 401", "")) {
            AgentState.lastExportResult = text
            assertEquals(text, AgentState.lastExportResult)
        }
    }
}
