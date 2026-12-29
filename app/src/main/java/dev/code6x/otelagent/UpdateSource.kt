package dev.code6x.otelagent

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Reads the newest release of this app, and its APK, from GitHub. It sends nothing about the phone. */
class UpdateSource(private val url: String = BuildConfig.UPDATE_URL) {
    private val client by lazy { OkHttpClient.Builder().followSslRedirects(false).build() } // Never from https to http.
    @Volatile private var call: Call? = null
    @Volatile var stopped = false
        private set

    /** Ends a request that runs, and all later ones. */
    fun stop() {
        stopped = true
        call?.cancel()
    }

    fun newest(): Release = get(url, CHECK_S) { body ->
        val answer = body.source()
        if (network { answer.request(MAX_ANSWER + 1) }) throw UpdateException("the answer of the server is too long")
        Release.parse(answer.readUtf8())
    }

    /** Writes the APK to [file]. Throws [UpdateException] when it is not the one that [apk] says. */
    fun download(apk: UpdateApk, file: File) {
        if (url.startsWith("https:") && !apk.url.startsWith("https:")) throw UpdateException("the address of the APK is not https")
        get(apk.url, DOWNLOAD_S) { body ->
            val sha = MessageDigest.getInstance("SHA-256")
            val part = ByteArray(64 * 1024)
            var size = 0L
            val from = body.byteStream()
            file.outputStream().use { out ->
                while (true) {
                    val n = network { from.read(part) }
                    if (n < 0) break
                    size += n
                    if (size > apk.size) break
                    sha.update(part, 0, n)
                    out.write(part, 0, n)
                }
            }
            if (size != apk.size) throw UpdateException("the download has ${if (size > apk.size) "more" else "less"} than ${apk.size} bytes")
            if (sha.digest().joinToString("") { "%02x".format(it) } != apk.sha256) throw UpdateException("the sha256 of the download is wrong")
        }
    }

    private fun <T> get(from: String, seconds: Long, read: (ResponseBody) -> T): T {
        val request = try {
            Request.Builder().url(from).header("User-Agent", "android-otel-device-agent").build()
        } catch (_: IllegalArgumentException) {
            throw UpdateException("the address of the download is not valid")
        }
        val c = client.newBuilder().callTimeout(seconds, TimeUnit.SECONDS).build().newCall(request)
        call = c
        if (stopped) c.cancel()
        return network { c.execute() }.use {
            if (it.code != 200) throw UpdateException("the server answers HTTP ${it.code}", network = true)
            read(it.body)
        }
    }

    private fun <T> network(run: () -> T): T = try {
        run()
    } catch (e: IOException) {
        throw UpdateException(if (stopped) STOPPED else "${e.javaClass.simpleName}: ${e.message}", network = true)
    }

    companion object {
        const val STOPPED = "it was stopped before the end, for example because the network was gone"

        /** Together shorter than the 10 minutes that Android gives a job. */
        private const val CHECK_S = 60L
        private const val DOWNLOAD_S = 480L
        private const val MAX_ANSWER = 1024L * 1024
    }
}
