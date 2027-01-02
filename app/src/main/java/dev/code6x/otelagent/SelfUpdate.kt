package dev.code6x.otelagent

import dev.code6x.otelagent.config.ConfigException
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.SelfUpdateConfig
import dev.code6x.otelagent.config.UpdateMode
import org.json.JSONArray
import org.json.JSONObject

// The self-update without Android classes, so that unit tests can check it. What Android does is in Updater.kt.

/** Why there is no update, as a text for the screen. With [network] it can work the next time, so it does not count as a try. */
class UpdateException(message: String, val network: Boolean = false) : Exception(message)

/** The APK of a release, and what the download must be. */
data class UpdateApk(val url: String, val size: Long, val sha256: String)

/** A release of this app on GitHub. [version] is X.Y.Z. */
class Release(val version: String, private val assets: JSONArray) {
    /** The version code of its APK. */
    val code: Int = versionCode(version)

    /** Not from the answer of the server: a tap opens it in the browser. */
    val page: String get() = "https://github.com/code6x/android-otel-device-agent/releases/tag/v$version"

    /** Throws [UpdateException] when the release does not have all that is needed to check the APK. */
    fun apk(): UpdateApk {
        val name = "android-otel-device-agent-$version.apk"
        val asset = (0 until assets.length()).mapNotNull(assets::optJSONObject).firstOrNull { it.optString("name") == name }
            ?: throw UpdateException("the release has no $name")
        val sha256 = SHA256.matchEntire(asset.optString("digest"))?.groupValues?.get(1)
            ?: throw UpdateException("the release has no sha256 for $name")
        val size = asset.optLong("size")
        if (size !in 1..MAX_APK) throw UpdateException("the release has a wrong size for $name: $size bytes")
        return UpdateApk(asset.optString("browser_download_url"), size, sha256)
    }

    companion object {
        /** Our APK has about 2 MB. */
        const val MAX_APK = 50L * 1024 * 1024
        private val TAG = Regex("v(\\d{1,4}\\.\\d{1,2}\\.\\d{1,2})")
        private val SHA256 = Regex("sha256:([0-9a-f]{64})")

        /** Reads the answer of the GitHub API for one release. */
        fun parse(json: String): Release {
            val doc = try {
                ConfigLoader.parsing { JSONObject(json) }
            } catch (_: ConfigException) {
                throw UpdateException("the answer of the server is not valid JSON")
            }
            val version = TAG.matchEntire(doc.optString("tag_name"))?.groupValues?.get(1)
                ?: throw UpdateException("the newest release has no version like v1.2.3")
            return Release(version, doc.optJSONArray("assets") ?: JSONArray())
        }

        /** As in app/build.gradle.kts. */
        fun versionCode(version: String): Int = version.split('.').map(String::toInt).let { (x, y, z) -> x * 10000 + y * 100 + z }
    }
}

/** What the app remembers about its updates. */
data class UpdateState(
    /** The last check (wall clock), and why it did not work; empty: it worked. */
    val checkedMs: Long = 0,
    val checkError: String = "",
    /** The version that the last good check found. All fields below are about this version, but not [noSilent]. */
    val newest: String = "",
    /** The notification of the mode `notify` was shown. */
    val notified: Boolean = false,
    /** Downloads since Android last asked the user, and the time of the last one (wall clock). */
    val tries: Int = 0,
    val triedMs: Long = 0,
    /** The user said no to this version. */
    val refused: Boolean = false,
    /** The install session that Android has; 0: none. */
    val session: Int = 0,
    /** How far the update is, or why it did not work. */
    val result: String = "",
    /** The phone refused this version, also in a session that must ask the user. So only the release page is left. */
    val blocked: Boolean = false,
    /** The build of the system that refused an install without a question to the user; empty: none did. */
    val noSilent: String = "",
) {
    /** What the phone refused holds only for the [build] of the system that refused it: another one may be better. */
    fun on(build: String): UpdateState =
        if (noSilent.isEmpty() || noSilent == build) this else copy(blocked = false, noSilent = "")

    /** Must a session ask the user? Else Android 12 and newer may install it without a tap. */
    fun mustAsk(sdk: Int): Boolean = sdk < 31 || noSilent.isNotEmpty()

    /** The last good check found [version]. */
    fun found(version: String, now: Long): UpdateState = about(version).copy(checkedMs = now, checkError = "")

    /** Forgets all about another version. */
    fun about(version: String): UpdateState =
        if (version == newest) this else UpdateState(checkedMs = checkedMs, checkError = checkError, newest = version, noSilent = noSilent)

    /** Android asks the user, so this download was not in vain. It may need another one after each reboot. */
    fun asked(): UpdateState =
        copy(tries = 0, result = "Android waits for your OK. Tap on the notification, or press the button to start again")

    /** Android did not install it: [end], and the text [why]. [build] is the one of the system. */
    fun ended(end: UpdateEnd, why: String?, build: String): UpdateState {
        val s = copy(session = 0, refused = end == UpdateEnd.SAID_NO, result = "not installed: $why")
        return when (end) {
            UpdateEnd.SAID_NO -> s
            // [asked] has set the tries back. Without a pause such a phone would ask the user again after each check.
            UpdateEnd.FAILED -> if (noSilent.isEmpty()) s else s.copy(tries = UpdatePlan.MAX_TRIES)
            // The download was not in vain: the question comes next.
            UpdateEnd.ASK_USER -> s.copy(
                tries = 0, noSilent = build,
                result = "this phone does not install it without your OK ($why). When no question comes, press the button",
            )
            // The notification of the mode `notify` was about something else.
            UpdateEnd.OPEN_PAGE -> s.copy(
                notified = false, blocked = true, noSilent = build,
                result = "not installed: this phone refuses it, also with a question to you ($why). Install it from its release page",
            )
        }
    }

    /**
     * Android has the APK and waits, and [committed] is the session that this process gave to it. A session from before a
     * reboot must not be used again: Android 11 and newer forgets its package name. Then the system process of Android 11
     * crashes, and Android 12 does not open its question.
     */
    fun waits(committed: Int): Boolean = session != 0 && session == committed
}

/** What a check leads to. */
enum class UpdateStep { NOTHING, NOTIFY, INSTALL, ASK_AGAIN }

/**
 * Why Android did not install the APK. [ASK_USER]: the phone refused an install that may be without a question, so now the
 * user must be asked. [OPEN_PAGE]: it refused that too, so the user gets the release page. [FAILED]: all else.
 */
enum class UpdateEnd { SAID_NO, ASK_USER, OPEN_PAGE, FAILED }

object UpdatePlan {
    /** After so many downloads of one version the job makes a pause before each new one. The button does not wait. */
    const val MAX_TRIES = 3
    const val PAUSE_MS = 7 * 86_400_000L

    /** [waits]: Android has the APK already, and can ask again. */
    fun step(mode: UpdateMode, installed: Int, release: Release, state: UpdateState, waits: Boolean, now: Long): UpdateStep = when {
        release.code <= installed || mode == UpdateMode.OFF -> UpdateStep.NOTHING
        mode == UpdateMode.NOTIFY -> if (state.notified) UpdateStep.NOTHING else UpdateStep.NOTIFY
        waits -> UpdateStep.ASK_AGAIN
        state.refused -> UpdateStep.NOTHING
        state.blocked -> if (state.notified) UpdateStep.NOTHING else UpdateStep.NOTIFY
        state.tries >= MAX_TRIES && now - state.triedMs in 0 until PAUSE_MS -> UpdateStep.NOTHING
        else -> UpdateStep.INSTALL
    }

    /**
     * Did the user say no? Android also calls an install aborted when it ended it for a reason of its own, and when
     * the user only closed the hint that "Install unknown apps" is not [allowed].
     */
    fun saidNo(aborted: Boolean, message: String?, allowed: Boolean): Boolean =
        aborted && allowed && message.orEmpty().contains("User rejected permissions")

    /**
     * What an install that did not work leads to. [mustAsk]: see [UpdateState.mustAsk]. HyperOS of Xiaomi calls an install
     * aborted with "Permission denied" when it refuses one without a question. Android itself has no such text for that.
     */
    fun end(aborted: Boolean, message: String?, allowed: Boolean, mustAsk: Boolean): UpdateEnd = when {
        saidNo(aborted, message, allowed) -> UpdateEnd.SAID_NO
        !aborted || !message.orEmpty().contains("Permission denied") -> UpdateEnd.FAILED
        mustAsk -> UpdateEnd.OPEN_PAGE
        else -> UpdateEnd.ASK_USER
    }

    /** Checks what is in the downloaded APK; null: Android cannot read it. */
    fun checkApk(release: Release, installed: Int, name: String, apkName: String?, apkCode: Int?) {
        when {
            apkName == null || apkCode == null -> throw UpdateException("the download is not an APK")
            apkName != name -> throw UpdateException("the download is another app: $apkName")
            apkCode != release.code -> throw UpdateException("the version code of the download is $apkCode, not ${release.code}")
            apkCode <= installed -> throw UpdateException("the download is not newer than this app")
        }
    }

    /** For the screen. */
    fun text(config: SelfUpdateConfig, installed: String, state: UpdateState, time: (Long) -> String): String {
        val lines = mutableListOf("This version: $installed")
        lines += "Self-update: ${config.mode.key}" + if (config.mode == UpdateMode.OFF) "" else
            " (every ${config.intervalSeconds} s, ${if (config.metered) "on any network" else "not on a metered network"})"
        lines += "Last check: ${time(state.checkedMs)}" + if (state.checkError.isEmpty()) "" else " (error: ${state.checkError})"
        if (state.newest.isNotEmpty()) lines += "Newest version: ${state.newest}"
        if (state.result.isNotEmpty()) lines += "Update to ${state.newest}: ${state.result}"
        return lines.joinToString("\n")
    }
}
