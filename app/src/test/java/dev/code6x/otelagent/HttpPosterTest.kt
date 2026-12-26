package dev.code6x.otelagent

import dev.code6x.otelagent.export.HttpPoster
import dev.code6x.otelagent.export.SendFailure
import dev.code6x.otelagent.export.Target
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** A send always ends, whatever the receiver does. */
class HttpPosterTest {
    private var server: ServerSocket? = null
    private var client: Socket? = null

    @After fun stop() {
        client?.close()
        server?.close()
    }

    /** A receiver with a small buffer; [answer] has the connection. */
    private fun receiver(answer: (Socket) -> Unit): Target {
        val s = ServerSocket()
        s.receiveBufferSize = 4096
        s.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        server = s
        thread(isDaemon = true) {
            try {
                s.accept().also { client = it }.let(answer)
            } catch (_: IOException) {
                // The app closed the connection.
            }
        }
        return Target("http://127.0.0.1:${s.localPort}/v1/metrics", emptyMap(), timeoutSeconds = 1)
    }

    /** Reads up to the end of the headers and [size] bytes; [pause] ms after each part of [part] bytes, for the first [slow] bytes. */
    private fun Socket.readRequest(size: Int, part: Int = 1 shl 20, pause: Long = 0, slow: Int = 0) {
        val input = getInputStream()
        var end = 0
        while (end < 4) end = if (input.read() == (if (end % 2 == 0) 13 else 10)) end + 1 else 0
        val b = ByteArray(part)
        var got = 0
        while (got < size) {
            val n = input.readNBytes(b, 0, minOf(part, size - got))
            if (n == 0) return
            got += n
            if (got < slow) Thread.sleep(pause)
        }
    }

    private fun poster() = HttpPoster(stallMs = 1000)

    private fun timesOut(target: Target, body: ByteArray) {
        val start = System.nanoTime()
        val e = assertThrows(IOException::class.java) { poster().post(target, body) }
        assertEquals("$e", SendFailure.TIMEOUT, SendFailure.of(e))
        assertTrue("it ends soon after the limit", System.nanoTime() - start < 5_000_000_000)
    }

    @Test(timeout = 20_000) fun aReceiverThatStopsReadingEndsTheSend() {
        timesOut(receiver { Thread.sleep(60_000) }, ByteArray(LARGE))
    }

    @Test(timeout = 20_000) fun aSlowReceiverThatReadsIsNotCutOff() {
        val target = receiver {
            it.readRequest(LARGE, part = 1 shl 19, pause = 100, slow = LARGE / 2)
            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
        }
        val start = System.nanoTime()
        assertEquals(200, poster().post(target, ByteArray(LARGE)))
        assertTrue("the send is longer than the limit of one step", System.nanoTime() - start > 2_000_000_000)
    }

    @Test(timeout = 20_000) fun anAnswerThatNeverEndsEndsTheSend() {
        val target = receiver {
            it.readRequest(10)
            it.getOutputStream().write("HTTP/1.1 200 OK\r\n".toByteArray())
            while (true) {
                it.getOutputStream().write("X-More: a\r\n".toByteArray())
                Thread.sleep(200)
            }
        }
        timesOut(target, ByteArray(10))
    }

    @Test(timeout = 20_000) fun aGoodStatusCountsAlsoWhenTheRestOfTheAnswerNeverEnds() {
        val target = receiver {
            it.readRequest(10)
            it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
            while (true) {
                it.getOutputStream().write("more".toByteArray())
                Thread.sleep(200)
            }
        }
        assertEquals(200, poster().post(target, ByteArray(10)))
    }

    private companion object {
        /** More than the buffers of both sides hold. */
        const val LARGE = 32 shl 20
    }
}
