package dev.code6x.otelagent

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class UpdateSourceTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    private val url = "http://127.0.0.1:${server.localPort}/latest"
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var answer: (OutputStream) -> Unit = {}
    /** What the server answers for this path, in place of [answer]: the address to go to. */
    @Volatile private var redirect: Pair<String, String>? = null

    @Before fun start() {
        thread(isDaemon = true) {
            while (true) {
                val s = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) {
                    try {
                        s.use {
                            val request = it.getInputStream().bufferedReader().let { r -> generateSequence { r.readLine() }.takeWhile(String::isNotEmpty).joinToString("\n") }
                            requests += request
                            val to = redirect?.takeIf { r -> request.startsWith("GET ${r.first} ") }?.second
                            if (to == null) answer(it.getOutputStream())
                            else it.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: $to\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                    } catch (_: IOException) {
                        // The app closed the connection.
                    }
                }
            }
        }
    }

    @After fun stop() = server.close()

    private fun send(body: ByteArray, status: String = "200 OK", length: Int = body.size) {
        answer = {
            it.write("HTTP/1.1 $status\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
            it.write(body)
        }
    }

    private fun fails(part: String, network: Boolean, run: () -> Unit) {
        val e = assertThrows(UpdateException::class.java) { run() }
        assertTrue("'${e.message}' has '$part'", e.message!!.contains(part))
        assertEquals(e.message, network, e.network)
    }

    private val apk = ByteArray(200_000) { (it * 31).toByte() }
    private fun of(bytes: ByteArray, from: String = url) =
        UpdateApk(from, bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })

    private fun download(expected: UpdateApk): File = File(folder.root, "a.apk").also { UpdateSource(url).download(expected, it) }

    @Test(timeout = 20_000) fun readsTheReleaseAndSaysNothingAboutThePhone() {
        send("""{"tag_name": "v1.2.3"}""".toByteArray())
        assertEquals("1.2.3", UpdateSource(url).newest().version)
        val names = requests.single().lines().drop(1).map { it.substringBefore(':') }
        assertEquals(setOf("User-Agent", "Host", "Connection", "Accept-Encoding"), names.toSet())
        assertTrue(requests.single(), requests.single().contains("User-Agent: android-otel-device-agent\n"))
    }

    @Test(timeout = 20_000) fun noGoodAnswer() {
        send(ByteArray(0), "403 Forbidden")
        fails("HTTP 403", network = true) { UpdateSource(url).newest() }
        send("<html>".toByteArray())
        fails("not valid JSON", network = false) { UpdateSource(url).newest() }
        send(ByteArray(2 shl 20) { ' '.code.toByte() })
        fails("too long", network = false) { UpdateSource(url).newest() }
        // Not the port of [server]: after a close it can still take one connection, as a thread waits there.
        val free = ServerSocket(0).use { it.localPort }
        fails("ConnectException", network = true) { UpdateSource("http://127.0.0.1:$free/latest").newest() }
    }

    @Test(timeout = 20_000) fun aGoodDownload() {
        send(apk)
        assertArrayEquals(apk, download(of(apk)).readBytes())
    }

    @Test(timeout = 20_000) fun aWrongDownload() {
        send(apk.copyOf().also { it[100_000] = 0 })
        fails("sha256", network = false) { download(of(apk)) }
        send(apk + 0)
        fails("more than 200000 bytes", network = false) { download(of(apk)) }
        send(apk.copyOf(100))
        fails("less than 200000 bytes", network = false) { download(of(apk)) }
        // The connection ends too early.
        send(apk.copyOf(100), length = apk.size)
        fails("ProtocolException", network = true) { download(of(apk)) }
        send(ByteArray(0), "404 Not Found")
        fails("HTTP 404", network = true) { download(of(apk)) }
        fails("address", network = false) { download(of(apk, "no address")) }
    }

    /** GitHub answers for the APK with the address of another host. */
    @Test(timeout = 20_000) fun aRedirectToAnotherHostIsFollowedButNotToAnotherScheme() {
        send(apk)
        redirect = "/latest" to "http://localhost:${server.localPort}/other"
        assertArrayEquals(apk, download(of(apk)).readBytes())
        assertTrue(requests.last(), requests.last().startsWith("GET /other ") && requests.last().contains("Host: localhost:"))
        redirect = "/latest" to "https://localhost:${server.localPort}/other"
        requests.clear()
        fails("HTTP 302", network = true) { download(of(apk)) }
        assertEquals(1, requests.size)
    }

    @Test(timeout = 20_000) fun neverFromHttpsToHttp() {
        val source = UpdateSource("https://example.com/latest")
        fails("not https", network = false) { source.download(of(apk), File(folder.root, "a.apk")) }
        assertTrue(requests.isEmpty())
        // What a release uses.
        assertEquals("https://api.github.com/repos/code6x/android-otel-device-agent/releases/latest", BuildConfig.UPDATE_URL)
    }

    @Test(timeout = 20_000) fun stopEndsADownloadThatRuns() {
        answer = {
            it.write("HTTP/1.1 200 OK\r\nContent-Length: ${apk.size}\r\n\r\n".toByteArray())
            it.write(apk, 0, 100)
            it.flush()
            Thread.sleep(60_000)
        }
        val source = UpdateSource(url)
        thread(isDaemon = true) {
            while (requests.isEmpty()) Thread.sleep(10)
            Thread.sleep(200)
            source.stop()
        }
        fails(UpdateSource.STOPPED, network = true) { source.download(of(apk), File(folder.root, "a.apk")) }
        assertTrue(source.stopped)
        // Also a request after it.
        fails(UpdateSource.STOPPED, network = true) { source.newest() }
        assertFalse(requests.isEmpty())
    }
}
