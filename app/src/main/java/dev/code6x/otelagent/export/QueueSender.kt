package dev.code6x.otelagent.export

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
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

/** [blocked]: a failure ended the send, and the next one would send the same again, not less at once. See [RetryWait]. */
data class SendResult(val sent: Int, val dropped: Int, val left: Int, val error: String?, val blocked: Boolean = false) {
    /** Nothing waited and nothing went wrong. */
    val idle get() = sent == 0 && dropped == 0 && error == null

    fun text() = if (error == null) "ok, sent $sent" else "sent $sent, then: $error"
}

/**
 * Sends the queue in order, oldest first. Files that wait go out together: a request is one protobuf
 * message with a list, so the bodies one after the other are one request with all of their items.
 *
 * Stops at the first failure, so the order is kept and nothing is lost; the next call tries again. How soon
 * that is, [RetryWait] says.
 */
class QueueSender(
    private val queue: FileQueue,
    private val poster: Poster = HttpPoster(),
    private val onFailure: (SendFailure) -> Unit = {},
    /** The receiver took a file. */
    private val onSent: () -> Unit = {},
    private val maxJoinedBytes: Int = MAX_JOINED_BYTES,
    /** The receiver answered, and files left the queue: taken, or one dropped as bad. */
    private val onFileDone: () -> Unit = {},
) {
    /** The most files in the next request: a failure halves it. Guarded by [LOCK]. */
    private var maxFiles = MAX_FILES

    /** Good sends since [maxFiles] was halved. Only after some of them it grows again: with a slow network
     *  each try that is too large is lost data and time. */
    private var goodSends = 0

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
        var blocked = false
        val waiting = ArrayDeque(queue.files())
        while (!stopped) {
            val files = mutableListOf<File>()
            val body = try {
                join(waiting, files)
            } catch (e: IOException) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                onFailure(SendFailure.OTHER)
                blocked = true
                break
            }
            if (files.isEmpty()) break
            val code = try {
                poster.post(target, body)
            } catch (e: IOException) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                onFailure(SendFailure.of(e))
                // Without a connection nothing was sent. Else it may be too much for a slow network or a proxy.
                blocked = e is UnknownHostException || e is ConnectException || !sendLess(files)
                break
            } catch (e: RuntimeException) {
                // For example a header or a host name that Java does not take. Only the type: the message can hold the header value.
                error = e.javaClass.simpleName
                onFailure(SendFailure.OTHER)
                blocked = true
                break
            }
            when {
                code in 200..299 -> {
                    files.forEach(queue::remove)
                    sent += files.size
                    if (++goodSends >= GOOD_SENDS) maxFiles = minOf(maxFiles * 2, MAX_FILES)
                    onSent()
                    onFileDone()
                }
                // One of the files is bad, or they are too large together: smaller requests find out.
                code in DROP_CODES && files.size > 1 -> {
                    onFailure(SendFailure.of(code))
                    waiting.addAll(0, files)
                    sendLess(files)
                }
                // The receiver says the body itself is bad and will never take it: drop it, or
                // it blocks the queue for ever. Any other answer (3xx, 401, 403, 404, 408, 415, 429,
                // 5xx) may be a passing problem of the receiver or the network: keep the files.
                code in DROP_CODES -> {
                    queue.reject(files.single())
                    dropped++
                    error = "HTTP $code, file dropped"
                    onFailure(SendFailure.of(code))
                    onFileDone()
                }
                else -> {
                    error = "HTTP $code"
                    onFailure(SendFailure.of(code))
                    blocked = !sendLess(files)
                    break
                }
            }
        }
        return SendResult(sent, dropped, queue.files().size, error, blocked)
    }

    /** Moves the next files from [waiting] to [files] and returns their bodies, one after the other. */
    private fun join(waiting: ArrayDeque<File>, files: MutableList<File>): ByteArray {
        val out = ByteArrayOutputStream()
        while (waiting.isNotEmpty() && files.size < maxFiles) {
            val f = waiting.first()
            if (files.isNotEmpty() && out.size() + f.length() > maxJoinedBytes) break
            val body = try {
                f.readBytes()
            } catch (e: IOException) {
                if (f.exists()) {
                    // The files before it go first; then it is the first one.
                    if (files.isEmpty()) throw e
                    break
                }
                // A new reading removed it because the queue is full.
                null
            }
            waiting.removeFirst()
            if (body == null) continue
            files += f
            out.write(body)
        }
        return out.toByteArray()
    }

    /** After [files] failed together. False: it was one file, so the next request is not smaller. */
    private fun sendLess(files: List<File>): Boolean {
        maxFiles = maxOf(files.size / 2, 1)
        goodSends = 0
        return files.size > 1
    }

    companion object {
        private val LOCK = ReentrantLock()

        /** Small enough for a slow mobile network in one time-out. A larger file goes alone. */
        const val MAX_JOINED_BYTES = 128 * 1024
        private const val MAX_FILES = 1000
        private const val GOOD_SENDS = 4

        /** 400 Bad Request, 413 Content Too Large, 422: this body can never be taken. (415 is about the
         *  endpoint, not one body: every body has the same type, so it is kept.) */
        val DROP_CODES = setOf(400, 413, 422)
    }
}

/**
 * Once it is connected, a post always ends. Android has a time limit for connecting and for each read, but
 * none for writing (a receiver that stops reading) and none for an answer that never ends. So each part of
 * the body, and the answer, may take [stallMs] (or the time-out of the config, when that is longer). It is a
 * limit for one step and not for the whole send: a slow network that still moves is not cut off.
 */
class HttpPoster(private val stallMs: Long = STALL_MS) : Poster {
    override fun post(target: Target, body: ByteArray): Int {
        val c = URL(target.url).openConnection() as HttpURLConnection
        val limit = StepLimit(maxOf(stallMs, target.timeoutSeconds * 1000L), c)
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
            c.outputStream.use { out ->
                for (from in sent.indices step PART_BYTES) {
                    limit.step {
                        out.write(sent, from, minOf(PART_BYTES, sent.size - from))
                        out.flush()
                    }
                }
            }
            val code = limit.step { c.responseCode }
            // Read the answer so the connection can be reused.
            try {
                limit.step {
                    (if (code >= 400) c.errorStream else c.inputStream)?.use {
                        val b = ByteArray(PART_BYTES)
                        while (it.read(b) >= 0) Unit
                    }
                }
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

    /** Closes the connection from another thread when a step takes longer than [ms]: this ends the step. */
    private class StepLimit(private val ms: Long, private val connection: HttpURLConnection) {
        @Volatile private var over = false

        fun <T> step(run: () -> T): T {
            val end = TIMER.schedule({
                over = true
                connection.disconnect()
            }, ms, TimeUnit.MILLISECONDS)
            try {
                val result = run()
                // Java can take an answer that was cut off here for a whole one.
                if (!over) return result
            } catch (e: Exception) {
                if (!over) throw e
            } finally {
                end.cancel(false)
            }
            // The error of a closed connection would look like a lost network.
            throw SocketTimeoutException("no progress for ${ms / 1000} s")
        }
    }

    private companion object {
        /**
         * Long: with a large send buffer, a slow network can need this until there is place for the next part.
         * But shorter than the minute of [SendLock]: on a phone that then sleeps, this time stands still too.
         */
        const val STALL_MS = 45_000L
        const val PART_BYTES = 8192

        val TIMER = ScheduledThreadPoolExecutor(1) { Thread(it, "agent-send-limit").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
}
