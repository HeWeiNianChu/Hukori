package com.hewei.hukori.hook

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import com.hewei.hukori.model.*
import com.hewei.hukori.model.ScreenTriggers as S
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/** Boot-lifetime state stays alive when rules are disabled and users are switched. */
internal class ScreenEventSources(private val context: Context, private val loader: ClassLoader, private val user: () -> Int, private val interests: () -> TriggerRouter.Plan,
    private val panel: SystemPanelObserver, freshBoot: Boolean,
    private val emit: (TriggerEvent, Long) -> Unit, private val problem: (String, String?) -> Unit,
    private val refreshUnlock: () -> Unit = {},
    private val callbackGate: com.hewei.hukori.ipc.GenerationGate = com.hewei.hukori.ipc.GenerationGate()) : AutoCloseable {
    private val timeline = ScreenTimeline()
    private val lock = Any()
    private val sequence = AtomicLong()
    private val session = java.util.UUID.randomUUID().toString()
    private val bootId = File("/proc/sys/kernel/random/boot_id").readText().trim()
    private val freshKernelBoot = freshBoot && runCatching {
        val previous = File("/data/system/hukori/device/boot-events/last-boot")
        !previous.exists() || previous.readText().trim() != bootId
    }.getOrDefault(false)
    private var unlocks: UnlockBroadcastSource? = null
    private val timer = ScreenDeadlineAlarm(context) { problem(S.DURATION, "亮屏计时调度失败：${it.javaClass.simpleName}") }
    private var timerGeneration = 0L
    @Volatile private var closed = false
    private var panelError: String? = null
    private var configured = TriggerRouter.Plan(0, emptyMap(), emptySet(), emptyMap(), emptySet())
    private val orientations = HashMap<Int, Int>()
    private data class Stamp(val user: Int, val revision: Long, val nanos: Long)
    private fun stamp(sourceUser: Int = user()) = Stamp(sourceUser, interests().revision, System.nanoTime())
    private fun publish(id: String, stamp: Stamp, values: Map<String, JsonElement>) {
        if (closed || stamp.user != user() || id !in interests().providers) return
        emit(TriggerEvent(id = "$session:${sequence.incrementAndGet()}", provider = id, userId = stamp.user,
            capturedNanos = stamp.nanos, values = values), stamp.revision)
    }
    fun start() {
        try {
            panel.observe = { mode, _ -> synchronized(lock) {
                val elapsed = SystemClock.elapsedRealtime()
                if (!closed) {
                    if (mode != null) panelError = null
                    val (changed, hits) = timeline.panel(mode?.let(ScreenObservations::illuminated), elapsed)
                    dispatch(hits)
                    if (changed != null) publish(S.STATE, stamp(), mapOf("enabled" to JsonPrimitive(changed), "displayId" to JsonPrimitive(0)))
                    schedule(elapsed); availability()
                }
            } }
            panel.failure = { text -> synchronized(lock) {
                if (!closed) { panelError = text; timeline.gap(SystemClock.elapsedRealtime()); schedule(SystemClock.elapsedRealtime()); availability() }
            } }
            panel.start()
            synchronized(lock) { panelError = null }
        } catch (failure: Throwable) {
            // Direction, headset and unlock do not depend on the physical panel source.
            synchronized(lock) {
                panelError = "物理屏幕来源不可用：${failure.message ?: failure.javaClass.simpleName}"
                timeline.gap(SystemClock.elapsedRealtime()); schedule(SystemClock.elapsedRealtime())
                problem(S.STATE, panelError); problem(S.DURATION, panelError)
            }
        }
    }
    fun bootReady() = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        // A system_server restart also executes phase 1000; it is not a new kernel boot.
        if (freshKernelBoot) timeline.bootReady(now) else timeline.gap(now)
        schedule(now)
    }
    fun readTime(mode: String): Long = synchronized(lock) {
        check(!closed) { "屏幕事件来源已退出" }
        try { timeline.readMillis(mode, SystemClock.elapsedRealtime()) / 1000 }
        catch (failure: IllegalStateException) { throw com.hewei.hukori.runtime.CapabilityUnavailable(failure.message ?: "亮屏时间不可用") }
        catch (failure: IllegalArgumentException) { throw com.hewei.hukori.runtime.CapabilityUnavailable(failure.message ?: "亮屏起点不可用") }
    }
    fun matchesTime(seconds: Long): Boolean = synchronized(lock) {
        check(!closed) { "屏幕事件来源已退出" }
        try { timeline.matchesContinuous(seconds, SystemClock.elapsedRealtime()) }
        catch (failure: IllegalStateException) { throw com.hewei.hukori.runtime.CapabilityUnavailable(failure.message ?: "亮屏时间不可用") }
        catch (failure: IllegalArgumentException) { throw com.hewei.hukori.runtime.CapabilityUnavailable(failure.message ?: "亮屏起点不可用") }
    }
    private fun unlockSource() = unlocks ?: UnlockBroadcastSource(context, bootId, freshKernelBoot, user,
        interests, emit, problem, refreshUnlock, callbackGate).also { unlocks = it }
    fun restoreEarlyUnlock(plan: TriggerRouter.Plan, beforeApps: () -> Boolean) {
        if (plan.byKey[S.UNLOCK].orEmpty().isNotEmpty()) unlockSource().update(plan, early = true, beforeApps = beforeApps)
    }
    fun update() {
        val plan = interests()
        val authenticationCounts = plan.byKey[Providers.AUTHENTICATION].orEmpty().any { it.trigger.spec.authentication.failureThreshold != null }
        if (S.UNLOCK in plan.providers || authenticationCounts || unlocks != null) unlockSource().update(plan)
        val selectedUser = user()
        // Serialize rule identities off the display callback lock; only install the small prepared list under it.
        val subscriptions = plan.byKey[S.DURATION].orEmpty().map { row ->
            ScreenTimeline.Subscription(row.rule.id, row.trigger.id, S.text(row.trigger.spec, "mode", "CONTINUOUS"),
                requireNotNull(S.durationMillis(row.trigger.spec)), "$selectedUser:${Wire.json.encodeToString(row.rule)}")
        }
        synchronized(lock) {
            if (plan.revision != interests().revision || selectedUser != user()) return
            configured = plan
            val now = SystemClock.elapsedRealtime()
            timeline.configure(subscriptions, now); schedule(now); availability()
        }
    }
    private fun availability() {
        if (S.STATE in configured.providers) problem(S.STATE, panelError ?: if (timeline.snapshot().on == null) "主物理屏幕状态未知" else null)
        if (S.DURATION in configured.providers) {
            val modes = configured.byKey[S.DURATION].orEmpty().map { S.text(it.trigger.spec, "mode", "CONTINUOUS") }
            val missing = buildList {
                panelError?.let(::add)
                if ("CONTINUOUS" in modes && !timeline.continuousAvailable()) add("本次连续亮屏起点未知，等待下一次亮屏")
                if ("BOOT_TOTAL" in modes && !timeline.totalAvailable()) add("本次开机亮屏历史不完整；尚未取得可验证的完整历史")
            }
            problem(S.DURATION, missing.takeIf { it.isNotEmpty() }?.joinToString("；"))
        }
    }
    private fun dispatch(hits: List<ScreenTimeline.Hit>) {
        val current = Stamp(user(), configured.revision, System.nanoTime())
        hits.groupBy { Triple(it.subscription.ruleId, it.subscription.mode, it.subscription.threshold) }.values.forEach { group ->
            val hit = group.first()
            publish(S.DURATION, current, mapOf(
                "ruleId" to JsonPrimitive(hit.subscription.ruleId), "eligibleTriggerIds" to JsonArray(group.map { JsonPrimitive(it.subscription.triggerId) }),
                "mode" to JsonPrimitive(hit.subscription.mode), "thresholdMillis" to JsonPrimitive(hit.subscription.threshold),
                "durationMillis" to JsonPrimitive(hit.elapsed), "reachedElapsedMillis" to JsonPrimitive(hit.at), "displayId" to JsonPrimitive(0)))
        }
    }
    private fun schedule(now: Long) {
        val generation = ++timerGeneration
        if (closed) return
        val due = timeline.deadline(now)
        timer.replace(due) { synchronized(lock) {
            if (!closed && generation == timerGeneration) {
                val elapsed = SystemClock.elapsedRealtime()
                dispatch(timeline.due(elapsed)); schedule(elapsed)
            }
        } }
    }
    fun observationGap() = synchronized(lock) {
        timeline.gap(SystemClock.elapsedRealtime()); schedule(SystemClock.elapsedRealtime()); unlocks?.gap(); availability()
    }
    fun idle() = unlocks?.idle() != false
    fun save(): Bundle = synchronized(lock) { val state = timeline.snapshot(); Bundle().apply {
        putString("bootId", bootId); putLong("total", state.total); putBoolean("ready", state.ready)
        putInt("on", when (state.on) { true -> 1; false -> 0; null -> -1 })
    } }
    fun restore(bundle: Bundle?) {
        synchronized(lock) {
            if (bundle?.getString("bootId") == bootId) {
                timeline.restore(ScreenTimeline.Snapshot(when (bundle.getInt("on", -1)) { 1 -> true; 0 -> false; else -> null },
                    null, bundle.getLong("total"), null, false, bundle.getBoolean("ready")), SystemClock.elapsedRealtime())
            }
            // Hook admission is still paused during restoration. No snapshot can bridge that gap.
            timeline.gap(SystemClock.elapsedRealtime())
        }
    }
    fun userChanged() {
        unlocks?.userChanged()
        synchronized(lock) {
            timeline.configure(emptyList(), SystemClock.elapsedRealtime()); orientations.clear(); schedule(SystemClock.elapsedRealtime())
        }
    }
    private fun type(name: String) = Class.forName(name, false, loader)
    private fun field(cls: Class<*>, name: String): Field = cls.getDeclaredField(name).apply { isAccessible = true }
    fun install(id: String, handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        when (id) {
            S.ORIENTATION -> orientation(handles, add)
            S.HEADSET -> headset(handles, add)
            S.STATE, S.DURATION -> {
                if (panelError != null) start() // Retry only on an actual subscription/configuration event.
                check(panelError == null) { requireNotNull(panelError) }
            }
            S.UNLOCK -> Unit // Dedicated receiver is managed by update(), independently of panel/send hooks.
            else -> error("未知屏幕来源")
        }
    }
    private data class RotationCapture(val stamp: Stamp, val displayId: Int, val next: Int)
    private fun orientation(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        synchronized(lock) { orientations.clear() }
        val name = "com.android.server.wm.DisplayRotation"
        val cls = type("$name\$OrientationListener")
        // The public getter moved from policy to wm along with this listener's
        // superclass. Bind the inherited contract before installing its event Hook.
        val proposed = cls.getMethod("getProposedRotation").apply {
            check(returnType == Int::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(modifiers)) { "方向初值方法签名不符" }
            isAccessible = true
        }
        val owner = field(cls, "this\$0"); val content = field(type(name), "mDisplayContent")
        val display = field(type("com.android.server.wm.DisplayContent"), "mDisplayId")
        val method = SystemSourceMethods(loader).service(com.hewei.hukori.discovery.SystemMethodQuery("orientation.proposed/1", cls.name,
            "onProposedRotationChanged", "void", listOf(listOf("int"))))
        handles += add(method, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val id = display.getInt(content.get(owner.get(receiver)))
                val next = args[0] as Int
                return if (id == 0 && next in 0..3) RotationCapture(stamp(), id, next) else null
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || state !is RotationCapture) return
                synchronized(lock) {
                    if (state.stamp.user != user()) return
                    val old = orientations.put(state.displayId, state.next)
                    ScreenObservations.orientation(old, state.next)?.let { (before, next) -> publish(S.ORIENTATION, state.stamp,
                        mapOf("oldOrientation" to JsonPrimitive(before), "orientation" to JsonPrimitive(next), "displayId" to JsonPrimitive(state.displayId))) }
                }
            }
        })
        val service = type("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window")
        val wm = type("com.android.server.wm.WindowManagerService")
        val root = field(wm, "mRoot").get(service)
        val lock = requireNotNull(field(wm, "mGlobalLock").get(service))
        val current = synchronized(lock) {
            val dc = type("com.android.server.wm.RootWindowContainer").getDeclaredMethod("getDisplayContent", Int::class.javaPrimitiveType!!)
                .apply { isAccessible = true }.invoke(root, 0)
            val rotation = field(type("com.android.server.wm.DisplayContent"), "mDisplayRotation").get(dc)
            val listener = field(type(name), "mOrientationListener").get(rotation)
            proposed.invoke(listener) as Int
        }
        synchronized(this.lock) { if (current in 0..3) orientations.putIfAbsent(0, current) }
    }
    private data class HeadsetCapture(val stamp: Stamp, val old: ScreenObservations.Headset?, val key: String, val test: Boolean)
    private fun headset(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val cls = type("com.android.server.audio.AudioDeviceInventory")
        val method = SystemSourceMethods(loader).serviceVariant("headset.connection/2", SystemSourceContracts.headsets)
        val legacy = method.parameterTypes.first() == Boolean::class.javaPrimitiveType
        val devices = field(cls, "mConnectedDevices")
        // The original boolean/int layout also exists with mDevicesLock. Only the
        // older ArrayMap implementation synchronizes on the device table itself.
        val deviceLock = try { SystemSourceMethods.field(cls, "mDevicesLock", "java.lang.Object") }
            catch (_: NoSuchFieldException) {
                check(legacy && devices.type.name == "android.util.ArrayMap") { "有线耳机设备表的锁契约尚未匹配" }
                devices
            }
        val info = type("${cls.name}\$DeviceInfo")
        val deviceType = field(info, "mDeviceType"); val address = field(info, "mDeviceAddress"); val name = field(info, "mDeviceName")
        val makeKey = info.getDeclaredMethod("makeDeviceListKey", Int::class.javaPrimitiveType!!, String::class.java).apply { isAccessible = true }
        val attributes = if (legacy) null else method.parameterTypes.first()
        val getType = attributes?.getMethod("getInternalType")
        val getAddress = attributes?.getMethod("getAddress")
        fun read(receiver: Any?, key: String): ScreenObservations.Headset? = synchronized(requireNotNull(deviceLock.get(receiver))) {
            val item = (devices.get(receiver) as Map<*, *>)[key] ?: return@synchronized null
            ScreenObservations.Headset(deviceType.getInt(item), (address.get(item) as? String).orEmpty().take(256), (name.get(item) as? String).orEmpty().take(256))
        }
        handles += add(method, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val type = if (legacy) args[1] as Int else getType!!.invoke(args[0]) as Int
                if (ScreenObservations.headsetKind(type) == null || !legacy && args[2] == true) return null
                val address = if (legacy) args[2] as String else getAddress!!.invoke(args[0]) as String
                val key = makeKey.invoke(null, type, address) as String
                return HeadsetCapture(stamp(), read(receiver, key), key, false)
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (state !is HeadsetCapture || error != null) return
                ScreenObservations.headset(state.old, read(receiver, state.key), state.test, false)?.let { (device, connected) ->
                    publish(S.HEADSET, state.stamp, mapOf("enabled" to JsonPrimitive(connected), "kind" to JsonPrimitive(ScreenObservations.headsetKind(device.type)),
                        "deviceType" to JsonPrimitive(device.type), "address" to JsonPrimitive(device.address), "name" to JsonPrimitive(device.name)))
                }
            }
        })
    }
    override fun close() {
        synchronized(lock) { closed = true; timerGeneration++; panel.observe = null; panel.failure = null }
        SourceResources.closeAll(timer, AutoCloseable { unlocks?.close() })
    }
}
