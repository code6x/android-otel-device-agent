package dev.code6x.otelagent

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Context.MODE_PRIVATE
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.code6x.otelagent.config.ConfigStore
import dev.code6x.otelagent.config.UpdateMode
import org.json.JSONArray
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Finds a new version of this app and installs it. Each failure ends in the log and in the [UpdateState], which the
 * screen shows. On the main thread only [answer] is allowed.
 */
class Updater(private val context: Context, private val source: UpdateSource = UpdateSource()) {
    private val installer = context.packageManager.packageInstaller

    /** What [UpdateJob] does. */
    fun job() {
        try {
            if (mode() == UpdateMode.OFF) return UpdateJob.cancel(context)
            alone {
                val release = check()
                val state = state(context)
                when (UpdatePlan.step(mode(), BuildConfig.VERSION_CODE, release, state, waits(state), System.currentTimeMillis())) {
                    UpdateStep.NOTHING -> Unit
                    UpdateStep.NOTIFY -> notifyNew(release)
                    UpdateStep.INSTALL -> install(release)
                    UpdateStep.ASK_AGAIN -> askAgain()
                }
            }
        } catch (_: UpdateException) {
            // The log and the screen have it.
        } catch (e: Exception) {
            failed(e, "check") { why -> copy(checkError = why) }
        }
    }

    /** The mode in use: after Stop it is `off`. */
    private fun mode(): UpdateMode =
        if (AgentService.wanted(context)) ConfigStore(context).load().config.selfUpdate.mode else UpdateMode.OFF

    /** Asks for the newest release, and remembers the answer. Throws only [UpdateException]. */
    fun check(): Release = alone {
        try {
            val release = source.newest()
            Log.i(TAG, "update check: the newest version is ${release.version}")
            val other = release.version != state(context).newest
            change(context) { it.found(release.version, System.currentTimeMillis()) }
            // The version that waits is not the newest any more, or it was withdrawn.
            if (other) clean(context)
            release
        } catch (e: Exception) {
            throw failed(e, "check") { why -> copy(checkedMs = System.currentTimeMillis(), checkError = why) }
        }
    }

    /** Downloads and checks the APK, and gives it to Android. The rest is in [answer]. Throws only [UpdateException]. */
    fun install(release: Release) = alone {
        change(context) { it.about(release.version) }
        val before = state(context)
        var silent = false
        try {
            // Counted before: also a crash on the way is a try.
            change(context) {
                it.copy(tries = it.tries + 1, triedMs = System.currentTimeMillis(), refused = false, session = 0, result = "the download runs")
            }
            clean(context)
            val apk = release.apk()
            val file = file(context).apply { parentFile?.mkdirs() }
            source.download(apk, file)
            checkApk(release, file)
            silent = commit(file)
            Log.i(TAG, "update to ${release.version}: Android has the APK")
        } catch (e: Exception) {
            throw failed(e, "to ${release.version}") { why ->
                val s = if (e is UpdateException && e.network) copy(tries = before.tries, triedMs = before.triedMs) else this
                s.copy(session = 0, result = "not installed: $why")
            }
        } finally {
            // Else [askUser] may need it. Then it stays until Android has ended the install.
            if (!silent) folder(context).deleteRecursively()
        }
    }

    /**
     * The phone refused to install the APK without a question, see [UpdateEnd.ASK_USER]. So the same file goes to Android
     * again, in a session that asks the user. If this does not work, the next check downloads it again, and asks.
     */
    fun askUser() = alone(ASK_WAIT_S) {
        val file = file(context)
        // Else another update has started, or all was ended.
        if (state(context).session == 0 && file.exists()) {
            try {
                commit(file)
                Log.i(TAG, "update: Android has the APK again, and must ask the user")
            } catch (e: Exception) {
                throw failed(e, "with a question") { why -> copy(session = 0, result = "not installed: $why") }
            } finally {
                folder(context).deleteRecursively()
            }
        }
    }

    /**
     * Android has the APK, but its question may be gone: the notification was removed, or never seen. So the same session
     * goes to Android once more. Android asks again, or installs it when it may do that by now.
     */
    private fun askAgain() {
        try {
            installer.openSession(state(context).session).use { it.commit(answers()) }
            Log.i(TAG, "update: Android has the APK already, asked again")
        } catch (e: Exception) {
            val known = failed(e, "again") { why -> copy(session = 0, result = "not installed: $why") }
            clean(context)
            throw known
        }
    }

    /** One at a time in the process: the job, and what the user does on the screen. Waits for another one only [waitS] seconds. */
    private fun <T> alone(waitS: Long = 0, work: () -> T): T {
        if (!LOCK.tryLock(waitS, TimeUnit.SECONDS)) throw UpdateException("another check or update runs now")
        try {
            return work()
        } finally {
            LOCK.unlock()
            if (ended && !LOCK.isHeldByCurrentThread) end(context)
        }
    }

    private fun failed(e: Exception, what: String, change: UpdateState.(String) -> UpdateState): UpdateException {
        val known = e as? UpdateException ?: UpdateException("${e.javaClass.simpleName}: ${e.message}")
        Log.w(TAG, "update $what failed: ${known.message}")
        change(context) { it.change("${known.message}") }
        return known
    }

    @Suppress("DEPRECATION") // Android 8 has only this version code.
    private fun checkApk(release: Release, file: File) {
        val info = context.packageManager.getPackageArchiveInfo(file.path, 0)
        UpdatePlan.checkApk(release, BuildConfig.VERSION_CODE, context.packageName, info?.packageName, info?.versionCode)
    }

    /** Gives the APK to Android. Returns true when Android may install it without a question to the user. */
    private fun commit(file: File): Boolean {
        val mustAsk = state(context).mustAsk(Build.VERSION.SDK_INT)
        val params = SessionParams(SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(file.length())
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(if (mustAsk) SessionParams.USER_ACTION_REQUIRED else SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("update.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                // Before the commit: this process may end right after it.
                change(context) { it.copy(session = id, result = "Android installs it") }
                if (source.stopped || ended) throw UpdateException(UpdateSource.STOPPED, network = true)
                session.commit(answers())
                committed = id
            }
        } catch (e: Exception) {
            abandon(installer, id)
            throw e
        }
        return !mustAsk
    }

    /** Where Android sends its answers: to [answer]. Mutable, as Android puts them into the intent. */
    private fun answers(): IntentSender = PendingIntent.getBroadcast(
        context, 0, Intent(context, UpdateReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
    ).intentSender

    /**
     * What Android says about the install: it asks for a tap, or it is done, or it did not work. Returns true when
     * [askUser] must come next, not on the main thread.
     */
    fun answer(intent: Intent): Boolean {
        val state = state(context)
        // Else it is about an old session, which [clean] ended.
        if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != state.session) return false
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val question = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return false
                Log.i(TAG, "update to ${state.newest}: Android asks the user")
                change(context) { it.asked() }
                notify(R.string.update_ready, R.string.update_ready_text, state.newest, question, autoCancel = false)
                // From the background an app may not open a screen.
                MainActivity.onTop?.startActivity(question)
            }
            PackageInstaller.STATUS_SUCCESS -> replaced(context)
            else -> {
                // The message is a text of Android, for example INSTALL_FAILED_UPDATE_INCOMPATIBLE and the reason.
                val why = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Log.w(TAG, "update to ${state.newest}: not installed: $why")
                val aborted = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, 0) == PackageInstaller.STATUS_FAILURE_ABORTED
                val end = UpdatePlan.end(aborted, why, context.packageManager.canRequestPackageInstalls(), state.mustAsk(Build.VERSION.SDK_INT))
                var same = false // Else another thread has started something new just now.
                change(context) {
                    same = it.session == state.session
                    if (same) it.ended(end, why, Build.FINGERPRINT) else it
                }
                if (!same) return false
                notifications(context).cancel(NOTIFICATION_ID)
                if (end == UpdateEnd.ASK_USER) return true
                folder(context).deleteRecursively()
                if (end == UpdateEnd.OPEN_PAGE) notifyNew(Release(state.newest, JSONArray()))
            }
        }
        return false
    }

    private fun waits(state: UpdateState) = state.waits(committed) && installer.getSessionInfo(state.session) != null

    private fun notifyNew(release: Release) {
        notify(
            R.string.update_new, R.string.update_new_text, release.version,
            Intent(Intent.ACTION_VIEW, Uri.parse(release.page)), autoCancel = true,
        )
        // Not when the user does not see it, so that it comes when notifications are allowed again.
        if (notifications(context).areNotificationsEnabled()) change(context) { it.copy(notified = true) }
    }

    private fun notify(title: Int, text: Int, version: String, tap: Intent, autoCancel: Boolean) {
        val nm = notifications(context)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.update_channel_name), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context, NOTIFICATION_ID, tap.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
        )
        nm.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                .setContentTitle(context.getString(title, version))
                .setContentText(context.getString(text))
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(open)
                .setAutoCancel(autoCancel)
                .setOnlyAlertOnce(true)
                .build(),
        )
    }

    companion object {
        private const val TAG = AgentService.TAG
        private const val CHANNEL = "update"
        private const val NOTIFICATION_ID = 2

        /** Much less than the time that Android gives a receiver in the background. */
        private const val ASK_WAIT_S = 10L

        /** See [alone]. */
        private val LOCK = ReentrantLock()

        /** The session that this process gave to Android; 0: none. See [UpdateState.waits]. */
        @Volatile private var committed = 0

        /** [end] was called, and is not done yet. */
        @Volatile private var ended = false

        /** A new version of the app runs now, from here or from somewhere else: nothing of the old one waits any more. */
        fun replaced(context: Context) {
            try {
                change(context) {
                    it.copy(
                        notified = false, tries = 0, refused = false, session = 0, blocked = false,
                        result = if (it.newest == BuildConfig.VERSION_NAME) "installed" else "",
                    )
                }
                clean(context)
            } catch (e: RuntimeException) {
                Log.e(TAG, "not cleaned after an update", e)
            }
        }

        /**
         * The user pressed Stop, or the mode is `off` now: nothing may wait any more. When a check or an update runs now,
         * [alone] does this after it.
         */
        fun end(context: Context) {
            ended = true
            if (!LOCK.tryLock()) return
            try {
                ended = false
                change(context) {
                    it.copy(notified = false, session = 0, result = if (it.session == 0) it.result else "not installed: it was stopped")
                }
                clean(context)
            } catch (e: RuntimeException) {
                Log.e(TAG, "the update that waits was not ended", e)
            } finally {
                LOCK.unlock()
            }
            if (ended) end(context) // Called again in the meantime, from another thread.
        }

        /** Ends what another update left behind: its file, its session at Android, and the notification for it. */
        private fun clean(context: Context) {
            folder(context).deleteRecursively()
            notifications(context).cancel(NOTIFICATION_ID)
            val installer = context.packageManager.packageInstaller
            installer.mySessions.forEach { abandon(installer, it.sessionId) }
        }

        private fun abandon(installer: PackageInstaller, id: Int) = try {
            installer.abandonSession(id)
        } catch (_: RuntimeException) {
            // It has ended already.
        }

        private fun folder(context: Context) = File(context.cacheDir, "update")
        private fun file(context: Context) = File(folder(context), "update.apk")
        private fun notifications(context: Context) = context.getSystemService(NotificationManager::class.java)

        /** [build]: of the system. */
        fun state(context: Context, build: String = Build.FINGERPRINT): UpdateState {
            val p = context.getSharedPreferences(AgentService.PREFS, MODE_PRIVATE)
            fun text(key: String) = p.getString("update_$key", null).orEmpty()
            return UpdateState(
                checkedMs = p.getLong("update_checked", 0), checkError = text("check_error"), newest = text("newest"),
                notified = p.getBoolean("update_notified", false), tries = p.getInt("update_tries", 0),
                triedMs = p.getLong("update_tried", 0), refused = p.getBoolean("update_refused", false),
                session = p.getInt("update_session", 0), result = text("result"),
                blocked = p.getBoolean("update_blocked", false), noSilent = text("no_silent"),
            ).on(build)
        }

        @Synchronized
        private fun change(context: Context, change: (UpdateState) -> UpdateState) = save(context, change(state(context)))

        /** commit(), not apply(): Android ends the process at the install. */
        @SuppressLint("ApplySharedPref")
        internal fun save(context: Context, s: UpdateState) {
            context.getSharedPreferences(AgentService.PREFS, MODE_PRIVATE).edit()
                .putLong("update_checked", s.checkedMs).putString("update_check_error", s.checkError).putString("update_newest", s.newest)
                .putBoolean("update_notified", s.notified).putInt("update_tries", s.tries)
                .putLong("update_tried", s.triedMs).putBoolean("update_refused", s.refused)
                .putInt("update_session", s.session).putString("update_result", s.result)
                .putBoolean("update_blocked", s.blocked).putString("update_no_silent", s.noSilent)
                .commit()
        }
    }
}

/** Gets the answers of Android about an install. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val updater = Updater(context.applicationContext)
            if (!updater.answer(intent)) return
            val pending = goAsync() // Keeps the process until the end of the thread.
            Thread({
                try {
                    updater.askUser()
                } catch (e: Throwable) {
                    // As in UpdateJob. The next check asks.
                    Log.w(AgentService.TAG, "update: the user was not asked now: ${e.message}")
                } finally {
                    pending.finish()
                }
            }, "agent-update").start()
        } catch (e: RuntimeException) {
            Log.e(AgentService.TAG, "update: the answer of Android was not used", e)
        }
    }
}
