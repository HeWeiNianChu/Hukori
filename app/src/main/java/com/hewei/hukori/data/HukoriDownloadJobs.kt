package com.hewei.hukori.data

import android.app.PendingIntent
import android.app.job.*
import android.content.*
import android.net.*
import android.os.*
import com.hewei.hukori.ipc.IHukoriNetworkCallback
import com.hewei.hukori.model.*
import com.hewei.hukori.network.HukoriDownloadRecord
import java.util.UUID

/** Persisted jobs and availability PendingIntents are event sources, not periodic probes. */
internal object HukoriDownloadJobs {
    const val READY = "com.hewei.hukori.NETWORK_BACKEND_READY"
    const val AVAILABLE = "com.hewei.hukori.NETWORK_AVAILABLE"
    const val CONTROL = "com.hewei.hukori.DOWNLOAD_CONTROL"
    private const val RECOVER_ID = 0x48550000
    private val lock = Any()
    fun id(context: Context, task: String): Int = synchronized(lock) {
        val preferences = context.getSharedPreferences("hukori-network-jobs", 0)
        val saved = preferences.getInt(task, 0)
        if (saved != 0) return@synchronized saved
        val used=preferences.all.filterKeys { it!="next" }.values.filterIsInstance<Int>().toHashSet()
        val first=RECOVER_ID+1; val last=RECOVER_ID+65535
        val hint=preferences.getInt("next",first).takeIf { it in first..last } ?: first
        val next=(hint..last).firstOrNull { it !in used } ?: (first until hint).firstOrNull { it !in used }
            ?: error("下载任务作业标识已达到上限")
        check(preferences.edit().putInt(task,next).putInt("next",if(next==last)first else next+1).commit())
        next
    }
    fun schedule(context: Context, row: HukoriDownloadRecord, userInitiated: Boolean): Boolean {
        val jobs = context.getSystemService(JobScheduler::class.java)
        if(userInitiated && row.spec.automaticRecovery) { invalidateWatch(context); watch(context,true) }
        val id = id(context, row.snapshot.id)
        val existing = jobs.getPendingJob(id)
        if (existing != null) {
            if (existing.extras.getString("task") != row.snapshot.id ||
                existing.service != ComponentName(context, HukoriNetworkJobService::class.java)) return false
            // An existing JobInfo does not prove it is queued after a process disconnect.
            // Never replace active/restricted/unknown work or renew an old UIDT exemption.
            if (userInitiated || !HukoriDownloadRecoveryPolicy.interrupted(row) || Build.VERSION.SDK_INT < 36) return true
            val reasons = runCatching { jobs.getPendingJobReasons(id) }.getOrNull()
            if (!HukoriDownloadRecoveryPolicy.mayReplace(row, reasons)) return true
        }
        val builder = JobInfo.Builder(id, ComponentName(context, HukoriNetworkJobService::class.java))
            .setPersisted(true).setExtras(PersistableBundle().apply { putString("task", row.snapshot.id) })
        if (Build.VERSION.SDK_INT >= 28) {
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            // Job constraints are checked under the app UID, not the SystemUI UID.
            if (row.spec.request.network.identity == HukoriNetworkIdentity.APPLICATION) when (row.spec.request.network.route) {
                HukoriNetworkRoute.VPN -> request.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                HukoriNetworkRoute.DIRECT -> request.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                else -> Unit
            }
            builder.setRequiredNetwork(request.build())
        } else builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        if (Build.VERSION.SDK_INT >= 34 && userInitiated && jobs.canRunUserInitiatedJobs()) builder.setUserInitiated(true)
        return jobs.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS
    }
    fun cancel(context: Context, task: String) {
        val id = context.getSharedPreferences("hukori-network-jobs", 0).getInt(task, 0)
        if (id != 0) context.getSystemService(JobScheduler::class.java).cancel(id)
    }
    fun forget(context: Context, task: String) {
        val preferences=context.getSharedPreferences("hukori-network-jobs",0)
        val id=preferences.getInt(task,0)
        if(id==0)return
        // No app-wide cancellation: only this terminal task's job and notification.
        context.getSystemService(JobScheduler::class.java).cancel(id)
        context.getSystemService(android.app.NotificationManager::class.java).cancel(id)
        synchronized(lock) { check(preferences.edit().remove(task).commit()) }
    }
    fun recover(context: Context) {
        val jobs = context.getSystemService(JobScheduler::class.java)
        // Replace/coalesce this one-shot recovery job for each real event. Merely finding a
        // running old recovery job would lose an event between its scan and jobFinished.
        check(jobs.schedule(JobInfo.Builder(RECOVER_ID, ComponentName(context, HukoriNetworkJobService::class.java))
            .setExtras(PersistableBundle().apply { putBoolean("recover", true) }).build())==JobScheduler.RESULT_SUCCESS)
    }
    /** The PendingIntent registration outlives this process; do not re-register on every
     * short-lived coordinator and turn its initial onAvailable into a recovery loop. */
    fun watch(context: Context, needed: Boolean) {
        val preferences=context.getSharedPreferences("hukori-network-events",0)
        val held=preferences.getBoolean("registered",false)
        if(held==needed)return
        val manager=context.getSystemService(ConnectivityManager::class.java)
        val intent=Intent(context,HukoriDownloadReceiver::class.java).setAction(AVAILABLE)
        val pending=PendingIntent.getBroadcast(context,RECOVER_ID,intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if(needed)manager.registerNetworkCallback(NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),pending)
        else manager.unregisterNetworkCallback(pending)
        // This method is called on the single process control lane, never under the job-ID lock.
        // Commit before letting an initial availability event create the next owner.
        check(preferences.edit().putBoolean("registered",needed).commit()) { "无法持久保存网络事件登记" }
    }
    fun hasRecoveryWatch(context: Context) = context.getSharedPreferences("hukori-network-events", 0).getBoolean("registered", false)

    fun invalidateWatch(context:Context) {
        check(context.getSharedPreferences("hukori-network-events",0).edit().putBoolean("registered",false).commit())
    }

}

class HukoriNetworkJobService : JobService() {
    private lateinit var owner: HukoriNetworkProcess.Owner
    private val running = HukoriNetworkJobOwners()
    private val main = Handler(Looper.getMainLooper())
    override fun onCreate() { super.onCreate(); owner = HukoriNetworkProcess.acquire(this) }
    override fun onStartJob(params: JobParameters): Boolean {
        val active=running.start(params.jobId)
        val finished: (Boolean)->Unit = { reschedule ->
            main.post { if (running.finish(params.jobId, active)) jobFinished(params, reschedule) }
            Unit
        }
        if (params.extras.getBoolean("recover", false)) owner.submit({ finished(false) }) { it.recover { finished(false) } }
        else {
            val task = params.extras.getString("task")
            if (task.isNullOrBlank()) { running.finish(params.jobId,active); return false }
            if (Build.VERSION.SDK_INT >= 34 && params.isUserInitiatedJob) {
                // UIDT notification is attached before asynchronous initialization/transfer.
                setNotification(params, params.jobId, HukoriDownloadNotifications.build(this,
                    HukoriDownloadTaskSnapshot(task, "文件下载", HukoriDownloadState.QUEUED), params.jobId), JOB_END_NOTIFICATION_POLICY_DETACH)
            }
            owner.submit({ finished(false) }) { it.startJob(task, active.token, finished) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        // JobServiceEngine dispatches lifecycle callbacks on main. A stop is another
        // Binder parcel, not the same JobParameters Java object received at start.
        val active=running.stop(params.jobId) ?: return false
        val stopped = Build.VERSION.SDK_INT >= 31 && params.stopReason == JobParameters.STOP_REASON_USER
        val task = params.extras.getString("task")
        if (!task.isNullOrBlank()) owner.submit { it.stopJob(task, active.token, stopped) }
        // Constraint/quota interruption follows the OS job contract. Backend-unavailable
        // completion uses jobFinished(false) and waits for an actual readiness event instead.
        return !stopped && !params.extras.getBoolean("recover", false)
    }
    override fun onDestroy() { running.clear(); owner.close(); super.onDestroy() }
}

class HukoriDownloadReceiver : BroadcastReceiver() {
    companion object {
        private val events=java.util.concurrent.ThreadPoolExecutor(1,1,30,java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(16),{ work -> Thread(work,"hukori-download-events").apply { isDaemon=true } })
            .apply { allowCoreThreadTimeOut(true) }
    }
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HukoriDownloadJobs.CONTROL) {
            if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_USER_UNLOCKED,
                    Intent.ACTION_MY_PACKAGE_REPLACED, HukoriDownloadJobs.READY, HukoriDownloadJobs.AVAILABLE)) {
                val action=intent.action
                val pending=goAsync()
                try { events.execute {
                    try {
                        if(action==Intent.ACTION_BOOT_COMPLETED || action==Intent.ACTION_MY_PACKAGE_REPLACED)HukoriDownloadJobs.invalidateWatch(context)
                        HukoriDownloadJobs.recover(context)
                    } catch(_:Exception) { /* A later explicit event/user operation can retry; never poll. */ }
                    finally { pending.finish() }
                } } catch(_:java.util.concurrent.RejectedExecutionException) { pending.finish() }
            }
            return
        }
        val task = intent.getStringExtra("task") ?: return
        val operation = runCatching { HukoriDownloadOperation.valueOf(intent.getStringExtra("operation").orEmpty()) }.getOrNull() ?: return
        if (operation !in setOf(HukoriDownloadOperation.PAUSE, HukoriDownloadOperation.RESUME, HukoriDownloadOperation.CANCEL)) return
        val pending = goAsync()
        val owner = HukoriNetworkProcess.acquire(context)
        val ended = java.util.concurrent.atomic.AtomicBoolean()
        fun finish() { if (ended.compareAndSet(false, true)) { owner.close(); pending.finish() } }
        owner.submit({ finish() }) { coordinator ->
            coordinator.perform(UUID.randomUUID().toString(), HukoriDownloadSpec(operation = operation, taskId = task),
                object : IHukoriNetworkCallback.Stub() {
                    override fun event(id: String, kind: String, payload: String, file: ParcelFileDescriptor?) { file?.close(); finish() }
                }, userInitiated = true)
        }
    }
}
