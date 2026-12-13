package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import com.hewei.hukori.model.StateConditions
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.*
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Prepared read-only contracts. Resolution runs on the existing bounded domain lane. */
internal object StateConditionMembers {
    private fun declaredField(owner: Class<*>, name: String): Field {
        var current: Class<*>? = owner
        while (current != null) {
            try { return current.getDeclaredField(name) } catch (_: NoSuchFieldException) { current = current.superclass }
        }
        throw NoSuchFieldException("${owner.name}.$name")
    }
    fun field(owner: Class<*>, name: String, expected: Class<*>? = null): Field = declaredField(owner, name).apply {
        if (Modifier.isStatic(modifiers) || expected != null && type != expected) throw NoSuchFieldException("${owner.name}.$name 类型不符")
        isAccessible = true
    }
    fun method(owner: Class<*>, name: String, result: Class<*>, vararg args: Class<*>): Method = owner.getDeclaredMethod(name, *args).apply {
        if (Modifier.isStatic(modifiers) || returnType != result) throw NoSuchMethodException("${owner.name}.$name 签名不符")
        isAccessible = true
    }
    fun optionalField(owner: Class<*>, name: String, expected: Class<*>? = null): Field? =
        try { field(owner, name, expected) } catch (_: NoSuchFieldException) { null }
}

internal class BatteryStateReader(private val owner: Any, healthName: String) {
    private val lock = StateConditionMembers.field(owner.javaClass, "mLock", Any::class.java)
    private val health = StateConditionMembers.field(owner.javaClass, healthName)
    private val level = StateConditionMembers.field(health.type, "batteryLevel", Int::class.javaPrimitiveType)
    private val status = StateConditionMembers.field(health.type, "batteryStatus", Int::class.javaPrimitiveType)
    private val present = StateConditionMembers.field(health.type, "batteryPresent", Boolean::class.javaPrimitiveType)
    fun read(): StateConditionRuntime.Battery = synchronized(requireNotNull(lock.get(owner))) {
        val value = health.get(owner) ?: throw CapabilityUnavailable("电池数据尚未就绪")
        StateConditionRuntime.Battery(level.getInt(value), 100, status.getInt(value), present.getBoolean(value))
    }
}

internal class PhoneCallStateReader(private val owner: Any, preciseType: Class<*>) {
    private val lock = StateConditionMembers.field(owner.javaClass, "mRecords", java.util.ArrayList::class.java)
    private val precise = StateConditionMembers.field(owner.javaClass, "mPreciseCallState").also {
        if (it.type != preciseType && it.type != java.lang.reflect.Array.newInstance(preciseType, 0).javaClass) throw NoSuchFieldException("电话精确状态布局不匹配")
    }
    private val coarse = StateConditionMembers.field(owner.javaClass, "mCallState", IntArray::class.java)
    // Unlike a new PreciseCallState (NOT_VALID), these are explicitly initialized to IDLE by
    // TelephonyRegistry and updated under mRecords before constructing its public snapshot.
    private val fronts = StateConditionMembers.optionalField(owner.javaClass, "mForegroundCallState", IntArray::class.java)
    private val backs = StateConditionMembers.optionalField(owner.javaClass, "mBackgroundCallState", IntArray::class.java)
    private val foreground = StateConditionMembers.method(preciseType, "getForegroundCallState", Int::class.javaPrimitiveType!!)
    private val background = StateConditionMembers.method(preciseType, "getBackgroundCallState", Int::class.javaPrimitiveType!!)
    fun read(): Boolean {
        val slots = synchronized(requireNotNull(lock.get(owner))) {
            val basic = coarse.get(owner) as? IntArray ?: throw CapabilityUnavailable("电话状态未就绪")
            if (!precise.type.isArray) {
                // Earlier registries keep one global precise state and a coarse state per SIM.
                // OFFHOOK covers outgoing/active/holding; RINGING alone never qualifies.
                if (basic.size > 32 || basic.any { it !in 0..2 }) throw CapabilityUnavailable("SIM 电话状态不完整")
                if (basic.any { it == 2 }) return true
                val global = precise.get(owner)
                val fg = global?.let { foreground.invoke(it) as Int } ?: -1
                val bg = global?.let { background.invoke(it) as Int } ?: -1
                // Missing/NOT_VALID precise state is unavailable, including under inversion.
                return StateConditionRuntime.inCall(listOf(StateConditionRuntime.CallSlot(fg, bg)))
            }
            val states = precise.get(owner) as? Array<*> ?: throw CapabilityUnavailable("电话精确状态未就绪")
            if (states.size > 32 || states.size != basic.size) throw CapabilityUnavailable("SIM 状态列表不完整")
            val fg = if (fronts != null && backs != null) fronts.get(owner) as? IntArray else null
            val bg = if (fronts != null && backs != null) backs.get(owner) as? IntArray else null
            if (fronts != null && backs != null && (fg?.size != states.size || bg?.size != states.size))
                throw CapabilityUnavailable("电话前台或保持状态列表不完整")
            states.mapIndexed { index, state ->
                StateConditionRuntime.CallSlot(fg?.get(index) ?: (state?.let { foreground.invoke(it) as Int } ?: -1),
                    bg?.get(index) ?: (state?.let { background.invoke(it) as Int } ?: -1), basic[index].takeIf { it in 0..2 })
            }
        }
        return StateConditionRuntime.inCall(slots)
    }
}

internal class ImeVisibilityReader(private val wm: Any, displayType: Class<*>, windowType: Class<*>, private val user: Int) {
    private val lock = StateConditionMembers.optionalField(wm.javaClass, "mGlobalLock")
        ?: StateConditionMembers.field(wm.javaClass, "mWindowMap").also {
            if (it.type.name != "com.android.server.wm.WindowHashMap") throw NoSuchFieldException("窗口锁布局不匹配")
        }
    private val root = StateConditionMembers.field(wm.javaClass, "mRoot")
    private val display = StateConditionMembers.method(root.type, "getDisplayContent", displayType, Int::class.javaPrimitiveType!!)
    private val window = StateConditionMembers.optionalField(displayType, "mInputMethodWindow", windowType)
    private val windowGetter = if (window == null) StateConditionMembers.method(displayType, "getImeWindow", windowType) else null
    private val visible = StateConditionMembers.method(windowType, "isVisible", Boolean::class.javaPrimitiveType!!)
    // Newer WMS explicitly separates the user shown from the process owner (cross-user IME).
    private val showUser = StateConditionMembers.optionalField(windowType, "mShowUserId", Int::class.javaPrimitiveType)
    private val uid = if (showUser == null) StateConditionMembers.optionalField(windowType, "mOwnerUid", Int::class.javaPrimitiveType) else null
    private val uidGetter = if (showUser == null && uid == null) StateConditionMembers.method(windowType, "getOwningUid", Int::class.javaPrimitiveType!!) else null
    fun read(): Boolean = synchronized(requireNotNull(lock.get(wm))) {
        val dc = display.invoke(requireNotNull(root.get(wm)), 0) ?: throw CapabilityUnavailable("主屏窗口尚未就绪")
        val ime = if (window != null) window.get(dc) else windowGetter!!.invoke(dc)
        if (ime == null) false else {
            val shownTo = showUser?.getInt(ime) ?: run {
                val ownerUid = uid?.getInt(ime) ?: (uidGetter!!.invoke(ime) as Int)
                if (ownerUid < 0) throw CapabilityUnavailable("输入法窗口用户未知")
                ownerUid / 100000
            }
            if (shownTo < 0) throw CapabilityUnavailable("输入法窗口用户未知")
            shownTo == user && visible.invoke(ime) as Boolean
        }
    }
}

/** Newer displays expose committed power separately from requested power. */
internal class DisplayStateReader(infoType: Class<*>) {
    private val state = StateConditionMembers.field(infoType, "state", Int::class.javaPrimitiveType)
    private val committed = StateConditionMembers.optionalField(infoType, "committedState", Int::class.javaPrimitiveType)
    fun read(info: Any): Int = (committed ?: state).getInt(info)
}

internal object StateConditionBindings {
    private fun readOnly(key: (SystemControlPlan) -> Any, readSample: (SystemControlPlan) -> Any,
        matchSample: (SystemControlPlan, Any) -> Boolean, owned: AutoCloseable? = null, validity: () -> Boolean = { true }) = object : SystemControlBinding {
        override val valid get() = validity()
        override fun execute(plan: SystemControlPlan, token: RunToken): Nothing = error("状态条件不可作为动作")
        override fun sampleKey(plan: SystemControlPlan) = key(plan)
        override fun read(plan: SystemControlPlan, token: RunToken): Any {
            token.check()
            try { return readSample(plan) }
            catch (failure: CapabilityUnavailable) { throw failure }
            catch (failure: java.util.concurrent.CancellationException) { throw failure }
            catch (failure: Exception) {
                val cause = (failure as? java.lang.reflect.InvocationTargetException)?.targetException ?: failure
                throw CapabilityUnavailable("状态读取失败：${cause.message ?: cause.javaClass.simpleName}", cause)
            }
        }
        override fun matches(plan: SystemControlPlan, value: Any) = matchSample(plan, value)
        override fun close() { owned?.close() }
    }
    private fun raw(access: SystemControlAccess, name: String): Any =
        access.type("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name)
            ?: throw CapabilityUnavailable("系统服务尚未就绪：$name")
    private fun local(access: SystemControlAccess, name: String): Any {
        val type = access.type(name)
        return access.type("com.android.server.LocalServices").getMethod("getService", Class::class.java).invoke(null, type)
            ?: throw CapabilityUnavailable("系统本地服务尚未就绪：$name")
    }
    /** Only structurally absent contracts select a fallback. Runtime read failures never do. */
    private fun <T> contract(primary: () -> T, fallback: () -> T): T = try { primary() }
        catch (_: ClassNotFoundException) { fallback() }
        catch (_: NoSuchFieldException) { fallback() }
        catch (_: NoSuchMethodException) { fallback() }

    fun battery(context: Context, access: SystemControlAccess): SystemControlBinding {
        val read: () -> StateConditionRuntime.Battery = contract({
            val cls = access.type("com.android.server.BatteryService")
            val binderType = access.type("com.android.server.BatteryService\$BinderService")
            val binder = raw(access, "battery")
            if (!binderType.isInstance(binder)) throw NoSuchFieldException("电池服务不是本地已核对实例")
            val owner = StateConditionMembers.field(binderType, "this\$0", cls).get(binder) ?: throw CapabilityUnavailable("电池服务未就绪")
            val health = StateConditionMembers.optionalField(cls, "mHealthInfo")
            val name = if (health != null && health.type.name in setOf("android.hardware.health.HealthInfo", "android.hardware.health.V1_0.HealthInfo")) "mHealthInfo"
                else if (StateConditionMembers.field(cls, "mBatteryProps").type.name == "android.os.BatteryProperties") "mBatteryProps"
                else throw NoSuchFieldException("电池数据布局不匹配")
            BatteryStateReader(owner, name)::read
        }, {
            // A null receiver requests one sticky snapshot; no receiver is registered or retained.
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val reader: () -> StateConditionRuntime.Battery = { val intent = context.registerReceiver(null, filter) ?: throw CapabilityUnavailable("电池广播快照尚未就绪")
                fun int(key: String) = if (intent.hasExtra(key)) intent.getIntExtra(key, -1) else null
                StateConditionRuntime.Battery(int(BatteryManager.EXTRA_LEVEL), int(BatteryManager.EXTRA_SCALE), int(BatteryManager.EXTRA_STATUS),
                    if (intent.hasExtra(BatteryManager.EXTRA_PRESENT)) intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false) else null)
            }
            reader
        })
        return readOnly({ "battery" }, { read() }, { plan, sample -> (sample as StateConditionRuntime.Battery).matches(plan) })
    }
    fun calls(access: SystemControlAccess): SystemControlBinding {
        val type = access.type("com.android.server.TelephonyRegistry")
        val owner = raw(access, "telephony.registry")
        if (!type.isInstance(owner)) throw CapabilityUnavailable("电话注册表不是本地已核对实例")
        val reader = PhoneCallStateReader(owner, access.type("android.telephony.PreciseCallState"))
        return readOnly({ "calls" }, { reader.read() }, { plan, value -> plan.state(value as Boolean) })
    }
    fun ime(access: SystemControlAccess, user: Int): SystemControlBinding {
        val type = access.type("com.android.server.wm.WindowManagerService")
        val wm = raw(access, "window")
        if (!type.isInstance(wm)) throw CapabilityUnavailable("窗口服务不是本地已核对实例")
        val reader = ImeVisibilityReader(wm, access.type("com.android.server.wm.DisplayContent"), access.type("com.android.server.wm.WindowState"), user)
        return readOnly({ "ime" }, { reader.read() }, { plan, value -> plan.state(value as Boolean) })
    }
    fun screen(context: Context, access: SystemControlAccess, ownOverride: () -> Boolean): SystemControlBinding {
        val state: () -> Int = contract({
            val type = access.type("android.hardware.display.DisplayManagerInternal")
            val manager = local(access, type.name)
            val info = access.type("android.view.DisplayInfo")
            val read = StateConditionMembers.method(type, "getDisplayInfo", info, Int::class.javaPrimitiveType!!)
            val fields = DisplayStateReader(info)
            val reader: () -> Int = { fields.read(read.invoke(manager, 0) ?: throw CapabilityUnavailable("主屏尚未就绪")) }
            reader
        }, {
            val manager = context.getSystemService(DisplayManager::class.java) ?: throw CapabilityUnavailable("显示服务未就绪")
            val committed = try { StateConditionMembers.method(android.view.Display::class.java, "getCommittedState", Int::class.javaPrimitiveType!!) }
                catch (_: NoSuchMethodException) { null }
            val reader: () -> Int = {
                val display = manager.getDisplay(0) ?: throw CapabilityUnavailable("主屏尚未就绪")
                if (committed != null) committed.invoke(display) as Int else display.state
            }
            reader
        })
        return readOnly({ "screen" }, { StateConditionRuntime.screenOn(state(), ownOverride()) }, { plan, value -> plan.state(value as Boolean) })
    }
    fun application(context: Context, access: SystemControlAccess, user: Int): SystemControlBinding {
        val service = access.optionalService("package", "android.content.pm.IPackageManager")
        if (service != null) {
            try {
                val wide = access.optional(service.api, service.type, "getApplicationInfo", String::class.java, Long::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
                val narrow = if (wide == null) access.optional(service.api, service.type, "getApplicationInfo", String::class.java, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!) else null
                if (wide != null || narrow != null) {
                    val method = requireNotNull(wide ?: narrow)
                    check(method.type().returnType() == ApplicationInfo::class.java) { "应用信息返回类型不匹配" }
                    val flags: Any = if (wide != null) PackageManager.MATCH_DISABLED_COMPONENTS.toLong() else PackageManager.MATCH_DISABLED_COMPONENTS
                    return readOnly({ it.text("packageName") }, { plan ->
                        installedEnabled(method.invokeWithArguments(plan.text("packageName"), flags, user) as? ApplicationInfo)
                    }, { _, value -> value as Boolean }, service, { service.valid })
                }
            } catch (t: Throwable) {
                try { service.close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup); throw ControlBindingFailure(service, t) }
                throw t
            }
            try { service.close() } catch (failure: Throwable) { throw ControlBindingFailure(service, failure) }
        }
        val packages = context.packageManager
        return readOnly({ it.text("packageName") }, { plan ->
            @Suppress("DEPRECATION") val info = try { packages.getApplicationInfo(plan.text("packageName"), PackageManager.MATCH_DISABLED_COMPONENTS) }
            catch (_: PackageManager.NameNotFoundException) { null }
            installedEnabled(info)
        }, { _, value -> value as Boolean })
    }
    internal fun installedEnabled(info: ApplicationInfo?) = info != null && info.flags and ApplicationInfo.FLAG_INSTALLED != 0 && info.enabled
}
