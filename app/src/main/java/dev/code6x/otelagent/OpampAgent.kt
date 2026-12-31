package dev.code6x.otelagent

import android.util.Log
import dev.code6x.otelagent.config.ConfigStore
import dev.code6x.otelagent.config.Endpoints
import dev.code6x.otelagent.config.Layers
import dev.code6x.otelagent.config.RemoteResult
import io.opentelemetry.opamp.client.OpampClient
import io.opentelemetry.opamp.client.OpampClientBuilder
import io.opentelemetry.opamp.client.internal.connectivity.http.HttpSender
import io.opentelemetry.opamp.client.internal.connectivity.http.OkHttpSender
import io.opentelemetry.opamp.client.internal.connectivity.websocket.OkHttpWebSocket
import io.opentelemetry.opamp.client.internal.request.delay.PeriodicDelay
import io.opentelemetry.opamp.client.internal.request.service.HttpRequestService
import io.opentelemetry.opamp.client.internal.request.service.WebSocketRequestService
import io.opentelemetry.opamp.client.internal.response.MessageData
import io.opentelemetry.opamp.client.internal.state.State
import io.opentelemetry.opamp.client.request.service.RequestService
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import opamp.proto.AgentConfigFile
import opamp.proto.AgentConfigMap
import opamp.proto.AgentRemoteConfig
import opamp.proto.ComponentHealth
import opamp.proto.EffectiveConfig
import opamp.proto.RemoteConfigStatus
import opamp.proto.RemoteConfigStatuses
import opamp.proto.ServerErrorResponse
import java.io.IOException
import java.io.UncheckedIOException
import java.time.Duration

/**
 * The OpAMP client (opentelemetry-java-contrib), over WebSocket (ws://, wss://) or HTTP polling
 * (http://, https://). The server sends a config document of the same shape as the local file.
 * A good one is kept on the phone and applied; a bad one is refused (status FAILED) and the last
 * good one stays; an empty one changes nothing. Reports the effective config and the health.
 */
class OpampAgent(
    val endpoint: String,
    val headers: Map<String, String>,
    /** Between two pings on a WebSocket; 0: none. */
    val pingSeconds: Int,
    /** From a message to the next poll over HTTP. Asked after each message. */
    private val pollSeconds: () -> Int,
    private val store: ConfigStore,
    private val instanceUid: ByteArray,
    private val effectiveJson: () -> String,
    private val onApplied: () -> Unit,
) {
    private var client: OpampClient? = null

    /** Hash (hex) of the last config offer we handled, so each offer is handled once. */
    @Volatile private var lastSeen = store.opampHash(endpoint)

    /** What the screen shows about the last config, after "connected"; empty: no config of the server in use. */
    @Volatile private var configText = ""

    private val effective = object : State.EffectiveConfig() {
        override fun get(): EffectiveConfig = EffectiveConfig.Builder()
            .config_map(AgentConfigMap.Builder().config_map(mapOf("" to AgentConfigFile.Builder()
                .body(effectiveJson().encodeUtf8()).content_type("application/json").build())).build())
            .build()
    }

    fun start() {
        AgentState.opampStatus = "connecting"
        // The same after a failure: what a lost message held goes out with the next one, and an export sends one.
        val poll = object : PeriodicDelay {
            override fun getNextDelay() = Duration.ofSeconds(pollSeconds().toLong())
            override fun reset() {}
        }
        // No redirects: the config is kept for this endpoint, so it must come from this server.
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .pingInterval(Duration.ofSeconds(pingSeconds.toLong()))
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                for ((name, value) in headers) request.header(name, value)
                chain.proceed(request.build())
            }
            .build()
        val service: RequestService = if (endpoint.startsWith("ws")) {
            WebSocketRequestService.create(OkHttpWebSocket.create(endpoint, http), PeriodicDelay.ofFixedDuration(Duration.ofSeconds(30)))
        } else {
            HttpRequestService.create(KeepingHttpSender(OkHttpSender.create(endpoint, http), ::connectFailed), poll, poll)
        }
        val c = OpampClient.builder()
            .setRequestService(service)
            .setInstanceUid(instanceUid)
            .putIdentifyingAttribute("service.name", "android-otel-device-agent")
            .putIdentifyingAttribute("service.version", BuildConfig.VERSION_NAME)
            .putNonIdentifyingAttribute("os.type", "android")
            .enableRemoteConfig()
            .enableEffectiveConfigReporting()
            .setEffectiveConfigState(effective)
            .enableHealthReporting(health())
            .build(Callbacks())
        client = c
        // After a restart: report the config that is still in effect.
        val hash = reportSaved(c)
        Log.i(TAG, "OpAMP client started, last config hash ${hash.ifEmpty { "none" }}")
    }

    /** After [stop], a last answer of this server can still come. The next client may already run. */
    @Volatile private var stopped = false

    /** Held to handle an offer and to report the saved config, so an old status or text never replaces a newer one. */
    private val lock = Any()

    fun stop() {
        synchronized(lock) { stopped = true }
        try {
            client?.close()
        } catch (e: Exception) {
            Log.w(TAG, "OpAMP close: ${e.message}")
        }
        client = null
        Log.i(TAG, "OpAMP client stopped")
    }

    /**
     * The config in use changed: report it. An offer that is not in use (refused before, or the
     * saved one that the other layers refuse now) is checked again: the status does not hold its
     * hash any more, so the server offers it again.
     */
    fun configChanged() {
        reportSaved(client ?: return)
        effective.notifyUpdate()
    }

    /**
     * Reports if the saved config is in use, and returns its hash (empty: not in use). The client
     * sends nothing when the status is the same as before.
     */
    private fun reportSaved(client: OpampClient): String = synchronized(lock) {
        val hash = store.opampHash(endpoint)
        lastSeen = hash
        configText = if (hash.isEmpty()) "" else "; config $hash applied"
        // Over WebSocket the client may be connected already.
        if (AgentState.opampStatus.startsWith("connected")) AgentState.opampStatus = "connected$configText"
        client.setRemoteConfigStatus(savedStatus(hash))
        hash
    }

    /** Reports version, last export and buffer size. */
    fun updateHealth() {
        client?.setHealth(health())
    }

    private fun health(): ComponentHealth {
        val export = if (AgentState.lastExportMs == 0L) "none" else
            java.time.Instant.ofEpochMilli(AgentState.lastExportMs).toString() + " " + AgentState.lastExportResult
        val ok = AgentState.lastExportResult.isEmpty() || AgentState.lastExportResult.startsWith("ok")
        val now = System.currentTimeMillis() * 1_000_000
        return ComponentHealth.Builder()
            .healthy(ok)
            .start_time_unix_nano(AgentState.processStartMs * 1_000_000)
            .status_time_unix_nano(now)
            .status("version ${BuildConfig.VERSION_NAME}; last export $export; buffer ${AgentState.queueBytes} bytes in ${AgentState.queueFiles} files")
            .last_error(if (ok) "" else AgentState.lastExportResult)
            .build()
    }

    private fun connectFailed(throwable: Throwable?) {
        if (stopped) return
        AgentState.opampStatus = "connect failed: ${throwable?.javaClass?.simpleName}: ${Endpoints.safeText("${throwable?.message}")}"
        Log.w(TAG, "OpAMP ${AgentState.opampStatus}")
    }

    /**
     * Without a connection the library (1.63.0) forgets what the message held, for example a config
     * status. It keeps that for the next message when the sender fails in any other way, so here a
     * network error is such a failure. The library then does not call onConnectFailed: [onFailed] does.
     * An answer that is not OK, for example 401 for a wrong login, is reported here too: the library tells nobody.
     * Still forgotten: what was sent when the answer is OK but cannot be read, as from a login page.
     */
    private class KeepingHttpSender(private val sender: HttpSender, private val onFailed: (IOException) -> Unit) : HttpSender {
        override fun send(writer: HttpSender.BodyWriter, contentLength: Int): HttpSender.Response = try {
            sender.send(writer, contentLength).also {
                if (it.statusCode() !in 200..299) onFailed(IOException("HTTP ${it.statusCode()}"))
            }
        } catch (e: IOException) {
            onFailed(e)
            throw UncheckedIOException(e)
        }
    }

    private inner class Callbacks : OpampClient.Callbacks {
        override fun onConnect(client: OpampClient) {
            // Over HTTP this comes with every answer.
            synchronized(lock) { if (stopped) return else AgentState.opampStatus = "connected$configText" }
            Log.i(TAG, "OpAMP connected")
        }

        override fun onConnectFailed(client: OpampClient, throwable: Throwable?) = connectFailed(throwable)

        override fun onErrorResponse(client: OpampClient, error: ServerErrorResponse) {
            // Not its text: the server may repeat our URL or a header in it.
            Log.w(TAG, "OpAMP server error: ${error.type}")
        }

        override fun onMessage(client: OpampClient, data: MessageData) {
            val remote = data.remoteConfig ?: return
            synchronized(lock) { if (!stopped) handleOffer(client, remote) }
        }

        private fun handleOffer(client: OpampClient, remote: AgentRemoteConfig) {
            val hash = remote.config_hash.hex()
            // The server offers the same config again on each poll: handle each hash once.
            if (hash == lastSeen) return
            lastSeen = hash
            val files = remote.config?.config_map.orEmpty()
            val body = files[""]?.body?.utf8() ?: files.values.singleOrNull()?.body?.utf8()
            val result = when {
                files.isEmpty() -> RemoteResult.Kept
                body == null -> RemoteResult.Refused("send one config file (name \"\")")
                else -> Layers.checkRemote(Layers.usable(store.baseLayers()), body)
            }
            when (result) {
                is RemoteResult.Applied -> {
                    try {
                        store.saveOpamp(endpoint, body!!, hash)
                    } catch (e: Exception) {
                        lastSeen = "" // try again with the next offer
                        client.setRemoteConfigStatus(status(remote.config_hash.toByteArray(), RemoteConfigStatuses.RemoteConfigStatuses_FAILED, "not saved: ${e.message}"))
                        configText = "; config $hash not saved: ${e.message}"
                        AgentState.opampStatus = "connected$configText"
                        Log.e(TAG, "OpAMP config not saved, hash $hash", e)
                        return
                    }
                    client.setRemoteConfigStatus(status(remote.config_hash.toByteArray(), RemoteConfigStatuses.RemoteConfigStatuses_APPLIED, ""))
                    configText = "; config $hash applied"
                    AgentState.opampStatus = "connected$configText"
                    Log.i(TAG, "OpAMP config applied, hash $hash")
                    onApplied()
                }
                is RemoteResult.Refused -> {
                    client.setRemoteConfigStatus(status(remote.config_hash.toByteArray(), RemoteConfigStatuses.RemoteConfigStatuses_FAILED, result.reason))
                    configText = "; config $hash refused: ${result.reason}"
                    AgentState.opampStatus = "connected$configText"
                    Log.w(TAG, "OpAMP config refused, hash $hash: ${result.reason}; the last good config stays")
                }
                RemoteResult.Kept -> Log.i(TAG, "OpAMP empty config, hash $hash: the last good config stays")
            }
        }
    }

    companion object {
        const val TAG = "OtelAgent"

        fun newUid(): String = OpampClientBuilder.createRandomInstanceUid().toByteString().hex()

        private fun status(hash: ByteArray, s: RemoteConfigStatuses, error: String) = RemoteConfigStatus.Builder()
            .last_remote_config_hash(hash.toByteString()).status(s).error_message(error).build()

        /**
         * The status for the saved config with this [hash] (hex): `APPLIED`, or `UNSET` without a hash
         * when [hash] is empty (no saved config, or not in use), so the server offers its config again.
         */
        fun savedStatus(hash: String): RemoteConfigStatus = status(
            hash.decodeHex(),
            if (hash.isEmpty()) RemoteConfigStatuses.RemoteConfigStatuses_UNSET else RemoteConfigStatuses.RemoteConfigStatuses_APPLIED,
            "",
        )

        fun String.decodeHex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
