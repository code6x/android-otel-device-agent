package dev.code6x.otelagent

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.util.Log
import dev.code6x.otelagent.collect.BatteryCollector
import dev.code6x.otelagent.config.SelfUpdateConfig
import dev.code6x.otelagent.config.UpdateMode

/**
 * Looks for a new version of this app: a periodic job, from Start until Stop by the user, when `self_update.mode`
 * is not `off`. The service does not wait for it and does not need it.
 */
class UpdateJob : JobService() {
    private var source: UpdateSource? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val s = UpdateSource().also { source = it }
        Thread({
            try {
                Updater(applicationContext, s).job()
            } catch (e: Throwable) {
                // Also an OutOfMemoryError: it would end the process, and the service with it.
                Log.e(AgentService.TAG, "update job failed", e)
            } finally {
                jobFinished(params, false)
            }
        }, "agent-update").start()
        return true
    }

    /** For example the network is gone. */
    override fun onStopJob(params: JobParameters): Boolean {
        source?.stop()
        return false // An update can wait for the next time.
    }

    companion object {
        private const val JOB_ID = 2
        private const val CONFIG = "config"

        /** Makes the job match the config. It must not fail: the service calls it. */
        fun configChanged(context: Context, config: SelfUpdateConfig) {
            try {
                val jobs = context.getSystemService(JobScheduler::class.java)
                if (config.mode == UpdateMode.OFF || !AgentService.wanted(context)) {
                    // When there is no job, an update that waits came from the button: then it stays.
                    if (jobs.getPendingJob(JOB_ID) != null) cancel(context)
                    return
                }
                val battery = BatteryCollector.isPresent(context)
                // With no battery the text differs, so that a job of an older version, which waits for the battery, is replaced.
                val key = if (battery) "$config" else "$config, no battery"
                // To schedule it again starts its period again, so only when something has changed.
                if (jobs.getPendingJob(JOB_ID)?.extras?.getString(CONFIG) == key) return
                val answer = jobs.schedule(
                    JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
                        .setPeriodic(config.intervalSeconds * 1000L)
                        .setPersisted(true) // Kept after a reboot.
                        .setRequiredNetworkType(if (config.metered) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
                        .setRequiresBatteryNotLow(battery) // Without a battery Android says that it is low, for ever.
                        .setRequiresStorageNotLow(true) // The last space is for the data that waits.
                        .setExtras(PersistableBundle().apply { putString(CONFIG, key) })
                        .build(),
                )
                if (answer == JobScheduler.RESULT_SUCCESS) Log.i(AgentService.TAG, "update job scheduled: $key")
                else Log.e(AgentService.TAG, "update job not scheduled: Android refused it")
            } catch (e: RuntimeException) {
                Log.e(AgentService.TAG, "update job not scheduled", e)
            }
        }

        /** Also ends an update that runs or waits for the user. */
        fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
            Updater.end(context)
        }
    }
}
