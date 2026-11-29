package dev.trashpanda.ytmp.host

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.trashpanda.ytmp.Log
import dev.trashpanda.ytmp.YtmpApp

/**
 * Learning radios overnight (*Settings → Radio → Learn radios*, docs/features/music/history-and-recommendations.md#learning-from-youtube-music):
 * without it, the crawl only runs while the app is awake. Android runs this job while the phone
 * charges on Wi-Fi and nobody uses it, and lets it run up to 10 minutes; for that long the app
 * stays awake and the crawl ([RadioCrawl], woken with [RadioCrawl.nudge]) goes on at its own pace.
 *
 * A run ends as soon as there's nothing to do ([LocalHost.crawlBusy]: every radio learned, held,
 * or paused after YouTube said no), and after runs with nothing to do the next one comes later
 * ([periodAfter]): the phone isn't kept busy on the charger for nothing.
 */
class CrawlJob : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private var params: JobParameters? = null
    private var worked = false

    /** Every [CHECK_MS]: still something to do, or done for now. */
    private val check = object : Runnable {
        override fun run() {
            val params = params ?: return
            if ((application as YtmpApp).host.crawlBusy()) {
                worked = true
                handler.postDelayed(this, CHECK_MS)
            } else {
                finish(params, if (worked) "done for now" else "nothing to do")
            }
        }
    }

    /** Before Android's 10 minutes are over: finished, the next run comes with the period. */
    private val budget = Runnable { params?.let { finish(it, "its time is up") } }

    override fun onStartJob(params: JobParameters): Boolean {
        Log.i(TAG, "Learning radios in the background for a while")
        this.params = params
        worked = false
        (application as YtmpApp).host.crawlAwake()
        // The crawl needs a moment after the nudge to see what's left.
        handler.postDelayed(check, CHECK_MS)
        handler.postDelayed(budget, RUN_MS)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        // Unplugged, off Wi-Fi or in use: the next run comes when it charges on Wi-Fi again.
        stopTimers()
        return false
    }

    /** Android 17 asks about every network change while it runs; the crawl doesn't mind which. */
    override fun onNetworkChanged(params: JobParameters) = Unit

    private fun finish(params: JobParameters, why: String) {
        stopTimers()
        jobFinished(params, false)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val before = prefs.getInt(EMPTY_RUNS, 0)
        val empty = if (worked) 0 else before + 1
        prefs.edit().putInt(EMPTY_RUNS, empty).apply()
        val period = periodAfter(empty)
        Log.i(TAG, "Learning radios in the background: $why, next in ${period / 60_000} min")
        if (period != periodAfter(before)) reschedule(this, period)
    }

    private fun stopTimers() {
        handler.removeCallbacks(check)
        handler.removeCallbacks(budget)
        params = null
    }

    companion object {
        private const val TAG = "CrawlJob"
        private const val JOB_ID = 4_711
        private const val PREFS = "ytmp.crawl"
        private const val EMPTY_RUNS = "emptyRuns"
        const val PERIOD_MS = 15 * 60_000L
        /** After runs with nothing to do, at most this long between runs. */
        const val MAX_PERIOD_MS = 4 * 60 * 60_000L
        private const val RUN_MS = 9 * 60_000L
        private const val CHECK_MS = 30_000L

        /** Between runs after [emptyRuns] runs in a row with nothing to do: 15 min, 30 min, 1 h, … at most 4 h. */
        fun periodAfter(emptyRuns: Int): Long = (PERIOD_MS shl emptyRuns.coerceIn(0, 5)).coerceAtMost(MAX_PERIOD_MS)

        /** Runs while charging on Wi-Fi from now on ([on]), also after a restart of the phone, or not. */
        fun schedule(context: Context, on: Boolean) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            if (!on) {
                jobs.cancel(JOB_ID)
                return
            }
            val pending = jobs.getPendingJob(JOB_ID)
            if (pending != null && pending.isRequireDeviceIdle) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // Switched on (again): every 15 minutes to begin with. Planned by an older version
            // (which also ran with the phone in use): planned anew, as often as it was.
            if (pending == null) prefs.edit().putInt(EMPTY_RUNS, 0).apply()
            reschedule(context, periodAfter(prefs.getInt(EMPTY_RUNS, 0)))
        }

        private fun reschedule(context: Context, period: Long) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, CrawlJob::class.java))
                .setRequiresCharging(true)
                // Not while you use the phone on the charger: it learns when you don't.
                .setRequiresDeviceIdle(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPeriodic(period)
                .setPersisted(true)
                .build()
            runCatching { jobs.schedule(job) }.onFailure { Log.w(TAG, "Couldn't plan learning radios overnight", it) }
        }
    }
}
