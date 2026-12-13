package com.hewei.hukori.screentools.worker

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.job.JobWorkItem
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Finite business deadline deliveries. No goAsync timeout, scan timer or recurring job. */
class HukoriToolDeadlineService : JobService() {
    private lateinit var diagnostics: HukoriWorkerDiagnostics
    private lateinit var worker: ThreadPoolExecutor
    private class Work(val stopped: AtomicBoolean = AtomicBoolean()) { lateinit var task: Runnable }
    private val jobs = ConcurrentHashMap<JobParameters, Work>()
    override fun onCreate() {
        super.onCreate()
        diagnostics = HukoriWorkerDiagnostics(applicationContext)
        worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, ArrayBlockingQueue(4), { task ->
            Thread(task, "hukori-screen-deadlines").apply {
                isDaemon = true
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> diagnostics.record(error) }
            }
        }).apply { allowCoreThreadTimeOut(true) }
    }
    override fun onStartJob(params: JobParameters): Boolean {
        val work = Work()
        work.task = Runnable {
            try {
                HukoriToolRepository(applicationContext).use { repository ->
                    val reminders = HukoriToolReminders(applicationContext, repository)
                    val gallery = HukoriToolGallery(applicationContext, repository)
                    while (!work.stopped.get()) {
                        // Drain actual JobWorkItems. null stops the job; this is not state polling.
                        val item = params.dequeueWork() ?: break
                        try {
                            val event = item.intent
                            when (event.action) {
                                HukoriToolReminders.ACTION_FIRE -> reminders.fire(requireNotNull(event.getStringExtra("pinId")), event.getLongExtra("triggerAt", -1))
                                HukoriToolGallery.ACTION_EXPIRE -> gallery.expire(requireNotNull(event.getStringExtra("exportId")), event.getLongExtra("deleteAt", -1))
                                Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_USER_UNLOCKED, Intent.ACTION_TIME_CHANGED -> {
                                    try { reminders.restore() } finally { gallery.restore() }
                                }
                                else -> error("未知工具截止事件")
                            }
                        } catch (error: Throwable) { diagnostics.record(error) }
                        // Once submitted/unknown effects are not replayed by this implementation.
                        if (!work.stopped.get()) params.completeWork(item)
                    }
                }
            } catch (error: Throwable) { diagnostics.record(error) }
            finally { jobs.remove(params, work) }
            // Do NOT jobFinished(): dequeueWork(null) owns completion and preserves concurrently
            // enqueued items (AOSP JobParameters API26 contract).
        }
        if (jobs.putIfAbsent(params, work) != null) return true
        return try { worker.execute(work.task); true }
        catch (error: Throwable) { jobs.remove(params, work); diagnostics.record(error); false }
    }
    override fun onStopJob(params: JobParameters): Boolean {
        jobs[params]?.let { work ->
            work.stopped.set(true)
            if (worker.remove(work.task)) jobs.remove(params, work)
        }
        // The OS may redeliver uncompleted deadlines. Pin deadlines are claimed before posting;
        // gallery deletion revalidates a durable ownership receipt and is idempotent.
        return true
    }
    override fun onDestroy() {
        jobs.forEach { (params, work) -> work.stopped.set(true); if (worker.remove(work.task)) jobs.remove(params, work) }
        worker.shutdown() // Running I/O retains this owner and closes its DB only after return.
        super.onDestroy()
    }
    companion object {
        // Project-owned fixed id, distinct from generic background and verification jobs.
        private const val JOB_ID = 0x48535444
        fun enqueue(context: Context, event: Intent) {
            val service = ComponentName(context, HukoriToolDeadlineService::class.java)
            val job = JobInfo.Builder(JOB_ID, service).setOverrideDeadline(0).build()
            check(requireNotNull(context.getSystemService(JobScheduler::class.java)).enqueue(job, JobWorkItem(event)) == JobScheduler.RESULT_SUCCESS) { "系统未接受工具截止事件" }
        }
    }
}
