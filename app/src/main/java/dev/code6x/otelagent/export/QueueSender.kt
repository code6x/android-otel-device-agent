package dev.code6x.otelagent.export

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLException

/** Where and how to send. */
data class Target(val url: String, val headers: Map<String, String>, val timeoutSeconds: Int, val gzip: Boolean = false)

fun interface Poster {
    /** Posts one OTLP/HTTP protobuf body; returns the HTTP status. Throws IOException on a network error. */
    fun post(target: Target, body: ByteArray): Int
}

/** Why a send failed. [key] is what the receiver sees. */
enum class SendFailure(val key: String) {
    NO_CONNECTION("no_connection"),
    TIMEOUT("timeout"),
    TLS("tls"),
    HTTP_3XX("http_3xx"),
    HTTP_4XX("http_4xx"),
    HTTP_5XX("http_5xx"),
    OTHER("other"),
    ;

    companion object {
        fun of(e: IOException): SendFailure = when (e) {
            is SocketTimeoutException -> TIMEOUT
            // Android 8 to 10 say it this way when the connection is lost.
            is SSLException -> if ("I/O error during system call" in e.message.orEmpty()) NO_CONNECTION else TLS
            // Also "connection refused" and "no route" (SocketException).
            is UnknownHostException, is SocketException -> NO_CONNECTION
            // The receiver closed the connection before its answer ("unexpected end of stream").
            else -> if (e is EOFException || e.cause is EOFException) NO_CONNECTION else OTHER
        }

        /** [code]: an HTTP status that is not 2xx. */
        fun of(code: Int): SendFailure = when (code) {
            in 300..399 -> HTTP_3XX
            in 400..499 -> HTTP_4XX
            in 500..599 -> HTTP_5XX
            else -> OTHER
        }
    }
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
    private val onFailure: (SendFailure) -> Unit = {},
    /** The receiver took a file. */
    private val onSent: () -> Unit = {},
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
            val body = try {
                f.readBytes()
            } catch (e: IOException) {
                // A new reading removed it because the queue is full.
                if (!f.exists()) continue
                error = "${e.javaClass.simpleName}: ${e.message}"
                onFailure(SendFailure.OTHER)
                break
            }
            val code = try {
                poster.post(target, body)
            } catch (e: IOException) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                onFailure(SendFailure.of(e))
                break
            } catch (e: RuntimeException) {
                // For example a header that Java does not take.
                onFailure(SendFailure.OTHER)
                throw e
            }
            when {
                code in 200..299 -> {
                    queue.remove(f)
                    sent++
                    onSent()
                    onFileDone()
                }
                // The receiver says the body itself is bad and will never take it: drop it, or
                // it blocks the queue for ever. Any other answer (3xx, 401, 403, 404, 408, 415, 429,
                // 5xx) may be a passing problem of the receiver or the network: keep the file.
                code in DROP_CODES -> {
                    queue.reject(f)
                    dropped++
                    error = "HTTP $code, file dropped"
                    onFailure(SendFailure.of(code))
                    onFileDone()
                }
                else -> {
                    error = "HTTP $code"
                    onFailure(SendFailure.of(code))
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
