package com.hewei.hukori.hook

import android.content.ClipData
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.text.SpannableString
import android.text.SpannedString
import com.hewei.hukori.model.DeviceTriggers as D
import com.hewei.hukori.model.SystemControls
import com.hewei.hukori.runtime.OccurrenceQueue
import kotlinx.serialization.json.*
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Passive committed-state observations, with each private source validated independently. */
internal class DeviceEventSources(private val loader: ClassLoader,
    private val user: () -> Int, private val revision: () -> Long,
    private val emit: (String, Int, Map<String, JsonElement>, Boolean, Long, Long) -> Unit,
    private val problem: (String, String?) -> Unit, private val waitStates: WaitStateBus? = null,
    private val history: SystemClipboardHistoryService? = null) : AutoCloseable {
    private val methods = SystemSourceMethods(loader)
    companion object {
        fun dependencies(id: String): Set<String> = when (id) {
            in D.battery -> setOf(D.BATTERY_LEVEL)
            else -> setOf(id)
        }
    }
    @Volatile private var selected = emptySet<String>()
    private class Worker(report: (Throwable) -> Unit) {
        val clipboard = ClipboardTriggerDispatch(report)
        val queue = OccurrenceQueue<() -> Unit>(256) { it() }
        val budget = SnapshotBudget(4_194_304)
        var closing = false
    }
    @Volatile private var worker: Worker? = null
    private val scope = SourceEventScope(user, revision)
    private val received = AtomicLong(); private val stale = AtomicLong(); private val overflow = AtomicLong(); private val failed = AtomicLong()
    fun diagnostics() = mapOf("设备采集已接收" to received.get(), "过期设备采集" to stale.get(), "设备采集队列溢出" to overflow.get(), "设备采集失败" to failed.get())
    fun configure(providers: Set<String>) {
        worker?.takeIf { it.closing }?.let { check(it.queue.awaitClosed(1) && it.clipboard.awaitClosed(1)) { "设备采集线程尚未退出" }; worker = null }
        val next = providers.intersect(D.ids)
        if (selected != next) { scope.select(next); selected = next }
        if (((next - D.BOOT).isNotEmpty() || history?.capturing() == true) && worker == null) worker = Worker { error ->
            failed.incrementAndGet(); problem(D.CLIPBOARD, "剪贴板事件派发失败：${error.javaClass.simpleName}")
        }
        if ((next - D.BOOT).isEmpty() && history?.capturing() != true) closeQueue()
    }
    private fun stamp(sourceUser: Int = user()) = scope.capture().copy(user = sourceUser)
    private fun submit(stamp: SourceEventScope.Stamp, characters: Int = 0, action: () -> List<DeviceObservations.Event>) {
        val work = worker ?: return
        if (!work.budget.reserve(characters)) {
            overflow.incrementAndGet(); problem(D.CLIPBOARD, "剪贴板采集缓存已满；有事件未送达"); return
        }
        if (work.queue.offer {
            try {
                if (!scope.owns(stamp)) stale.incrementAndGet()
                else try { action().forEach { event ->
                    if (event.provider in selected && scope.owns(stamp, event.provider)) emit(event.provider, stamp.user, event.values, event.truncated, stamp.nanos, stamp.revision)
                } } catch (e: Throwable) { failed.incrementAndGet(); problem("system.device", "设备采集失败：${e.javaClass.simpleName}") }
            } finally { work.budget.release(characters) }
        }) received.incrementAndGet()
        else { work.budget.release(characters); overflow.incrementAndGet(); selected.forEach { problem(it, "设备采集队列已满；有事件未送达") } }
    }
    private fun type(name: String) = Class.forName(name, false, loader)
    private fun field(cls: Class<*>, name: String): Field = cls.getDeclaredField(name).apply { isAccessible = true }
    private fun method(cls: String, name: String, vararg args: Class<*>): Method = type(cls).getDeclaredMethod(name, *args).apply { isAccessible = true }
    private fun service(name: String): Any = requireNotNull(type("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name)) { "系统服务不可用：$name" }
    fun install(id: String, handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        when (id) {
            D.BATTERY_LEVEL -> battery(handles, add)
            D.USB -> usb(handles, add)
            D.CLIPBOARD -> clipboard(handles, add)
            D.IME -> ime(handles, add)
            D.BOOT -> Unit // The existing phase-1000 bootstrap owns the one-shot occurrence.
            else -> error("未知设备来源：$id")
        }
    }
    private fun battery(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val cls = type("com.android.server.BatteryService")
        val lock = field(cls, "mLock"); val health = field(cls, "mHealthInfo"); val plug = field(cls, "mPlugType")
        val info = health.type
        check(info.name in setOf("android.hardware.health.HealthInfo", "android.hardware.health.V1_0.HealthInfo")) { "电池数据类型尚未适配：${info.name}" }
        val level = SystemSourceMethods.field(info, "batteryLevel", "int")
        // Both HAL contracts use tenths of a degree Celsius; the HIDL field predates
        // the AIDL name. Select the actual data layout, independently of Android SDK.
        val temperature = SystemSourceMethods.field(info,
            if (info.name == "android.hardware.health.V1_0.HealthInfo") "batteryTemperature" else "batteryTemperatureTenthsCelsius", "int")
        val present = SystemSourceMethods.field(info, "batteryPresent", "boolean")
        val status = SystemSourceMethods.field(info, "batteryStatus", "int")
        val instance = field(type("com.android.server.BatteryService\$BinderService"), "this\$0").get(service("battery"))
        fun snapshot(receiver: Any?): DeviceObservations.Battery {
            val value = requireNotNull(health.get(receiver)) { "电池数据尚未就绪" }
            val available = present.getBoolean(value)
            return DeviceObservations.Battery(level.getInt(value).takeIf { available && it in 0..100 }, temperature.getInt(value).takeIf { available }, plug.getInt(receiver), status.getInt(value), available)
        }
        fun observed(value: DeviceObservations.Battery, selectedUser: Int) {
            val key = WaitStateBus.key(selectedUser.toLong(), "battery")
            if (waitStates?.has(key) == true) {
                val sample = com.hewei.hukori.runtime.StateConditionRuntime.Battery(value.level, 100, value.status, value.present)
                waitStates.publish(key, com.hewei.hukori.runtime.ObservedCondition { node, input -> sample.matches(SystemControls.resolve(node, input)) })
            }
        }
        var previous: DeviceObservations.Battery? = null
        var armed = false // Accessed under the BatteryService lock, including initialization.
        handles += add(methods.service(SystemSourceContracts.battery), object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any = stamp()
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || state !is SourceEventScope.Stamp) return
                synchronized(requireNotNull(lock.get(receiver))) {
                    if (!armed) return
                    val next = snapshot(receiver); val old = previous; previous = next
                    observed(next, state.user)
                    submit(state) { DeviceObservations.battery(old, next) }
                }
            }
        })
        synchronized(requireNotNull(lock.get(instance))) { previous = snapshot(instance); observed(requireNotNull(previous), user()); armed = true }
    }
    private data class UsbCapture(val stamp: SourceEventScope.Stamp, val connected: Boolean?)
    private data class HostCapture(val stamp: SourceEventScope.Stamp, val name: String, val device: Map<String, JsonElement>?)
    private fun usb(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val usbService = type("com.android.server.usb.UsbService")
        val instance = service("usb")
        val gadget = field(usbService, "mDeviceManager").get(instance)
        val host = field(usbService, "mHostManager").get(instance)
        require(gadget != null || host != null) { "设备未提供 USB 服务" }
        if (gadget != null) {
            val cls = type("com.android.server.usb.UsbDeviceManager\$UsbHandler")
            val broadcast = field(cls, "mBroadcastedIntent")
            fun connected(receiver: Any?) = (broadcast.get(receiver) as? Intent)?.takeIf { it.hasExtra("connected") }?.getBooleanExtra("connected", false)
            handles += add(methods.service(com.hewei.hukori.discovery.SystemMethodQuery("usb.device/1", cls.name, "updateUsbStateBroadcastIfNeeded", "void", listOf(listOf("long")))), object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any = UsbCapture(stamp(), connected(receiver))
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                    if (error != null || state !is UsbCapture) return
                    val old = state.connected ?: return; val next = connected(receiver) ?: return
                    if (old != next) submit(state.stamp) { listOfNotNull(DeviceObservations.transition(D.USB, old, next, mapOf("kind" to JsonPrimitive("DEVICE")))) }
                }
            })
        }
        if (host != null) {
            val cls = type("com.android.server.usb.UsbHostManager")
            val devices = field(cls, "mDevices"); val lock = field(cls, "mLock")
            fun device(receiver: Any?, name: String): Map<String, JsonElement>? = synchronized(requireNotNull(lock.get(receiver))) {
                val value = (devices.get(receiver) as Map<*, *>)[name] as? UsbDevice ?: return@synchronized null
                var truncated = false
                fun text(value: String?): JsonElement { if ((value?.length ?: 0) > 256) truncated = true; return value?.let { JsonPrimitive(it.take(256)) } ?: JsonNull }
                val values = mapOf("kind" to JsonPrimitive("HOST"), "deviceName" to text(value.deviceName), "productName" to text(value.productName),
                    "manufacturerName" to text(value.manufacturerName), "vendorId" to JsonPrimitive(value.vendorId), "productId" to JsonPrimitive(value.productId))
                values + ("metadataTruncated" to JsonPrimitive(truncated))
            }
            fun observer(attached: Boolean) = object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any = (args[0] as String).let { HostCapture(stamp(), it, device(receiver, it)) }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                    if (error != null || state !is HostCapture) return
                    val next = device(receiver, state.name)
                    // usbDeviceAdded can return true even when parsing failed; table membership is authoritative.
                    submit(state.stamp) { listOfNotNull(DeviceObservations.usbHost(state.device, next, attached)) }
                }
            }
            handles += add(methods.service(com.hewei.hukori.discovery.SystemMethodQuery("usb.host.add/1", cls.name, "usbDeviceAdded", "boolean", listOf(listOf("java.lang.String", "int", "int", "byte[]")))), observer(true))
            handles += add(methods.service(com.hewei.hukori.discovery.SystemMethodQuery("usb.host.remove/1", cls.name, "usbDeviceRemoved", "void", listOf(listOf("java.lang.String")))), observer(false))
        }
    }
    private fun clip(data: ClipData?): DeviceObservations.Clip? {
        if (data == null) return null
        check(data.itemCount <= 256) { "剪贴板项目过多，无法完整比较" }
        var characters = 0
        fun text(value: CharSequence?): String? {
            if (value == null) return null
            check(value is String || value is SpannedString || value is SpannableString) { "不支持的剪贴板文本类型" }
            characters += value.length
            check(characters <= com.hewei.hukori.model.GlobalClipboardLimits.CAPTURE_BYTES / 2) { "剪贴板内容过大，无法完整比较" }
            return value.toString()
        }
        val description = data.description
        check(description.mimeTypeCount <= 64) { "剪贴板格式过多" }
        val mime = (0 until description.mimeTypeCount).map { requireNotNull(text(description.getMimeType(it))) }.distinct().sorted()
        val items = (0 until data.itemCount).map { index ->
            val item = data.getItemAt(index)
            DeviceObservations.ClipItem(text(item.text), text(item.htmlText), text(item.uri?.toString()), text(item.intent?.let { ClipboardHistoryCapture.boundedIntent(it, minOf(8192, com.hewei.hukori.model.GlobalClipboardLimits.CAPTURE_BYTES / 2 - characters)) }))
        }
        return DeviceObservations.Clip(mime, items)
    }
    private data class ClipCapture(val stamp: SourceEventScope.Stamp, val old: DeviceObservations.Clip?, val trigger: Boolean)
    private data class ClipOrigin(val service: Any?, val binder: Any?, val uid: Int, val packageName: String?, val previous: ClipOrigin?)
    private fun clipboard(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val name = "com.android.server.clipboard.ClipboardService"
        fun exists(contract: com.hewei.hukori.discovery.SystemMethodDescriptor) =
            type(name).declaredMethods.any { it.name == contract.name && it.parameterTypes.map(SystemSourceMethods::typeName) == contract.parameters && it.returnType == Void.TYPE }
        val variants = when {
            SystemSourceContracts.clipboards.any(::exists) -> SystemSourceContracts.clipboards
            exists(SystemSourceContracts.legacyClipboard) -> listOf(SystemSourceContracts.legacyClipboard)
            else -> listOf(SystemSourceContracts.oldClipboard)
        }
        val target = methods.serviceVariant("clipboard.commit/2", variants)
        val cls = target.parameterTypes[0]
        val primary = SystemSourceMethods.field(cls, "primaryClip", ClipData::class.java.name)
        val userId = SystemSourceMethods.field(cls, "userId", "int")
        val source = try { SystemSourceMethods.field(cls, "mPrimaryClipPackage", "java.lang.String") } catch (_: NoSuchFieldException) { null }
        val origins = ThreadLocal<ClipOrigin>()
        if (source == null) {
            check(variants == listOf(SystemSourceContracts.oldClipboard)) { "剪贴板来源包字段缺失，提交布局尚未核对" }
            val entry = methods.service(com.hewei.hukori.discovery.SystemMethodQuery("clipboard.origin/1", "$name\$ClipboardImpl", "setPrimaryClip", "void",
                listOf(listOf("android.content.ClipData", "java.lang.String", "int"))))
            val service = SystemSourceMethods.field(entry.declaringClass, "this\$0", name)
            fun restore(state: Any?) { if (state is ClipOrigin) { if (state.previous == null) origins.remove() else origins.set(state.previous) } }
            handles += add(entry, object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any {
                    val captured = ClipOrigin(service.get(receiver), receiver, android.os.Binder.getCallingUid(), (args[1] as? String)?.take(257), origins.get())
                    origins.set(captured); return captured
                }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) = restore(state)
                override fun cancelled(state: Any?) = restore(state)
            })
        }
        val deviceId = try { SystemSourceMethods.field(cls, "deviceId", "int") } catch (_: NoSuchFieldException) { null }
        val commitAccess = history?.let {
            ClipboardCommitAccess { clipboard -> primary.get(clipboard) as? ClipData }.also { access ->
                handles += it.attachCommitAccess(access)
            }
        }
        val monitor = try { SystemSourceMethods.field(target.declaringClass, "mLock", "java.lang.Object") }
            catch (_: NoSuchFieldException) { null }
        handles += add(target, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val clipboard = args[0]
                val sourceUser = userId.getInt(clipboard)
                if (sourceUser != user() || deviceId?.getInt(clipboard)?.let { it != 0 } == true) return null
                if (commitAccess != null && receiver != null && clipboard != null) {
                    val lock = monitor?.get(receiver) ?: origins.get()?.takeIf { it.service === receiver }?.binder
                    if (lock != null) commitAccess.observe(sourceUser, receiver, clipboard, lock)
                }
                val trigger = D.CLIPBOARD in selected
                val old = if (trigger) runCatching { clip(primary.get(clipboard) as? ClipData) } else Result.success(null)
                if (old.isFailure) failed.incrementAndGet()
                return ClipCapture(stamp(sourceUser), old.getOrNull(), trigger && old.isSuccess)
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || state !is ClipCapture) return
                val data = primary.get(args[0]) as? ClipData
                val next = if (state.trigger) runCatching { clip(data) } else Result.success(null)
                // Read authentication independently: an oversized body must not defeat self-write suppression.
                val writeToken = ClipboardHistoryCapture.token(data)
                val sensitive = ClipboardHistoryCapture.sensitive(data)
                val captured = if (history != null) runCatching { ClipboardHistoryCapture.snapshot(data) }
                    .getOrElse { history.droppedCaptures.incrementAndGet(); null } else null
                val sourcePackage = if (source != null) source.get(args[0]) as? String
                    else origins.get()?.takeIf { it.service === receiver && it.uid == args[2] }?.packageName
                val capturedResult = history?.captured(state.stamp.user, captured, sourcePackage.orEmpty(), writeToken, sensitive, args[2] as Int)
                if (state.trigger && next.isSuccess) {
                    val current = next.getOrNull()
                    val work = worker ?: return
                    val characters = (state.old?.characters ?: 0) + (current?.characters ?: 0)
                    // Metadata gets a single deadline on its own event lane. A stalled media
                    // provider cannot delay the existing clipboard event indefinitely or reorder it.
                    if (work.clipboard.offer(characters * 2, capturedResult?.event.orEmpty(), capturedResult?.completion) { values ->
                        if (scope.owns(state.stamp, D.CLIPBOARD)) {
                            DeviceObservations.clipboard(state.old, current, sourcePackage)?.let { event ->
                                emit(event.provider, state.stamp.user, event.values + values, event.truncated,
                                    state.stamp.nanos, state.stamp.revision)
                            }
                        } else stale.incrementAndGet()
                    }) received.incrementAndGet()
                    else {
                        overflow.incrementAndGet()
                        problem(D.CLIPBOARD, "剪贴板事件队列已满；有事件未送达")
                    }
                } else if (next.isFailure) failed.incrementAndGet()
            }
        })
    }
    private data class ImeCapture(val stamp: SourceEventScope.Stamp, val display: Int, val visible: Boolean,
        val observation: ImeObservationRoute.Capture)
    private fun ime(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val base = type("com.android.server.wm.InsetsSourceProvider")
        val specialized = try { type(SystemSourceContracts.ime.declaringClass).getDeclaredMethod("updateVisibility") }
            catch (_: ClassNotFoundException) { null } catch (_: NoSuchMethodException) { null }
        val target = methods.service(if (specialized == null) SystemSourceContracts.baseIme else SystemSourceContracts.ime)
        val source = field(base, "mSource"); val display = field(base, "mDisplayContent")
        val insetsSource = type("android.view.InsetsSource")
        val sourceType = if (specialized == null) insetsSource.getDeclaredMethod("getType").apply {
            check(returnType == Int::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(modifiers)); isAccessible = true
        } else null
        val imeType = if (sourceType != null) {
            val constants = listOf("ITYPE_IME", "TYPE_IME").mapNotNull { name ->
                try { SystemSourceMethods.field(type("android.view.InsetsState"), name, "int") } catch (_: NoSuchFieldException) { null }
            }
            check(constants.size == 1 && java.lang.reflect.Modifier.isStatic(constants.single().modifiers)) { "IME 类型常量不唯一或缺失" }
            constants.single().getInt(null)
        } else null
        val windows = listOf("mWindowContainer" to "com.android.server.wm.WindowContainer", "mWin" to "com.android.server.wm.WindowState").mapNotNull { (name, type) ->
            try { SystemSourceMethods.field(base, name, type) } catch (_: NoSuchFieldException) { null }
        }
        check(windows.size == 1) { "输入法窗口归属字段缺失或不唯一" }
        val window = windows.single()
        val displayType = type("com.android.server.wm.DisplayContent"); val displayId = field(displayType, "mDisplayId")
        val windowType = type("com.android.server.wm.WindowState")
        val imeWindow = try { SystemSourceMethods.field(displayType, "mInputMethodWindow", windowType.name) } catch (_: NoSuchFieldException) { null }
        val imeWindowGetter = if (imeWindow == null) displayType.getDeclaredMethod("getImeWindow").apply {
            check(returnType == windowType && !java.lang.reflect.Modifier.isStatic(modifiers)) { "输入法窗口取值方法签名不符" }; isAccessible = true
        } else null
        fun inputWindow(display: Any?): Any? = if (imeWindow != null) imeWindow.get(display) else imeWindowGetter!!.invoke(display)
        val owner = try { SystemSourceMethods.field(windowType, "mOwnerUid", "int") } catch (_: NoSuchFieldException) { null }
        val ownerGetter = if (owner == null) windowType.getDeclaredMethod("getOwningUid").apply {
            check(returnType == Int::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(modifiers)) { "输入法窗口用户取值方法签名不符" }; isAccessible = true
        } else null
        val visible = insetsSource.getDeclaredMethod("isVisible").apply {
            check(returnType == Boolean::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(modifiers)); isAccessible = true
        }
        val owners = ConcurrentHashMap<Int, Int>()
        fun windowUser(value: Any?): Int? = if (windowType.isInstance(value)) {
            val uid = if (owner != null) owner.getInt(value) else ownerGetter!!.invoke(value) as Int
            uid.takeIf { it >= 0 }?.div(100000)
        } else null
        // Seed ownership so removing an already-visible IME window retains its original user.
        val wm = service("window"); val wmType = type("com.android.server.wm.WindowManagerService")
        val wmLock = requireNotNull(field(wmType, "mGlobalLock").get(wm))
        val root = field(wmType, "mRoot").get(wm)
        val installedUser = user()
        val waitReader = if (waitStates != null) runCatching { ImeVisibilityReader(wm, displayType, windowType, installedUser) } else null
        val waitRoute = ImeObservationRoute(installedUser, user, waitStates) { requireNotNull(waitReader).getOrThrow().read() }
        val children = field(type("com.android.server.wm.WindowContainer"), "mChildren")
        synchronized(wmLock) {
            (children.get(root) as List<*>).filter { displayType.isInstance(it) }.forEach { dc ->
                windowUser(inputWindow(dc))?.let { owners[displayId.getInt(dc)] = it }
            }
        }
        handles += add(target, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                if (sourceType != null && sourceType.invoke(source.get(receiver)) != imeType) return null
                val dc = display.get(receiver); val id = displayId.getInt(dc)
                val sourceUser = windowUser(window.get(receiver)) ?: windowUser(inputWindow(dc)) ?: owners[id]
                if (sourceUser != null) owners[id] = sourceUser
                val observation = waitRoute.capture(id, sourceUser) ?: return null
                return ImeCapture(stamp(observation.user), id, visible.invoke(source.get(receiver)) as Boolean, observation)
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || state !is ImeCapture) return
                val next = visible.invoke(source.get(receiver)) as Boolean
                waitRoute.publish(state.observation)
                if (state.observation.trigger && next != state.visible) submit(state.stamp) {
                    listOfNotNull(DeviceObservations.transition(D.IME, state.visible, next, mapOf("displayId" to JsonPrimitive(state.display))))
                }
            }
        })
    }
    private fun closeQueue() {
        val work = worker ?: return
        work.closing = true; work.queue.close(); work.clipboard.close()
        check(work.queue.awaitClosed(2000) && work.clipboard.awaitClosed(2000)) { "设备采集线程尚未退出" }; worker = null
    }
    override fun close() { selected = emptySet(); scope.invalidate(); closeQueue() }
}
