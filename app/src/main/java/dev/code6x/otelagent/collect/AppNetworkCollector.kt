package dev.code6x.otelagent.collect

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.NetworkStats.Bucket
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Process
import android.util.Log
import dev.code6x.otelagent.export.FileQueue
import dev.code6x.otelagent.export.OtlpEncoder
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneOffset

internal class AppNetworkCollector(private val context: Context, private val queue: FileQueue) {
    private val prefs = context.getSharedPreferences(AppNetworkHistory.NAME, Context.MODE_PRIVATE)

    init {
        // Recover a checkpoint if the app stopped after the queue rename and before saving it.
        val queuedEnd = queue.files().mapNotNull { it.nameWithoutExtension.substringAfter(MARKER, "").toLongOrNull() }
            .maxOrNull()
        if (queuedEnd != null && queuedEnd > savedEnd()) {
            try {
                saveEnd(queuedEnd)
            } catch (e: IOException) {
                Log.w("AppNetworkCollector", "Could not persist the recovered app network checkpoint", e)
            }
        }
    }

    fun collect(now: Long, backfillStart: LocalDate?, encoder: OtlpEncoder): Reading {
        var endToSave = savedEnd()
        val status = AppNetworkHistory.collect(
            now,
            backfillStart?.atStartOfDay()?.toInstant(ZoneOffset.UTC)?.toEpochMilli(),
            endToSave.takeIf { it != 0L },
            ::hasUsageAccess,
            ::query,
            { context.packageManager.getPackagesForUid(it)?.toList().orEmpty() },
        ) { start, end, readings ->
            if (readings.isNotEmpty()) {
                // Keep the file available for recovery until its checkpoint is saved.
                synchronized(queue) {
                    queue.add(encoder.metrics(readings, start), "$MARKER$end")
                    saveEnd(end)
                }
            }
            endToSave = end
        }
        // Save trailing empty windows together so an empty backfill needs one preferences write.
        if (endToSave > savedEnd()) saveEnd(endToSave)
        return status
    }

    private fun savedEnd(): Long = prefs.getLong(LAST_END, 0)

    private fun saveEnd(end: Long) {
        if (!prefs.edit().putLong(LAST_END, end).commit()) {
            throw IOException("could not save the app network usage checkpoint")
        }
    }

    @Suppress("DEPRECATION")
    private fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return when (ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)) {
            AppOpsManager.MODE_ALLOWED -> true
            AppOpsManager.MODE_DEFAULT ->
                context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
            else -> false
        }
    }

    @Suppress("DEPRECATION") // The public query API takes these legacy transport constants.
    private fun query(network: AppNetwork, start: Long, end: Long): List<AppNetworkRow> {
        val type = when (network) {
            AppNetwork.CELLULAR -> ConnectivityManager.TYPE_MOBILE
            AppNetwork.WIFI -> ConnectivityManager.TYPE_WIFI
        }
        val stats = context.getSystemService(NetworkStatsManager::class.java)
        val summary = stats.querySummary(type, null, start, end)
            ?: throw IOException("Android did not return a ${network.key} network usage summary")
        return summary.use {
            val rows = mutableListOf<AppNetworkRow>()
            val bucket = Bucket()
            while (it.hasNextBucket() && it.getNextBucket(bucket)) {
                val metered = when (bucket.metered) {
                    Bucket.METERED_YES -> true
                    Bucket.METERED_NO -> false
                    else -> continue
                }
                rows += AppNetworkRow(bucket.uid, metered, bucket.rxBytes, bucket.txBytes)
            }
            rows
        }
    }

    private companion object {
        const val LAST_END = "last_window_end"
        const val MARKER = "-app-network-"
    }
}
