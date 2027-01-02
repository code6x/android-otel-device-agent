package dev.code6x.otelagent

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.code6x.otelagent.config.SelfUpdateConfig
import dev.code6x.otelagent.config.UpdateMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class SelfUpdateTest {
    private val sha = "0123456789abcdef".repeat(4)

    /** The parts of an answer of the GitHub API that the app reads. */
    private fun answer(tag: String = "v0.8.0", digest: Any? = "sha256:$sha", size: Any? = 1_900_000, name: String = "android-otel-device-agent-0.8.0.apk") =
        JSONObject().put("tag_name", tag).put("prerelease", false).put(
            "assets",
            JSONArray()
                .put(JSONObject().put("name", "$name.sha256").put("size", 102).put("digest", "sha256:" + "f".repeat(64)))
                .put(JSONObject().put("name", name).put("size", size).put("digest", digest).put("browser_download_url", "https://example.com/a.apk")),
        ).toString()

    private fun refused(part: String, run: () -> Unit) {
        val e = assertThrows(UpdateException::class.java) { run() }
        assertTrue("'${e.message}' has '$part'", e.message!!.contains(part))
        assertFalse("a try", e.network)
    }

    @Test fun readsTheNewestRelease() {
        val r = Release.parse(answer())
        assertEquals("0.8.0", r.version)
        assertEquals(800, r.code)
        assertEquals("https://github.com/code6x/android-otel-device-agent/releases/tag/v0.8.0", r.page)
        assertEquals(UpdateApk("https://example.com/a.apk", 1_900_000, sha), r.apk())
    }

    @Test fun theVersionCodeIsTheOneOfTheBuild() =
        assertEquals(listOf(100, 800, 1001, 10203, 990000), listOf("0.1.0", "0.8.0", "0.10.1", "1.2.3", "99.0.0").map(Release::versionCode))

    @Test fun anAnswerThatIsNotARelease() {
        for (bad in listOf("", "<html>Sign in</html>", "[]", "{", "{\"a\":".repeat(100_000))) refused("not valid JSON") { Release.parse(bad) }
        refused("no version") { Release.parse("""{"message": "Not Found"}""") }
        for (tag in listOf("0.8.0", "v0.8", "v0.8.0-rc1", "v0.8.100", "v99999.0.0", "nightly", "v0.8.0/../x")) refused("no version") { Release.parse(answer(tag = tag)) }
    }

    @Test fun aReleaseWithoutAllThatIsNeededForTheCheckIsRefused() {
        fun apk(json: String) = Release.parse(json).apk()
        for (digest in listOf(null, "", sha, "sha512:$sha", "sha256:${sha.dropLast(1)}", 5)) refused("no sha256") { apk(answer(digest = digest)) }
        for (size in listOf(null, 0, -1, Release.MAX_APK + 1, "big")) refused("wrong size") { apk(answer(size = size)) }
        refused("has no android-otel-device-agent-0.8.0.apk") { apk(answer(name = "other-0.8.0.apk")) }
        refused("has no android-otel-device-agent-0.8.0.apk") { apk("""{"tag_name": "v0.8.0"}""") }
        // It is still a release, for the mode `notify`.
        assertEquals("0.8.0", Release.parse(answer(digest = null)).version)
    }

    private val now = 100 * UpdatePlan.PAUSE_MS

    private fun step(mode: UpdateMode, version: String = "0.8.0", state: UpdateState = UpdateState(), waits: Boolean = false) =
        UpdatePlan.step(mode, 700, Release(version, JSONArray()), state, waits, now)

    @Test fun onlyANewerVersionLeadsToAStep() {
        for (version in listOf("0.7.0", "0.6.9")) UpdateMode.entries.forEach { assertEquals(UpdateStep.NOTHING, step(it, version)) }
        assertEquals(UpdateStep.NOTHING, step(UpdateMode.OFF))
        assertEquals(UpdateStep.NOTIFY, step(UpdateMode.NOTIFY))
        assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL))
    }

    @Test fun oneNotificationForOneVersion() {
        val shown = UpdateState(newest = "0.8.0", notified = true)
        assertEquals(UpdateStep.NOTHING, step(UpdateMode.NOTIFY, state = shown))
        // The mode is another one now.
        assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, state = shown))
    }

    @Test fun whileAndroidWaitsItIsAskedAgainWithoutADownload() {
        // Also after the last try: this one is not a new one.
        for (tries in 1..4) {
            val state = UpdateState(newest = "0.8.0", tries = tries, triedMs = now, session = 7)
            assertEquals(UpdateStep.ASK_AGAIN, step(UpdateMode.INSTALL, state = state, waits = true))
            assertEquals(UpdateStep.NOTHING, step(UpdateMode.OFF, state = state, waits = true))
            assertEquals(UpdateStep.NOTIFY, step(UpdateMode.NOTIFY, state = state, waits = true))
        }
        assertEquals(UpdateStep.NOTHING, step(UpdateMode.INSTALL, "0.7.0", waits = true))
    }

    @Test fun afterThreeDownloadsAPauseBeforeEachNewOne() {
        fun after(tries: Int, ms: Long) = step(UpdateMode.INSTALL, state = UpdateState(newest = "0.8.0", tries = tries, triedMs = now - ms))
        for (tries in 0..2) assertEquals(UpdateStep.INSTALL, after(tries, 0))
        for (tries in 3..5) {
            for (ms in listOf(0, UpdatePlan.PAUSE_MS - 1)) assertEquals(UpdateStep.NOTHING, after(tries, ms))
            assertEquals(UpdateStep.INSTALL, after(tries, UpdatePlan.PAUSE_MS))
            // The clock was wrong at the last try. Else the pause could last for years.
            assertEquals(UpdateStep.INSTALL, after(tries, -1))
        }
    }

    @Test fun onlyASessionOfThisProcessIsUsedAgain() {
        val state = UpdateState(newest = "0.8.0", session = 7)
        assertTrue(state.waits(7))
        // After a reboot, or when the app was started again.
        assertFalse(state.waits(0))
        assertFalse(state.waits(8))
        assertFalse(UpdateState().waits(0))
    }

    @Test fun aDownloadForWhichAndroidAsksDoesNotCount() {
        val state = UpdateState(newest = "0.8.0", tries = 3, triedMs = now, session = 7)
        assertEquals(UpdateStep.NOTHING, step(UpdateMode.INSTALL, state = state))
        // A reboot each day: each time a new download, and Android asks again.
        assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, state = state.asked()))
        assertEquals(7, state.asked().session)
    }

    @Test fun aNoOfTheUserHoldsForThisVersion() {
        val state = UpdateState(newest = "0.8.0", tries = 1, refused = true)
        assertEquals(UpdateStep.NOTHING, step(UpdateMode.INSTALL, state = state))
        assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, "0.9.0", state.found("0.9.0", now)))
    }

    @Test fun onlyTheUserSaysNo() {
        val no = "INSTALL_FAILED_ABORTED: User rejected permissions"
        assertTrue(UpdatePlan.saidNo(true, no, allowed = true))
        // Closed the hint that the app may not install anything.
        assertFalse(UpdatePlan.saidNo(true, no, allowed = false))
        assertFalse(UpdatePlan.saidNo(false, no, allowed = true))
        for (why in listOf(null, "", "INSTALL_FAILED_ABORTED: Session was abandoned", "INSTALL_FAILED_VERIFICATION_FAILURE")) {
            assertFalse(UpdatePlan.saidNo(true, why, allowed = true))
        }
    }

    private val noQuestion = "INSTALL_FAILED_ABORTED: Permission denied"

    /** What the app does with an answer of Android that is not good, on the system `build 1`. */
    private fun UpdateState.answered(why: String, aborted: Boolean = true, allowed: Boolean = true) =
        ended(UpdatePlan.end(aborted, why, allowed, mustAsk(36)), why, "build 1")

    /** A silent install of 0.8.0 that this phone refused, after [tries] downloads. */
    private fun refusedSilent(tries: Int = 1) =
        UpdateState(newest = "0.8.0", tries = tries, triedMs = now, session = 7).answered(noQuestion)

    /** Then the session that must ask the user, and its question. */
    private fun question() = refusedSilent().copy(session = 8).asked()

    @Test fun onlyThePhoneRefusesAnInstallWithoutAQuestion() {
        assertEquals(UpdateEnd.ASK_USER, UpdatePlan.end(true, noQuestion, allowed = true, mustAsk = false))
        assertEquals(UpdateEnd.OPEN_PAGE, UpdatePlan.end(true, noQuestion, allowed = true, mustAsk = true))
        for (mustAsk in listOf(false, true)) {
            assertEquals(UpdateEnd.SAID_NO, UpdatePlan.end(true, "INSTALL_FAILED_ABORTED: User rejected permissions", allowed = true, mustAsk))
            // All else is as it was before: also on other phones.
            assertEquals(UpdateEnd.FAILED, UpdatePlan.end(true, "INSTALL_FAILED_ABORTED: User rejected permissions", allowed = false, mustAsk))
            assertEquals(UpdateEnd.FAILED, UpdatePlan.end(false, noQuestion, allowed = true, mustAsk))
            for (why in listOf(null, "", "INSTALL_FAILED_ABORTED: Session was abandoned", "INSTALL_FAILED_UPDATE_INCOMPATIBLE: other key")) {
                for (aborted in listOf(false, true)) assertEquals(UpdateEnd.FAILED, UpdatePlan.end(aborted, why, allowed = true, mustAsk))
            }
        }
    }

    @Test fun anotherPhoneIsNeverAskedByTheApp() {
        val failed = UpdateState(newest = "0.8.0", tries = 1, triedMs = now, session = 7).answered("INSTALL_FAILED_VERIFICATION_FAILURE", aborted = false)
        assertEquals(UpdateState(newest = "0.8.0", tries = 1, triedMs = now, result = "not installed: INSTALL_FAILED_VERIFICATION_FAILURE"), failed)
        for (state in listOf(UpdateState(), failed, failed.asked(), failed.about("0.9.0"))) {
            for (sdk in 31..36) assertFalse(state.mustAsk(sdk))
            // There Android asks each time.
            for (sdk in 26..30) assertTrue(state.mustAsk(sdk))
        }
    }

    @Test fun afterARefusalTheUserIsAsked() {
        // Also after the last try: the pause must not hide the question.
        for (tries in 1..4) {
            val state = refusedSilent(tries)
            assertTrue(state.mustAsk(36))
            assertFalse(state.refused)
            assertEquals(0, state.session)
            assertTrue(state.result, state.result.startsWith("this phone does not install it without your OK ($noQuestion)"))
            // When the question did not come at once, for example because the app was ended, the next check brings it.
            assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, state = state))
            // When also this does not work, there are not more downloads than else.
            assertEquals(UpdateStep.NOTHING, step(UpdateMode.INSTALL, state = state.copy(tries = UpdatePlan.MAX_TRIES)))
        }
        // Also when Android had asked by itself, because "Install unknown apps" was not allowed.
        assertTrue(UpdateState(newest = "0.8.0", session = 7).asked().answered(noQuestion).mustAsk(36))
    }

    @Test fun whenTheQuestionIsRefusedTooThereIsOneNotificationForTheReleasePage() {
        for (before in listOf(question(), refusedSilent().copy(session = 8), question().copy(notified = true))) {
            val state = before.answered(noQuestion)
            assertEquals(0, state.session)
            assertFalse(state.refused)
            assertTrue(state.result, state.result.startsWith("not installed: this phone refuses it, also with a question to you ($noQuestion)"))
            // Not shown yet, for example because notifications are not allowed. It must come also when the mode was `notify` before.
            assertEquals(UpdateStep.NOTIFY, step(UpdateMode.INSTALL, state = state))
            val shown = state.copy(notified = true)
            for (mode in UpdateMode.entries) assertEquals(UpdateStep.NOTHING, step(mode, state = shown))
            // The user pressed the button, which takes the notification away, and the phone refused it once more.
            assertEquals(UpdateStep.NOTIFY, step(UpdateMode.INSTALL, state = shown.copy(session = 9).asked().answered(noQuestion)))
        }
    }

    @Test fun aQuestionThatFailsForAnotherReasonDoesNotComeBackAtEachCheck() {
        val state = question().answered("INSTALL_FAILED_INTERNAL_ERROR", aborted = false)
        assertFalse(state.refused || state.blocked)
        assertEquals(UpdateStep.NOTHING, step(UpdateMode.INSTALL, state = state))
        assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, state = state.copy(triedMs = now - UpdatePlan.PAUSE_MS)))
        // Other phones: as it was.
        val other = UpdateState(newest = "0.8.0", tries = 1, triedMs = now, session = 7).asked().answered("INSTALL_FAILED_INTERNAL_ERROR", aborted = false)
        assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, state = other))
    }

    @Test fun theUserCanSayNoToTheQuestion() {
        val state = question().answered("INSTALL_FAILED_ABORTED: User rejected permissions")
        assertTrue(state.refused)
        assertFalse(state.blocked)
        assertEquals(UpdateStep.NOTHING, step(UpdateMode.INSTALL, state = state))
        assertTrue(state.mustAsk(36))
    }

    @Test fun theNextVersionGoesStraightToTheQuestion() {
        for (old in listOf(refusedSilent(), question(), question().answered(noQuestion).copy(notified = true))) {
            val next = old.found("0.9.0", 9)
            assertEquals(UpdateState(checkedMs = 9, newest = "0.9.0", noSilent = "build 1"), next)
            assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, "0.9.0", next))
            assertTrue(next.mustAsk(36))
        }
    }

    @Test fun anotherBuildOfTheSystemIsTriedWithoutAQuestion() {
        for (state in listOf(refusedSilent(), question().answered(noQuestion).copy(notified = true))) {
            assertEquals(state, state.on("build 1"))
            val new = state.on("build 2")
            assertFalse(new.mustAsk(36))
            assertEquals(UpdateStep.INSTALL, step(UpdateMode.INSTALL, state = new))
        }
        // A no of the user is not about the system.
        assertTrue(question().answered("INSTALL_FAILED_ABORTED: User rejected permissions").on("build 2").refused)
        assertEquals(UpdateState(newest = "0.8.0"), UpdateState(newest = "0.8.0").on("build 2"))
    }

    /** A context that keeps the settings of the app in [saved]. */
    private fun context(saved: MutableMap<String, Any?>): Context = object : ContextWrapper(null) {
        private fun <T> proxy(type: Class<T>, answer: (String, List<Any?>, Any) -> Any?): T = type.cast(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { self, method, args -> answer(method.name, args.orEmpty().toList(), self) },
        )!!

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = proxy(SharedPreferences::class.java) { read, args, _ ->
            if (read == "edit") proxy(SharedPreferences.Editor::class.java) { write, new, editor ->
                if (write == "commit") true else editor.also { saved[new[0] as String] = new[1] }
            } else saved.getOrDefault(args[0] as String, args[1])
        }
    }

    @Test fun theStateIsSaved() {
        val saved = mutableMapOf<String, Any?>()
        val all = UpdateState(5, "no network", "0.8.0", true, 3, 4, true, 7, "not installed", blocked = true, noSilent = "build 1")
        Updater.save(context(saved), all)
        assertEquals(all, Updater.state(context(saved), "build 1"))
        assertEquals(all.copy(blocked = false, noSilent = ""), Updater.state(context(saved), "build 2"))
    }

    @Test fun theStateOfAnOlderVersionOfTheAppIsRead() {
        val saved = mutableMapOf<String, Any?>(
            "update_checked" to 5L, "update_check_error" to "", "update_newest" to "0.8.0", "update_notified" to false, "update_tries" to 3,
            "update_tried" to now, "update_refused" to false, "update_session" to 0, "update_result" to "not installed: $noQuestion",
        )
        val state = Updater.state(context(saved), "build 1")
        assertEquals(UpdateState(5, newest = "0.8.0", tries = 3, triedMs = now, result = "not installed: $noQuestion"), state)
        // It does not know the reason, so the next version is tried without a question first.
        assertFalse(state.about("0.9.0").mustAsk(36))
        assertEquals(UpdateState(), Updater.state(context(mutableMapOf()), "build 1"))
    }

    @Test fun aNewVersionStartsAgain() {
        val old = UpdateState(5, "no network", "0.8.0", notified = true, tries = 3, triedMs = 4, refused = true, session = 7, result = "not installed")
        assertEquals(old.copy(checkedMs = 9, checkError = ""), old.found("0.8.0", 9))
        assertEquals(UpdateState(checkedMs = 9, newest = "0.9.0"), old.found("0.9.0", 9))
        // The user installs a release that is not the one of the last check.
        assertEquals(UpdateState(5, "no network", "0.9.0"), old.about("0.9.0"))
        assertEquals(old, old.about("0.8.0"))
    }

    @Test fun theDownloadMustBeThisAppInTheVersionOfTheRelease() {
        fun check(name: String?, code: Int?, version: String = "0.8.0") =
            UpdatePlan.checkApk(Release(version, JSONArray()), 700, "the.app", name, code)
        check("the.app", 800)
        refused("not an APK") { check(null, null) }
        refused("another app") { check("other.app", 800) }
        for (code in listOf(700, 801)) refused("version code") { check("the.app", code) }
        refused("not newer") { check("the.app", 700, "0.7.0") }
    }

    @Test fun textForTheScreen() {
        fun text(c: SelfUpdateConfig, s: UpdateState) = UpdatePlan.text(c, "0.7.0", s) { if (it == 0L) "never" else "T$it" }
        assertEquals("This version: 0.7.0\nSelf-update: off\nLast check: never", text(SelfUpdateConfig(), UpdateState()))
        assertEquals(
            "This version: 0.7.0\nSelf-update: install (every 3600 s, not on a metered network)\n" +
                "Last check: T5 (error: no network)\nNewest version: 0.8.0\nUpdate to 0.8.0: not installed",
            text(SelfUpdateConfig(UpdateMode.INSTALL, 3600), UpdateState(5, "no network", "0.8.0", result = "not installed")),
        )
        assertTrue(text(SelfUpdateConfig(UpdateMode.NOTIFY, metered = true), UpdateState()).contains("notify (every 86400 s, on any network)"))
    }
}
