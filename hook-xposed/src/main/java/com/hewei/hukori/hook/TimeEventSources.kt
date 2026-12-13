package com.hewei.hukori.hook

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.util.AtomicFile
import android.system.Os
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import java.io.File
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** Android bindings only. Scheduling, ownership and fault paths are shared with host tests. */
internal class TimeEventSources(
    context: Context, gate: GenerationGate,
    private val snapshot: () -> Pair<Int, TriggerRouter.Plan>,
    emit: (TriggerEvent, () -> Boolean) -> Boolean, problem: (String?) -> Unit,
) : AutoCloseable {
    private val controller = TimeSchedulerController(
        { AndroidTimeSession(context, problem) }, AtomicTimePlanStore(), gate,
        System::currentTimeMillis, ZoneId::systemDefault,
        { userId, occurrence, zone, stillOwned ->
            val late = (occurrence.actualAt - occurrence.scheduledAt).coerceAtLeast(0)
            emit(TriggerEvent(provider = occurrence.owner.configuration.provider, userId = userId,
                timestamp = occurrence.actualAt, values = buildJsonObject {
                    put("ruleId", occurrence.owner.ruleId); put("triggerId", occurrence.owner.triggerId)
                    put("scheduleKey", occurrence.owner.configuration.fingerprint)
                    put("scheduledAt", occurrence.scheduledAt); put("actualAt", occurrence.actualAt); put("latenessMs", late)
                    put("occurrenceIndex", occurrence.index); put("occurrenceCount", occurrence.count)
                    put("windowDate", occurrence.date.toString()); put("zoneId", zone.id)
                    put("engineReceivedAt", System.currentTimeMillis())
                }), stillOwned)
        }, problem,
    )
    fun update(clockChanged: Boolean = false) {
        val (active, plan) = snapshot()
        val owners = plan.byKey.values.flatten().filter { it.trigger.spec.provider in TimeTriggers.ids }.map {
            TimeOwner(it.rule.id, it.trigger.id, TimeTriggers.parse(it.trigger.spec))
        }
        controller.replace(active, owners, clockChanged, plan.revision)
    }
    fun invalidateUser(minimumRevision: Long) = controller.invalidate(minimumRevision)
    fun isIdle() = controller.isIdle()
    fun diagnostics(): Map<String, Long> = mapOf(
        "时间事件已交付" to controller.delivered.get(), "跳过已排时刻" to controller.skipped.get(),
        "最近时间迟到毫秒" to controller.lastLatenessMs.get(), "最大时间迟到毫秒" to controller.maxLatenessMs.get(),
        "时间任务拒绝" to controller.rejected.get(), "时间来源错误" to controller.failures.get(),
        "待处理时间任务" to controller.pending().toLong(), "时间来源工作实例" to controller.resources().toLong(),
    )
    override fun close() = controller.close()
}

private class AtomicTimePlanStore : TimePlanStore {
    private fun file(user: Int): AtomicFile {
        require(user >= 0)
        return AtomicFile(File("/data/system/hukori/time/$user/plans.json"))
    }
    override fun load(user: Int): TimeScheduleState {
        val file = file(user)
        return try {
            file.openRead().use { input ->
                // Check the opened stream, including AtomicFile's restored backup, before allocation.
                require(input.channel.size() <= 16 * 1024 * 1024) { "时间计划状态过大" }
                Wire.json.decodeFromString<TimeScheduleState>(input.readBytes().toString(Charsets.UTF_8))
            }
        } catch (e: java.io.FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw e
            TimeScheduleState()
        }
    }
    override fun save(user: Int, state: TimeScheduleState) {
        val bytes = Wire.json.encodeToString(TimeScheduleState.serializer(), state).toByteArray()
        require(bytes.size <= 16 * 1024 * 1024) { "时间计划状态过大" }
        val file = file(user)
        check(file.baseFile.parentFile!!.let { it.isDirectory || it.mkdirs() })
        val out = file.startWrite()
        try {
            out.write(bytes)
            // AtomicFile logs some fsync/rename failures instead of throwing. Propagate a failed
            // sync and verify that its written inode became the committed base before delivering.
            out.fd.sync()
            val written = Os.fstat(out.fd)
            file.finishWrite(out)
            val committed = Os.stat(file.baseFile.path)
            check(written.st_dev == committed.st_dev && written.st_ino == committed.st_ino) { "时间计划提交未完成" }
        } catch (t: Throwable) { runCatching { file.failWrite(out) }; throw t }
    }
}

private class AndroidTimeSession(private val context: Context, problem: (String?) -> Unit) : TimeSchedulerSession {
    private val thread = HandlerThread("hukori-time-scheduler").apply {
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
            // Record locally; never delegate a module worker failure to system RuntimeInit.
            runCatching { problem("时间线程异常退出：${error.message ?: error.javaClass.simpleName}".take(512)) }
        }
        start()
    }
    private val handler = Handler(thread.looper)
    private lateinit var alarms: AlarmManager
    private lateinit var power: PowerManager
    private lateinit var contracts: TimeAlarmContracts.Prepared
    override val alive get() = thread.isAlive
    override fun post(task: () -> Unit) = handler.post { task() }
    override fun prepare() {
        TimeAlarmContracts.validate(Process.myUid(), context.applicationInfo.uid, context.hukoriOpPackageName)
        val prepared = TimeAlarmContracts.prepare(javaClass.classLoader!!, AlarmManager::class.java.classLoader, context.javaClass)
        alarms = requireNotNull(context.getSystemService(AlarmManager::class.java)) { "系统闹钟服务不可用" }
        power = requireNotNull(context.getSystemService(PowerManager::class.java)) { "系统唤醒服务不可用" }
        prepared.checkPermission(alarms)
        contracts = prepared
    }
    override fun alarm(at: Long, callback: () -> Unit): TimeRegistration {
        val listener = AlarmManager.OnAlarmListener { callback() }
        return object : TimeRegistration {
            override fun register() = alarms.setExact(AlarmManager.RTC_WAKEUP, at, "Hukori time", listener, handler)
            override fun close() = alarms.cancel(listener)
        }
    }
    override fun clockChanges(callback: () -> Unit): TimeRegistration {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action in TimeAlarmContracts.actions) callback()
            }
        }
        return object : TimeRegistration {
            private var registered = false
            override fun register() {
                val filter = IntentFilter().apply { TimeAlarmContracts.actions.forEach(::addAction) }
                // Retain ownership even if a registration call fails after entering the system.
                registered = true
                contracts.registerClock(context, receiver, filter, handler)
            }
            override fun close() {
                if (registered) {
                    try { contracts.unregisterClock(context, receiver) }
                    catch (e: IllegalArgumentException) {
                        // Android's documented "not registered" result also resolves a failed init.
                        if (e.message?.contains("Receiver not registered") != true) throw e
                    }
                    registered = false
                }
            }
        }
    }
    override fun wakeLease(): AutoCloseable {
        val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hukori:time-delivery").apply { setReferenceCounted(false) }
        try { wake.acquire(10_000) } catch (t: Throwable) { runCatching { if (wake.isHeld) wake.release() }; throw t }
        val released = AtomicBoolean()
        return AutoCloseable { if (released.compareAndSet(false, true) && wake.isHeld) wake.release() }
    }
    override fun close() { thread.quitSafely() }
    override fun awaitClosed(timeoutMs: Long): Boolean {
        check(Thread.currentThread() !== thread) { "时间线程不能等待自身退出" }
        thread.join(timeoutMs)
        return !thread.isAlive
    }
}
