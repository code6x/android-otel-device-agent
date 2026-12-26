package dev.code6x.otelagent.export

import java.io.File

/**
 * The own disk queue (from the spike, docs/spike.md): one file per OTLP/HTTP request body,
 * named by the time it was written, so the files sort in order. A sender posts them in order
 * and deletes a file only after a 2xx answer. The files live through network cuts and app
 * restarts. A size cap and a max age drop the oldest files first.
 */
class FileQueue(
    val dir: File,
    @Volatile var maxBytes: Long,
    @Volatile var maxAgeMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Files dropped by the cap, by the age limit, by [add] or by [reject] since this object was made. */
    @Volatile var dropped: Long = 0
        private set

    init {
        dir.mkdirs()
        // A crash between write and rename leaves a .tmp file; it is not complete.
        dir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    /**
     * Adds a body as the newest file. A body larger than the whole cap can never be kept: it is
     * counted as dropped (null), and the files that wait stay.
     */
    @Synchronized
    fun add(body: ByteArray, suffix: String = ""): File? {
        if (body.size > maxBytes) {
            dropped++
            return null
        }
        val now = clock()
        val prefix = String.format(java.util.Locale.ROOT, "%013d-", now)
        val lastSequence = dir.list()?.asSequence()?.filter { it.startsWith(prefix) }
            ?.mapNotNull { it.removePrefix(prefix).substringBefore('-').substringBefore('.').toIntOrNull() }
            ?.maxOrNull() ?: -1
        val sequence = String.format(java.util.Locale.ROOT, "%04d", lastSequence + 1)
        val target = File(dir, "$prefix$sequence$suffix.pb")
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeBytes(body)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw java.io.IOException("could not rename ${tmp.name}")
        }
        trim()
        return target
    }

    /** Queued files, oldest first. */
    @Synchronized
    fun files(): List<File> = dir.listFiles { f -> f.name.endsWith(".pb") }?.sortedBy { it.name } ?: emptyList()

    @Synchronized
    fun sizeBytes(): Long = files().sumOf { it.length() }

    /** Drops files older than the max age or larger than the cap, then the oldest files until the queue fits the cap. */
    @Synchronized
    fun trim(): Int {
        var n = 0
        val cap = maxBytes // one value for both passes; a new config can change it meanwhile
        val files = files().toMutableList()
        val oldest = clock() - maxAgeMs
        val it = files.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (timeOf(f) < oldest || f.length() > cap) {
                if (f.delete()) n++
                it.remove()
            }
        }
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= cap) break
            total -= f.length()
            if (f.delete()) n++
        }
        dropped += n
        return n
    }

    @Synchronized
    fun remove(f: File) {
        f.delete()
    }

    /** Removes a file that the receiver will never take, and counts it as dropped. */
    @Synchronized
    fun reject(f: File) {
        if (f.delete()) dropped++
    }

    companion object {
        /** Write time of a queue file, from its name (milliseconds). */
        fun timeOf(f: File): Long = f.name.substringBefore('-').toLongOrNull() ?: 0
    }
}
