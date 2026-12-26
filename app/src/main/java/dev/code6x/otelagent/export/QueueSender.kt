package dev.code6x.otelagent.export

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPOutputStream

/** Where and how to send. */
data class Target(val url: String, val headers: Map<String, String>, val timeoutSeconds: Int, val gzip: Boolean = false)

fun interface Poster {
    /** Posts one OTLP/HTTP protobuf body; returns the HTTP status. Throws IOException on a network error. */
    fun post(target: Target, body: ByteArray): Int
}

data class SendResult(val sent: Int, val dropped: Int, val left: Int, val error: String?) {
    /** Nothing waited and nothing went wrong. */
    val idle get() = sent == 0 && dropped == 0 && error == null

    fun text() = if (error == null) "ok, sent $sent" else "sent $sent, then: $error"
}

/**
 * Sends the queue in order, oldest first. Stops at the first failure, so the order is kept
 * and nothing is lost; the next call tries again.
 */
class QueueSender(
    private val queue: FileQueue,
    private val poster: Poster = HttpPoster,
    /** The receiver answered, and a file left the queue: taken, or dropped as bad. */
    private val onFileDone: () -> Unit = {},
) {
    /** Set when the service stops: no more files are sent after the one that is on its way. */
    @Volatile var stopped = false

    /**
     * One drain at a time in the process: after Stop and Start, an old send may still run on the
     * same files. Then this one does nothing and does not wait; the next call tries again.
     */
    fun drain(target: Target?): SendResult {
        if (!LOCK.tryLock()) return SendResult(0, 0, queue.files().size, null)
        try {
            return drainLocked(target)
        } finally {
            LOCK.unlock()
        }
    }

    private fun drainLocked(target: Target?): SendResult {
        // Also no trim: the cap here may be older than the one of the new service.
        if (stopped) return SendResult(0, 0, queue.files().size, null)
        queue.trim()
        if (target == null || target.url.isEmpty()) {
            return SendResult(0, 0, queue.files().size, "no endpoint set")
        }
        var sent = 0
        var dropped = 0
        var error: String? = null
        for (f in queue.files()) {
            if (stopped) break
            val code = try {
                poster.post(target, f.readBytes())
            } catch (e: IOException) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                break
            }
            when {
                code in 200..299 -> {
                    queue.remove(f)
                    sent++
                    onFileDone()
                }
                // The receiver says the body itself is bad and will never take it: drop it, or
                // it blocks the queue for ever. Any other answer (3xx, 401, 403, 404, 408, 415, 429,
                // 5xx) may be a passing problem of the receiver or the network: keep the file.
                code in DROP_CODES -> {
                    queue.reject(f)
                    dropped++
                    error = "HTTP $code, file dropped"
                    onFileDone()
                }
                else -> {
                    error = "HTTP $code"
                    break
                }
            }
        }
        return SendResult(sent, dropped, queue.files().size, error)
    }

    companion object {
        private val LOCK = ReentrantLock()

        /** 400 Bad Request, 413 Content Too Large, 422: this body can never be taken. (415 is about the
         *  endpoint, not one body: every body has the same type, so it is kept.) */
        val DROP_CODES = setOf(400, 413, 422)
    }
}

object HttpPoster : Poster {
    override fun post(target: Target, body: ByteArray): Int {
        val c = URL(target.url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            // A redirect would turn the POST into a GET without the body (a captive portal
            // could answer 200 and the file would be lost). A 3xx stays a failure instead.
            c.instanceFollowRedirects = false
            c.doOutput = true
            c.connectTimeout = target.timeoutSeconds * 1000
            c.readTimeout = target.timeoutSeconds * 1000
            c.setRequestProperty("Content-Type", "application/x-protobuf")
            target.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            // Compressed here and not in the queue, so the config at the time of the send holds.
            // Set after the headers of the config: it must say what the body is.
            val sent = if (target.gzip) gzip(body) else body
            if (target.gzip) c.setRequestProperty("Content-Encoding", "gzip")
            c.setFixedLengthStreamingMode(sent.size)
            c.outputStream.use { it.write(sent) }
            val code = c.responseCode
            // Read the answer so the connection can be reused.
            try {
                (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }
            } catch (_: IOException) {
            }
            return code
        } finally {
            c.disconnect()
        }
    }

    private fun gzip(body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(body) }
        return out.toByteArray()
    }
}
