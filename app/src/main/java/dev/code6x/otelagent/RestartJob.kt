package dev.code6x.otelagent

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/** What the restart job does. No Android classes here, so that unit tests can check it. */
object RestartCheck {
    /** [refused] is called when Android does not allow [start] (Android 12+, from the background). */
    fun run(
        wanted: Boolean,
        running: Boolean,
        cancelJob: () -> Unit,
        start: () -> Unit,
        refused: (IllegalStateException) -> Unit,
    ) {
        when {
            !wanted -> cancelJob()
            running -> Unit
            else -> try {
                start()
            } catch (e: IllegalStateException) {
                refused(e)
            }
        }
    }
}

/**
 * Starts the service again when Android stopped it: a periodic job, from Start until Stop by the
 * user. It reads and sends nothing by itself.
 */
class RestartJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        RestartCheck.run(
            wanted = AgentService.wanted(this),
            running = AgentService.instance != null,
            cancelJob = { cancel(this) },
            start = {
                AgentService.start(this)
                Log.w(AgentService.TAG, "restart job: the service did not run, started it")
            },
            refused = { e ->
                Log.e(AgentService.TAG, "restart job: the service does not run, and Android refused to start it", e)
                saveRefused()
            },
        )
        return false // The work is done.
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    /** For the screen. commit(), not apply(): the process may end right after the job. */
    @SuppressLint("ApplySharedPref")
    private fun saveRefused() {
        getSharedPreferences(AgentService.PREFS, MODE_PRIVATE).edit().putLong(REFUSED, System.currentTimeMillis()).commit()
    }

    companion object {
        private const val JOB_ID = 1
        private const val PERIOD_MS = 15 * 60 * 1000L // The shortest period Android allows.
        private const val REFUSED = "restart_refused"

        fun schedule(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            // To schedule it again would start its period again.
            if (jobs.getPendingJob(JOB_ID) != null) return
            jobs.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, RestartJob::class.java))
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true) // Kept after a reboot.
                    .build(),
            )
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)

        /** When Android last refused a start by the job (wall clock); 0 when the service ran after that. */
        fun refusedMs(context: Context): Long =
            context.getSharedPreferences(AgentService.PREFS, MODE_PRIVATE).getLong(REFUSED, 0)

        fun clearRefused(context: Context) =
            context.getSharedPreferences(AgentService.PREFS, MODE_PRIVATE).edit().remove(REFUSED).apply()
    }
}
