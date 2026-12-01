package dev.code6x.otelagent.collect

import android.app.usage.NetworkStats.Bucket

internal enum class AppNetwork(val key: String) {
    CELLULAR("cellular"),
    WIFI("wifi"),
}

/** A row of a NetworkStats summary. Android may split rows by state or roaming. */
internal data class AppNetworkRow(val uid: Int, val metered: Boolean, val rx: Long, val tx: Long)

internal object AppNetworkHistory {
    const val NAME = "app_network"
    const val WINDOW_MS = 2 * 60 * 60 * 1000L
    const val DEFAULT_LOOKBACK_MS = 30 * 24 * 60 * 60 * 1000L
    // Give Android's periodic network stats poll time to record the end of the window.
    const val SETTLE_MS = 60 * 60 * 1000L
    private const val WINDOWS_PER_DAY = 12

    private data class Series(val network: AppNetwork, val uid: Int, val metered: Boolean)

    /**
     * Requests whole UTC windows from the two physical networks. [accept] saves the
     * end after queuing the points. An exception leaves that window available for retry.
     */
    fun collect(
        now: Long,
        firstStart: Long?,
        lastEnd: Long?,
        hasUsageAccess: () -> Boolean,
        query: (AppNetwork, Long, Long) -> List<AppNetworkRow>,
        packagesForUid: (Int) -> List<String>,
        accept: (start: Long, end: Long, readings: List<Reading>) -> Unit,
    ): Reading {
        try {
            if (!hasUsageAccess()) return status(false)
            val requested = firstStart ?: (now - DEFAULT_LOOKBACK_MS)
            val first = ((requested.coerceAtLeast(0) + WINDOW_MS - 1) / WINDOW_MS) * WINDOW_MS
            val from = lastEnd ?: first
            val through = Math.floorDiv(now - SETTLE_MS, WINDOW_MS) * WINDOW_MS
            var start = skipEmptyPrefix(from, through, query)
            if (start > from) accept(from, start, emptyList())
            val names = mutableMapOf<Int, String>()
            while (start < through) {
                val end = start + WINDOW_MS
                val readings = AppNetwork.entries.flatMap { network ->
                    query(network, start, end).groupBy { Series(network, it.uid, it.metered) }
                        .flatMap { (series, rows) ->
                            val attrs = mapOf(
                                "app.package" to names.getOrPut(series.uid) { name(series.uid, packagesForUid) },
                                "app.uid" to series.uid.toString(),
                                "network.connection.type" to series.network.key,
                                "network.metered" to series.metered.toString(),
                            )
                            listOf("receive" to rows.sumOf { it.rx }, "transmit" to rows.sumOf { it.tx })
                                .filter { (_, bytes) -> bytes > 0 }
                                .map { (direction, bytes) ->
                                    Reading(Metrics.APP_NETWORK_IO, bytes.toDouble(), attrs + ("network.io.direction" to direction))
                                }
                        }
                }
                accept(start, end, readings)
                start = end
            }
        } catch (_: SecurityException) {
            // Usage access can be revoked between checking the app-op and querying.
            return status(false)
        }
        return status(true)
    }

    // A configured start can be far older than Android's retained history. Probe the
    // empty prefix in large ranges so the initial poll does not query each missing window.
    private fun skipEmptyPrefix(
        from: Long,
        through: Long,
        query: (AppNetwork, Long, Long) -> List<AppNetworkRow>,
    ): Long {
        var start = from
        var windows = (through - start) / WINDOW_MS
        while (windows > WINDOWS_PER_DAY) {
            val end = start + windows * WINDOW_MS
            if (AppNetwork.entries.none { network ->
                query(network, start, end).any { it.rx > 0 || it.tx > 0 }
            }) {
                start = end
            }
            windows = minOf(windows / 2, (through - start) / WINDOW_MS)
        }
        return start
    }

    private fun status(on: Boolean) = Reading(Metrics.APP_NETWORK_ENABLED, flag(on))

    private fun name(uid: Int, packagesForUid: (Int) -> List<String>): String = when (uid) {
        Bucket.UID_REMOVED -> "removed"
        Bucket.UID_TETHERING -> "tethering"
        0 -> "root"
        1000 -> "system"
        else -> packagesForUid(uid).sorted().joinToString(",").ifEmpty { "unknown" }
    }
}
