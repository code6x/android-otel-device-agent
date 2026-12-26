package dev.code6x.otelagent

import dev.code6x.otelagent.export.FileQueue
import dev.code6x.otelagent.export.HttpPoster
import dev.code6x.otelagent.export.QueueSender
import dev.code6x.otelagent.export.Target
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/** What a real local HTTP server gets, with and without `exporter.compression`. */
class CompressionTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Request(val headers: Map<String, List<String>>, val body: ByteArray)

    private val requests = mutableListOf<Request>()
    @Volatile private var status = 200

    // A real HTTP server on a local port. com.sun.net.httpserver is not in the Android classpath.
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).also { s ->
        thread(isDaemon = true) {
            while (!s.isClosed) {
                try {
                    s.accept().use { answer(it) }
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun answer(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        fun line() = buildString {
            while (true) {
                val c = input.readByte().toInt().toChar()
                if (c == '\n') break
                if (c != '\r') append(c)
            }
        }
        line() // the request line
        val headers = generateSequence { line().ifEmpty { null } }
            .groupBy({ it.substringBefore(':').lowercase() }, { it.substringAfter(':').trim() })
        val body = ByteArray(headers.getValue("content-length").single().toInt())
        input.readFully(body)
        synchronized(requests) { requests += Request(headers, body) }
        socket.getOutputStream().write("HTTP/1.1 $status X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
    }

    @After fun stop() = server.close()

    private fun target(gzip: Boolean, headers: Map<String, String> = mapOf("X-Token" to "t")) =
        Target("http://127.0.0.1:${server.localPort}/v1/metrics", headers, 5, gzip)

    /** Repeats itself, so gzip makes it smaller. */
    private val body = ByteArray(2000) { (it % 7).toByte() }

    private fun unpack(b: ByteArray) = GZIPInputStream(b.inputStream()).use { it.readBytes() }

    @Test fun withoutCompressionTheBodyIsSentAsItIs() {
        assertEquals(200, HttpPoster().post(target(gzip = false), body))
        val r = requests.single()
        assertNull(r.headers["content-encoding"])
        assertEquals(listOf("application/x-protobuf"), r.headers["content-type"])
        assertEquals(listOf("t"), r.headers["x-token"])
        assertArrayEquals(body, r.body)
    }

    @Test fun withGzipTheBodyUnpacksToTheSameBytes() {
        assertEquals(200, HttpPoster().post(target(gzip = true), body))
        val r = requests.single()
        assertEquals(listOf("gzip"), r.headers["content-encoding"])
        assertEquals(listOf("application/x-protobuf"), r.headers["content-type"])
        assertEquals(listOf("t"), r.headers["x-token"])
        assertTrue("${r.body.size}", r.body.size < body.size)
        assertArrayEquals(body, unpack(r.body))
    }

    /** The header must say what the body is, whatever `exporter.headers` holds. */
    @Test fun aContentEncodingHeaderFromTheConfigDoesNotHideGzip() {
        HttpPoster().post(target(gzip = true, mapOf("content-encoding" to "identity")), body)
        assertEquals(listOf("gzip"), requests.single().headers["content-encoding"])
    }

    @Test fun theQueueStaysPlain_soAChangeOfTheKeyHoldsForWaitingData() {
        val q = FileQueue(tmp.newFolder(), 1_000_000, 3_600_000)
        q.add(body)
        val sender = QueueSender(q)
        status = 503
        sender.drain(target(gzip = true))
        assertArrayEquals(body, q.files().single().readBytes())
        status = 200
        assertEquals(1, sender.drain(target(gzip = false)).sent)
        assertArrayEquals(body, unpack(requests[0].body))
        assertArrayEquals(body, requests[1].body)
    }
}
