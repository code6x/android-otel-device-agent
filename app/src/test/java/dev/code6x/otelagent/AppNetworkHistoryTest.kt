package dev.code6x.otelagent

import android.app.usage.NetworkStats.Bucket
import dev.code6x.otelagent.collect.AppNetwork
import dev.code6x.otelagent.collect.AppNetworkHistory
import dev.code6x.otelagent.collect.AppNetworkHistory.SETTLE_MS
import dev.code6x.otelagent.collect.AppNetworkHistory.WINDOW_MS
import dev.code6x.otelagent.collect.AppNetworkRow
import dev.code6x.otelagent.collect.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNetworkHistoryTest {
    @Test fun physicalNetworkAndMeteredSplitsCombineRowsWithinEachSeries() {
        val points = mutableListOf<Reading>()
        val networks = mutableListOf<AppNetwork>()
        val status = AppNetworkHistory.collect(
            WINDOW_MS + SETTLE_MS, 0, null, { true },
            { network, start, end ->
                assertEquals(0L, start)
                assertEquals(WINDOW_MS, end)
                networks += network
                when (network) {
                    AppNetwork.CELLULAR -> listOf(AppNetworkRow(42, true, 3, 0))
                    AppNetwork.WIFI -> listOf(
                        AppNetworkRow(42, true, 4, 1),
                        AppNetworkRow(42, true, 5, 0),
                        AppNetworkRow(42, false, 0, 7),
                    )
                }
            },
            { listOf("com.example.b", "com.example.a") },
        ) { _, _, readings -> points += readings }

        assertEquals(listOf(AppNetwork.CELLULAR, AppNetwork.WIFI), networks)
        assertEquals(1.0, status.value, 0.0)
        assertEquals(
            mapOf(
                listOf("cellular", "true", "receive") to 3.0,
                listOf("wifi", "true", "receive") to 9.0,
                listOf("wifi", "true", "transmit") to 1.0,
                listOf("wifi", "false", "transmit") to 7.0,
            ),
            points.associate {
                assertEquals("com.example.a,com.example.b", it.attributes["app.package"])
                assertEquals("42", it.attributes["app.uid"])
                listOf("network.connection.type", "network.metered", "network.io.direction")
                    .map(it.attributes::get) to it.value
            },
        )
        assertEquals(4, points.size)
    }

    @Test fun specialAndUnknownUidsHaveStableLabels() {
        val expected = mapOf(Bucket.UID_REMOVED to "removed", Bucket.UID_TETHERING to "tethering",
            0 to "root", 1000 to "system", 42 to "unknown")
        AppNetworkHistory.collect(
            WINDOW_MS + SETTLE_MS, 0, null, { true },
            { network, _, _ ->
                if (network == AppNetwork.WIFI) expected.keys.map { AppNetworkRow(it, false, 1, 0) }
                else emptyList()
            },
            { uid -> assertEquals(42, uid); emptyList() },
        ) { _, _, points ->
            assertEquals(expected, points.associate {
                it.attributes.getValue("app.uid").toInt() to it.attributes.getValue("app.package")
            })
        }
    }

    @Test fun onlyCompletedWindowsAreAcceptedAndRestartResumesAtSavedEnd() {
        var savedEnd: Long? = null
        val starts = mutableListOf<Long>()
        fun poll(now: Long) {
            AppNetworkHistory.collect(now, 1, savedEnd, { true }, { _, _, _ -> emptyList() }, { emptyList() }) {
                start, end, _ ->
                starts += start
                savedEnd = end
            }
        }

        poll(2 * WINDOW_MS + SETTLE_MS - 1)
        assertEquals(emptyList<Long>(), starts)
        poll(2 * WINDOW_MS + SETTLE_MS)
        assertEquals(listOf(WINDOW_MS), starts)
        poll(2 * WINDOW_MS + SETTLE_MS)
        assertEquals(listOf(WINDOW_MS), starts)
        poll(3 * WINDOW_MS + SETTLE_MS)
        assertEquals(listOf(WINDOW_MS, 2 * WINDOW_MS), starts)
    }

    @Test fun backfillSkipsExpiredHistoryButCollectsRetainedWindows() {
        val retained = 1_000 * WINDOW_MS
        var queries = 0
        val pointStarts = mutableListOf<Long>()
        AppNetworkHistory.collect(
            retained + 2 * WINDOW_MS + SETTLE_MS,
            0, null, { true },
            { network, start, end ->
                queries++
                if (network == AppNetwork.WIFI && start <= retained && retained < end) {
                    listOf(AppNetworkRow(42, true, 1, 0))
                } else {
                    emptyList()
                }
            },
            { emptyList() },
        ) { start, _, readings ->
            if (readings.isNotEmpty()) pointStarts += start
        }

        assertEquals(listOf(retained), pointStarts)
        assertTrue("summary queries: $queries", queries < 65)
    }

    @Test fun deniedOrRevokedUsageAccessReturnsOffAndLeavesTheCheckpoint() {
        for (access in listOf(false, true)) {
            val status = AppNetworkHistory.collect(
                WINDOW_MS + SETTLE_MS, 0, null, { access },
                { _, _, _ -> if (access) throw SecurityException() else error("queried without access") },
                { error("looked up packages without access") },
            ) { _, _, _ -> error("checkpoint advanced without access") }
            assertEquals(0.0, status.value, 0.0)
        }
    }
}
