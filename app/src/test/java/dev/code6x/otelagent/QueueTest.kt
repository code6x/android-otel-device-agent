package dev.code6x.otelagent

import dev.code6x.otelagent.export.FileQueue
import dev.code6x.otelagent.export.Poster
import dev.code6x.otelagent.export.QueueSender
import dev.code6x.otelagent.export.SendFailure
import dev.code6x.otelagent.export.SendResult
import dev.code6x.otelagent.export.Target
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class QueueTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private fun queue(maxBytes: Long = 1_000_000, maxAgeMs: Long = 3_600_000) =
        FileQueue(tmp.newFolder(), maxBytes, maxAgeMs) { now }

    private val target = Target("http://example.com/v1/metrics", emptyMap(), 5)

    @Test fun filesKeepTheirOrder() {
        val q = queue()
        q.add(byteArrayOf(1))
        q.add(byteArrayOf(2), "-app-network-7200000") // same millisecond
        q.add(byteArrayOf(3))
        now += 10
        q.add(byteArrayOf(4))
        assertEquals(listOf<Byte>(1, 2, 3, 4), q.files().map { it.readBytes()[0] })
    }

    @Test fun sizeCapDropsOldestFirst() {
        val q = queue(maxBytes = 250)
        repeat(5) {
            q.add(ByteArray(100) { _ -> it.toByte() })
            now += 1000
        }
        // 5 x 100 bytes over a 250 byte cap: the 3 oldest are dropped.
        assertEquals(listOf<Byte>(3, 4), q.files().map { it.readBytes()[0] })
        assertEquals(200, q.sizeBytes())
        assertEquals(3, q.dropped)
    }

    @Test fun aBodyLargerThanTheCapDropsOnlyItself() {
        val q = queue(maxBytes = 250)
        q.add(ByteArray(100) { 1 })
        now += 1000
        q.add(ByteArray(251) { 2 })
        assertEquals(listOf<Byte>(1), q.files().map { it.readBytes()[0] })
        assertEquals(1, q.dropped)
        // The same when a new config makes the cap smaller than a file that waits.
        now += 1000
        q.add(ByteArray(120) { 3 })
        now += 1000
        q.add(ByteArray(10) { 4 })
        q.maxBytes = 115
        assertEquals(1, q.trim())
        assertEquals(listOf<Byte>(1, 4), q.files().map { it.readBytes()[0] })
    }

    @Test(timeout = 10_000) fun aSecondSenderDoesNotSendOrWaitWhileOneSends() {
        // Stop and Start during a slow send: the old and the new service have their own objects.
        val dir = tmp.newFolder()
        fun newQueue() = FileQueue(dir, 1000, 3_600_000) { now }
        newQueue().add(byteArrayOf(1))
        val inPost = CountDownLatch(1)
        val answer = CountDownLatch(1)
        var oldResult: SendResult? = null
        val old = thread {
            oldResult = QueueSender(newQueue(), Poster { _, _ -> inPost.countDown(); answer.await(); 200 }).drain(target)
        }
        try {
            inPost.await()
            var posts = 0
            val r = QueueSender(newQueue(), Poster { _, _ -> posts++; 200 }).drain(target)
            assertEquals(0, posts)
            assertEquals(1, r.left)
        } finally {
            answer.countDown()
        }
        old.join()
        assertEquals(1, oldResult!!.sent)
    }

    @Test fun aStoppedSenderSendsNoMoreFiles() {
        val q = queue()
        repeat(3) { q.add(byteArrayOf(it.toByte())) }
        lateinit var sender: QueueSender
        sender = QueueSender(q, Poster { _, _ -> sender.stopped = true; 200 }, maxJoinedBytes = 1)
        val r = sender.drain(target)
        assertEquals(1, r.sent)
        assertEquals(2, r.left)
        assertEquals(0, sender.drain(target).sent)
        // The queue of a stopped service may have an old, smaller cap: it must not trim either.
        q.maxBytes = 1
        assertEquals(2, sender.drain(target).left)
    }

    @Test fun maxAgeDropsOldFiles() {
        val q = queue(maxAgeMs = 60_000)
        q.add(byteArrayOf(1))
        now += 30_000
        q.add(byteArrayOf(2))
        now += 31_000 // the first is now 61 s old
        assertEquals(1, q.trim())
        assertEquals(listOf<Byte>(2), q.files().map { it.readBytes()[0] })
        now += 60_000
        q.add(byteArrayOf(3)) // add trims too
        assertEquals(listOf<Byte>(3), q.files().map { it.readBytes()[0] })
        assertEquals(2, q.dropped)
    }

    @Test fun halfWrittenFilesAreRemovedAtStart() {
        val dir = tmp.newFolder()
        File(dir, "0000000000001-0000.pb.tmp").writeBytes(byteArrayOf(9))
        File(dir, "0000000000002-0000.pb").writeBytes(byteArrayOf(1))
        val q = FileQueue(dir, 1000, 1_000_000_000_000) { now }
        assertEquals(1, q.files().size)
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun senderDeletesOnlyAfter2xxAndKeepsOrder() {
        val q = queue()
        repeat(3) { q.add(byteArrayOf(it.toByte())) }
        val posted = mutableListOf<Byte>()
        val codes = ArrayDeque(listOf(200, 503))
        var done = 0
        val sender = QueueSender(q, Poster { _, body -> posted += body[0]; codes.removeFirst() }, maxJoinedBytes = 1) { done++ }
        val r = sender.drain(target)
        assertEquals(1, r.sent)
        assertEquals(2, r.left)
        assertEquals("HTTP 503", r.error)
        assertEquals(listOf<Byte>(0, 1), posted)
        assertEquals(listOf<Byte>(1, 2), q.files().map { it.readBytes()[0] })
        assertEquals("only for the file that left the queue", 1, done)
    }

    @Test fun networkErrorKeepsEverything() {
        val q = queue()
        repeat(2) { q.add(byteArrayOf(it.toByte())) }
        val sender = QueueSender(q, Poster { _, _ -> throw IOException("timeout") })
        val r = sender.drain(target)
        assertEquals(0, r.sent)
        assertEquals(2, r.left)
        assertNotNull(r.error)
    }

    @Test fun rejectedBodyIsDroppedSoItDoesNotBlock() {
        val q = queue()
        repeat(2) { q.add(byteArrayOf(it.toByte())) }
        val codes = ArrayDeque(listOf(400, 204))
        var done = 0
        val r = QueueSender(q, Poster { _, _ -> codes.removeFirst() }, maxJoinedBytes = 1) { done++ }.drain(target)
        assertEquals(2, done)
        assertEquals(1, r.sent)
        assertEquals(1, r.dropped)
        assertEquals(0, r.left)
        assertEquals("counted for device.agent.queue.dropped", 1, q.dropped)
    }

    @Test fun authErrorsNotFoundAndRedirectsKeepTheQueue() {
        for (code in listOf(301, 302, 401, 403, 404, 405, 408, 415, 500, 502)) {
            val q = queue()
            repeat(3) { q.add(byteArrayOf(it.toByte())) }
            var posts = 0
            val r = QueueSender(q, Poster { _, _ -> posts++; code }).drain(target)
            assertEquals("HTTP $code keeps all files", 3, r.left)
            assertEquals("HTTP $code stops at the first request", 1, posts)
            assertEquals(0, r.dropped)
        }
    }

    @Test fun tooManyRequestsIsRetried() {
        val q = queue()
        q.add(byteArrayOf(7))
        val r = QueueSender(q, Poster { _, _ -> 429 }).drain(target)
        assertEquals(1, r.left)
        assertEquals("HTTP 429", r.error)
    }

    @Test fun noEndpointKeepsTheQueue() {
        val q = queue()
        q.add(byteArrayOf(1))
        val r = QueueSender(q, Poster { _, _ -> error("must not post") }).drain(null)
        assertEquals(1, r.left)
        assertEquals("no endpoint set", r.error)
    }

    @Test fun bodyIsPostedUnchanged() {
        val q = queue()
        val body = byteArrayOf(10, 20, 30)
        q.add(body)
        var got: ByteArray? = null
        QueueSender(q, Poster { _, b -> got = b; 200 }).drain(target)
        assertArrayEquals(body, got)
        assertNull(q.files().firstOrNull())
    }

    @Test fun everyFailureIsReported() {
        val q = queue()
        repeat(4) {
            q.add(byteArrayOf(it.toByte()))
            now += 1000
        }
        val codes = ArrayDeque(listOf(200, 400, 413, 503))
        val failures = mutableListOf<SendFailure>()
        var taken = 0
        val sender = QueueSender(q, Poster { _, _ -> codes.removeFirstOrNull() ?: throw SocketTimeoutException() }, { failures += it }, { taken++ }, maxJoinedBytes = 1)
        // One file is taken, two are dropped, then the send stops at the 503.
        sender.drain(target)
        assertEquals(1, taken)
        assertEquals(listOf(SendFailure.HTTP_4XX, SendFailure.HTTP_4XX, SendFailure.HTTP_5XX), failures)
        sender.drain(target)
        assertEquals(SendFailure.TIMEOUT, failures.last())
        // No endpoint is not a failure of a send.
        sender.drain(null)
        assertEquals(4, failures.size)

        val broken = QueueSender(q, Poster { _, _ -> throw IllegalArgumentException("header") }, { failures += it })
        // The result says it, so that the OpAMP server gets it too. Not the message: it can hold a secret.
        assertEquals(SendResult(0, 0, 1, "IllegalArgumentException", blocked = true), broken.drain(target))
        assertEquals(SendFailure.OTHER, failures.last())
    }

    @Test fun aFileThatTheFullQueueRemovedIsSkipped() {
        val q = queue()
        repeat(3) {
            q.add(byteArrayOf(it.toByte()))
            now += 1000
        }
        val posted = mutableListOf<Byte>()
        val failures = mutableListOf<SendFailure>()
        // While the first file is on its way, the second one goes.
        val poster = Poster { _, body -> if (posted.isEmpty()) q.files()[1].delete(); posted += body[0]; 200 }
        assertEquals(SendResult(2, 0, 0, null), QueueSender(q, poster, { failures += it }, maxJoinedBytes = 1).drain(target))
        assertEquals(listOf<Byte>(0, 2), posted)
        assertEquals(emptyList<SendFailure>(), failures)
    }

    /** A queue with files of [size] bytes: the first holds only 0, the second only 1, and so on. */
    private fun filled(count: Int, size: Int = 1) = queue().also { q ->
        repeat(count) {
            q.add(ByteArray(size) { _ -> it.toByte() })
            now += 1000
        }
    }

    @Test fun waitingFilesGoOutTogether() {
        val q = filled(5)
        val posted = mutableListOf<List<Byte>>()
        var done = 0
        var taken = 0
        val r = QueueSender(q, Poster { _, body -> posted += body.toList(); 200 }, onSent = { taken++ }) { done++ }.drain(target)
        assertEquals(SendResult(5, 0, 0, null), r)
        assertEquals(listOf(listOf<Byte>(0, 1, 2, 3, 4)), posted)
        assertEquals("once for each request", listOf(1, 1), listOf(taken, done))
    }

    @Test fun joinedRequestsHaveALimit() {
        val q = filled(5, size = 100)
        q.add(ByteArray(300) { 5 })
        now += 1000
        q.add(ByteArray(100) { 6 })
        val sizes = mutableListOf<Int>()
        assertEquals(7, QueueSender(q, Poster { _, body -> sizes += body.size; 200 }, maxJoinedBytes = 200).drain(target).sent)
        // A file above the limit goes alone.
        assertEquals(listOf(200, 200, 100, 300, 100), sizes)

        sizes.clear()
        QueueSender(filled(200, size = 1024), Poster { _, body -> sizes += body.size; 200 }).drain(target)
        assertEquals(listOf(128 * 1024, 72 * 1024), sizes)
    }

    @Test fun onlyTheBadFileIsDropped() {
        for (bad in 0..9) {
            val q = filled(10)
            val taken = mutableListOf<Byte>()
            var posts = 0
            var refused = 0
            var done = 0
            val failures = mutableListOf<SendFailure>()
            val poster = Poster { _, body -> posts++; if (bad.toByte() in body) 400.also { refused++ } else 200.also { taken += body.toList() } }
            val r = QueueSender(q, poster, { failures += it }) { done++ }.drain(target)
            assertEquals(SendResult(9, 1, 0, "HTTP 400, file dropped"), r)
            assertEquals("each other file once and in order", (0..9).map { it.toByte() } - bad.toByte(), taken)
            assertEquals(1, q.dropped)
            assertTrue("$posts requests for file $bad", posts <= 11)
            assertEquals("each refused request counts", List(refused) { SendFailure.HTTP_4XX }, failures)
            assertEquals("not for a request that is only split", posts - refused + 1, done)
        }
    }

    @Test fun filesThatAreTooLargeTogetherAreNotDropped() {
        val q = filled(20)
        val taken = mutableListOf<Byte>()
        val poster = Poster { _, body -> if (body.size > 3) 413 else 200.also { taken += body.toList() } }
        assertEquals(SendResult(20, 0, 0, null), QueueSender(q, poster).drain(target))
        assertEquals((0..19).map { it.toByte() }, taken)
    }

    @Test fun aFailureMakesTheNextRequestSmaller() {
        for (failure in listOf(SocketTimeoutException(), SocketException("Broken pipe"), null)) {
            val q = filled(8)
            val sizes = mutableListOf<Int>()
            val sender = QueueSender(q, Poster { _, body -> sizes += body.size; if (body.size <= 2) 200 else if (failure != null) throw failure else 502 })
            repeat(3) { sender.drain(target) }
            // Then what works stays for four requests, and only after them twice as much is tried.
            assertEquals(listOf(8, 4, 2, 2, 2, 2), sizes)
            repeat(20) { q.add(byteArrayOf(9)) }
            sizes.clear()
            sender.drain(target)
            assertEquals(listOf(4), sizes)
            sender.drain(target)
            assertEquals(listOf(4, 2, 2, 2, 2, 4), sizes)
            repeat(3) { sender.drain(target) }
            assertEquals("all get through", 0, q.files().size)
        }
    }

    @Test fun aFileThatCannotBeReadComesAfterTheOnesBeforeIt() {
        val q = filled(4)
        // A folder in place of the third file.
        q.files()[2].let { it.delete(); it.mkdir() }
        val posted = mutableListOf<Byte>()
        val failures = mutableListOf<SendFailure>()
        val r = QueueSender(q, Poster { _, body -> posted += body.toList(); 200 }, { failures += it }).drain(target)
        assertEquals(listOf<Byte>(0, 1), posted)
        assertEquals(listOf(2, 2), listOf(r.sent, r.left))
        assertNotNull(r.error)
        assertEquals(listOf(SendFailure.OTHER), failures)
    }

    @Test fun withoutAConnectionTheRequestStaysLarge() {
        for (failure in listOf(UnknownHostException(), ConnectException())) {
            val q = filled(8)
            val sizes = mutableListOf<Int>()
            var network = false
            val sender = QueueSender(q, Poster { _, body -> if (!network) throw failure; sizes += body.size; 200 })
            repeat(5) { sender.drain(target) }
            network = true
            assertEquals(8, sender.drain(target).sent)
            assertEquals(listOf(8), sizes)
        }
    }
}
