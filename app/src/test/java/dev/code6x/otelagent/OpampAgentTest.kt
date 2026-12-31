package dev.code6x.otelagent

import android.content.ContextWrapper
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.ConfigStore
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import opamp.proto.AgentConfigFile
import opamp.proto.AgentConfigMap
import opamp.proto.AgentRemoteConfig
import opamp.proto.AgentToServer
import opamp.proto.RemoteConfigStatus
import opamp.proto.RemoteConfigStatuses
import opamp.proto.ServerToAgent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** The config status that a real local OpAMP server gets, after a change of the local file. */
class OpampAgentTest {
    @get:Rule val dir = TemporaryFolder()

    /**
     * The app without its Android service, and its OpAMP server. The server offers its config on
     * each message ([always]), or only when the last status of the app has another hash.
     */
    private inner class Setup(private val always: Boolean) : AutoCloseable {
        @Volatile var offer = "0a" to """{"wake_policy": "never"}"""
        @Volatile private var offline = false
        @Volatile var code = 200
        @Volatile var pollSeconds = 30
        @Volatile private var lost = 0
        @Volatile var messages = 0
            private set
        private var last = RemoteConfigStatus.Builder().build()
        private val statuses = mutableListOf<String>()

        private val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        private val endpoint = "http://127.0.0.1:${socket.localPort}/v1/opamp"
        private val files: File = dir.newFolder()
        private val store = ConfigStore(object : ContextWrapper(null) {
            override fun getFilesDir(): File = files
        })
        private val tick = Executors.newSingleThreadExecutor()
        private val agent = OpampAgent(
            endpoint, mapOf("Authorization" to "Basic dGVzdA=="), 0, { pollSeconds }, store, ByteArray(16) { 1 }, { ConfigLoader.effectiveJson(store.load().entries) }, { reload() },
        )

        private fun reload() {
            tick.execute { agent.configChanged() }
        }

        private fun answer(s: Socket) {
            val input = DataInputStream(s.getInputStream())
            fun line() = generateSequence { input.readByte().toInt().toChar() }.takeWhile { it != '\n' }.joinToString("").trim()
            val head = generateSequence { line().ifEmpty { null } }.toList()
            assertEquals(listOf("Basic dGVzdA=="), head.filter { it.startsWith("authorization:", ignoreCase = true) }.map { it.substringAfter(':').trim() })
            val length = head
                .single { it.startsWith("content-length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
            val message = AgentToServer.ADAPTER.decode(ByteArray(length).also { input.readFully(it) })
            val (hash, body) = offer
            val answer = ServerToAgent.Builder().instance_uid(message.instance_uid)
            synchronized(statuses) {
                messages++
                message.remote_config_status?.let {
                    last = it
                    statuses += listOf(it.status.name.substringAfter('_'), it.last_remote_config_hash.hex(), it.error_message)
                        .filter(String::isNotEmpty).joinToString(" ")
                }
                if (always || last.last_remote_config_hash.hex() != hash) {
                    val file = AgentConfigFile.Builder().body(body.encodeUtf8()).build()
                    answer.remote_config(
                        AgentRemoteConfig.Builder().config_hash(hash.decodeHex())
                            .config(AgentConfigMap.Builder().config_map(mapOf("" to file)).build()).build(),
                    )
                }
            }
            val out = answer.build().encode()
            s.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n".toByteArray() + out)
        }

        fun start() {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    try {
                        socket.accept().use { if (offline) lost++ else answer(it) }
                    } catch (_: IOException) {
                    }
                }
            }
            tick.execute { agent.start() }
        }

        /** Imports a local file, with or without an exporter endpoint. */
        fun localFile(exporter: Boolean) {
            val url = if (exporter) "https://collector.example/v1/metrics" else ""
            store.import("""{"exporter": {"endpoint": "$url"}, "opamp": {"endpoint": "$endpoint"}}""")
        }

        fun changeLocalFile(exporter: Boolean) {
            localFile(exporter)
            reload()
        }

        /** Runs [change] while each message to the server is lost, and waits until the app sends no more. */
        fun withoutNetwork(change: () -> Unit) {
            offline = true
            change()
            var before = 0
            repeat(100) {
                Thread.sleep(200)
                if (lost > 0 && lost == before && AgentState.opampStatus.startsWith("connect failed: ")) {
                    offline = false
                    return
                }
                before = lost
            }
            fail("always=$always: $lost messages, ${AgentState.opampStatus}")
        }

        fun waitForMessages(count: Int) {
            val end = System.nanoTime() + 10_000_000_000
            while (messages < count && System.nanoTime() < end) Thread.sleep(20)
            assertTrue("$messages messages", messages >= count)
        }

        /** A message to the server, with no change of the config. */
        fun nextMessage() {
            tick.execute { agent.updateHealth() }
        }

        /**
         * Since the last call the app sent these statuses, and then it stopped sending messages. A
         * loop never stops; the next poll comes only after 30 s.
         */
        fun expect(vararg expected: String) {
            var before = -1
            repeat(100) {
                Thread.sleep(100)
                synchronized(statuses) {
                    if (statuses == expected.toList() && messages == before) {
                        statuses.clear()
                        return
                    }
                    before = messages
                }
            }
            synchronized(statuses) {
                fail("always=$always: expected ${expected.toList()} and then no message, but got ${statuses.take(9)} in $messages messages")
            }
        }

        override fun close() {
            tick.submit { agent.stop() }.get()
            tick.shutdown()
            socket.close()
        }
    }

    private fun withBothServers(test: Setup.() -> Unit) = listOf(false, true).forEach { always -> Setup(always).use(test) }

    private val noExporter = "FAILED 0a no exporter endpoint"

    @Test fun theStatusOfTheSavedConfig() {
        val used = OpampAgent.savedStatus("0a1b")
        assertEquals(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED, used.status)
        assertEquals("0a1b", used.last_remote_config_hash.hex())
        // Not in use: the same as before any config, so no hash that keeps the server from a new offer.
        assertEquals(RemoteConfigStatus.Builder().build(), OpampAgent.savedStatus(""))
    }

    @Test fun aRefusedConfigIsUsedAfterTheLocalFileIsRepaired() = withBothServers {
        localFile(exporter = false)
        start()
        expect("UNSET", noExporter)
        changeLocalFile(exporter = true)
        expect("UNSET", "APPLIED 0a")
    }

    /** The server does not ask for the lost status, as some real ones do not. */
    @Test fun aStatusIsNotLostWithoutNetwork() = withBothServers {
        localFile(exporter = false)
        start()
        expect("UNSET", noExporter)
        withoutNetwork { changeLocalFile(exporter = true) }
        nextMessage()
        expect("UNSET", "APPLIED 0a")
    }

    @Test fun aConfigThatIsNotUsedAnyMoreIsNotReportedAsApplied() = withBothServers {
        localFile(exporter = true)
        start()
        expect("UNSET", "APPLIED 0a")
        changeLocalFile(exporter = false)
        expect("UNSET", noExporter)
        // The saved config is in use again.
        changeLocalFile(exporter = true)
        expect("APPLIED 0a")
    }

    @Test fun aConfigThatStaysRefusedIsRefusedOnceForEachChange() = withBothServers {
        localFile(exporter = true)
        start()
        expect("UNSET", "APPLIED 0a")
        offer = "0b" to """{"wake_policy": "sometimes"}"""
        val refused = "FAILED 0b wake_policy: must be one of never, when_charging, always"
        changeLocalFile(exporter = true)
        expect(refused)
        // Config 0a is in use all the time.
        changeLocalFile(exporter = true)
        expect("APPLIED 0a", refused)
        changeLocalFile(exporter = false)
        expect("UNSET", refused)
        changeLocalFile(exporter = false)
        expect("UNSET", refused)
    }

    /** A status goes to the server in a message of its own, so an answer came after each of these texts. */
    @Test fun theScreenKeepsTheTextAboutTheLastConfig() = withBothServers {
        localFile(exporter = false)
        start()
        expect("UNSET", noExporter)
        assertEquals("connected; config 0a refused: no exporter endpoint", AgentState.opampStatus)
        changeLocalFile(exporter = true)
        expect("UNSET", "APPLIED 0a")
        assertEquals("connected; config 0a applied", AgentState.opampStatus)
        offer = "0b" to """{"wake_policy": "sometimes"}"""
        nextMessage()
        val reason = "wake_policy: must be one of never, when_charging, always"
        expect("FAILED 0b $reason")
        nextMessage()
        expect()
        assertEquals("connected; config 0b refused: $reason", AgentState.opampStatus)
    }

    @Test fun theScreenShowsThatTheServerRefusesTheLogin() = Setup(always = false).use { s ->
        s.code = 401
        s.start()
        val end = System.nanoTime() + 10_000_000_000
        while (!AgentState.opampStatus.startsWith("connect failed") && System.nanoTime() < end) Thread.sleep(20)
        assertEquals("connect failed: IOException: HTTP 401", AgentState.opampStatus)
    }

    @Test fun theNextPollComesAfterTheIntervalThatIsInUseNow() = Setup(always = false).use { s ->
        s.localFile(exporter = true)
        s.pollSeconds = 1
        s.start()
        s.waitForMessages(6)
        s.pollSeconds = 86400
        // The poll that waits already still comes. After this message none does.
        s.nextMessage()
        Thread.sleep(1500)
        val before = s.messages
        Thread.sleep(2500)
        assertEquals(before, s.messages)
        s.pollSeconds = 1
        s.nextMessage()
        s.waitForMessages(before + 3)
    }

    /** A server that takes the WebSocket and then sends nothing, as when the network is gone. */
    private fun silentWebSocket(pingSeconds: Int, test: (opcodes: List<Int>) -> Unit) = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { socket ->
        val opcodes = CopyOnWriteArrayList<Int>()
        thread(isDaemon = true) {
            try {
                val s = socket.accept()
                val input = DataInputStream(s.getInputStream())
                fun line() = generateSequence { input.readByte().toInt().toChar() }.takeWhile { it != '\n' }.joinToString("").trim()
                val key = generateSequence { line().ifEmpty { null } }.toList()
                    .single { it.startsWith("sec-websocket-key:", ignoreCase = true) }.substringAfter(':').trim()
                val accept = "${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".encodeUtf8().sha1().base64()
                s.getOutputStream().write("HTTP/1.1 101 X\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                while (true) {
                    opcodes += input.readUnsignedByte() and 15
                    val length = when (val n = input.readUnsignedByte() and 127) {
                        126 -> input.readUnsignedShort()
                        127 -> input.readLong().toInt()
                        else -> n
                    }
                    input.readFully(ByteArray(4 + length)) // the mask and the data
                }
            } catch (_: IOException) {
            }
        }
        val store = ConfigStore(object : ContextWrapper(null) {
            override fun getFilesDir(): File = dir.root
        })
        val agent = OpampAgent("ws://127.0.0.1:${socket.localPort}/", emptyMap(), pingSeconds, { 30 }, store, ByteArray(16) { 1 }, { "{}" }, {})
        agent.start()
        try {
            test(opcodes)
        } finally {
            agent.stop()
        }
    }

    private val ping = 9

    @Test fun aWebSocketWithoutAnAnswerToAPingIsClosed() = silentWebSocket(pingSeconds = 1) { opcodes ->
        val end = System.nanoTime() + 10_000_000_000
        while (!AgentState.opampStatus.startsWith("connect failed") && System.nanoTime() < end) Thread.sleep(20)
        assertTrue(AgentState.opampStatus, AgentState.opampStatus.startsWith("connect failed: SocketTimeoutException: sent ping"))
        assertEquals(1, opcodes.count { it == ping })
    }

    @Test fun aWebSocketDoesNotPingWithoutAnInterval() = silentWebSocket(pingSeconds = 0) { opcodes ->
        Thread.sleep(2500)
        assertTrue(opcodes.isNotEmpty() && ping !in opcodes)
        assertEquals("connected", AgentState.opampStatus)
    }

    @Test fun noStatusIsSentWhenItDidNotChange() = withBothServers {
        localFile(exporter = true)
        start()
        expect("UNSET", "APPLIED 0a")
        changeLocalFile(exporter = true)
        expect()
    }
}
