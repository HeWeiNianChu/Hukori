@file:Suppress("DEPRECATION", "MissingPermission")
package com.hewei.hukori.hook

import android.content.Context
import android.os.PowerManager
import android.util.SparseArray
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.invoke.MethodHandles
import java.lang.reflect.Field

/** On-demand reads do not subscribe. An active keep-awake owner reuses the same prepared layout. */
internal class MainDisplayPower(context: Context, private val access: SystemControlAccess, private val power: PowerManager) : AutoCloseable {
    private val service = lazy { access.service("power", "android.os.IPowerManager") }
    val local by lazy { HukoriLocalPower(access, service.value) }
    private val explicit by lazy {
        HukoriCallTarget(power, PowerManager::class.java).optional("isInteractive", java.lang.Boolean.TYPE, Integer.TYPE)?.let {
            ControlCalls(SystemControlAccess.fixed(it, 0, 0), java.lang.Boolean.TYPE)
        }
    }
    private val create by lazy {
        HukoriCallTarget(power, PowerManager::class.java).optional("newWakeLock", PowerManager.WakeLock::class.java,
            Integer.TYPE, String::class.java, Integer.TYPE)?.let {
            ControlCalls(SystemControlAccess.fixed(it, 0, PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "Hukori:keep-awake", 0), Any::class.java)
        }
    }
    val valid get() = !service.isInitialized() || service.value.valid
    fun interactive(): Boolean {
        val reader = explicit
        val group = local.mainGroup() ?: throw CapabilityUnavailable("主屏显示组不可用")
        val state = local.withState(group) { it } ?: throw CapabilityUnavailable("主屏电源状态不可用")
        if (reader == null) return local.isInteractive(state)
        // Keep the framework cache, without performing a possible Binder call under PMS.mLock.
        val value = reader.truth()
        if (local.mainGroup() != group || local.withState(group) { it } == null) throw CapabilityUnavailable("主屏显示组已变化")
        return value
    }
    fun newWakeLock(): PowerManager.WakeLock {
        create?.let { return it.value() as PowerManager.WakeLock }
        check(local.profile == HukoriWakefulnessProfile.SINGLE) { "主屏 WakeLock 的显示组契约不可用" }
        return power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "Hukori:keep-awake")
    }
    override fun close() { if (service.isInitialized()) service.value.close() }
}

internal enum class HukoriWakefulnessProfile { GROUP, MAPPER, SINGLE }

/** System-owned objects are borrowed; only the enclosing service owns its death registration. */
internal class HukoriLocalPower(private val access: SystemControlAccess, private val service: SystemControlAccess.Service) {
    val type = access.type("com.android.server.power.PowerManagerService")
    val owner: Any
    val monitor: Any
    val profile: HukoriWakefulnessProfile
    val mapper: Any?
    val stateField: Field?
    private val groups: Field?
    private val mapperGroups: Field?
    private val groupedRead: ControlCalls?
    private val convert: ControlCalls
    val displayType = access.type("android.hardware.display.DisplayManagerInternal")
    val displays: Any
    private val displayInfo: ControlCalls
    private val groupId: ControlCalls?
    private val groupField: Field?
    init {
        val binderType = access.type("${type.name}\$BinderService")
        check(binderType.classLoader === type.classLoader && binderType.isInstance(service.api)) { "power_service_receiver_mismatch" }
        owner = requireNotNull(SystemSourceMethods.field(binderType, "this\$0", type.name).get(service.api))
        check(type.isInstance(owner)) { "power_service_owner_mismatch" }
        monitor = requireNotNull(SystemSourceMethods.field(type, "mLock", "java.lang.Object").get(owner))
        val mapperField = optionalField(type, "mDisplayGroupPowerStateMapper", "com.android.server.power.DisplayGroupPowerStateMapper")
        groups = optionalField(type, "mPowerGroups", "android.util.SparseArray")
        check(mapperField == null || groups == null) { "ambiguous_power_group_layout" }
        mapper = mapperField?.get(owner)
        mapperGroups = mapper?.let { SystemSourceMethods.field(mapperField!!.type, "mDisplayGroupInfos", "android.util.SparseArray") }
        profile = when { groups != null -> HukoriWakefulnessProfile.GROUP; mapperField != null -> HukoriWakefulnessProfile.MAPPER; else -> HukoriWakefulnessProfile.SINGLE }
        stateField = if (profile == HukoriWakefulnessProfile.SINGLE) {
            val fields = listOfNotNull(optionalField(type, "mWakefulness", "int"), optionalField(type, "mWakefulnessRaw", "int"))
            check(fields.size == 1) { "single_wakefulness_layout_unverified" }; fields.single()
        } else null
        groupedRead = if (profile == HukoriWakefulnessProfile.SINGLE) null else {
            if (mapperField != null) check(mapper != null && SystemSourceMethods.field(mapper.javaClass, "mLock", "java.lang.Object").get(mapper) === monitor) { "power_mapper_lock_mismatch" }
            val method = HukoriMethodContracts.inherited(type, "getWakefulnessLocked", Integer.TYPE, Integer.TYPE)
                ?: throw CapabilityUnavailable("主显示组读取接口不可用")
            ControlCalls(HukoriMethodContracts.bind(owner, method), Integer.TYPE, Integer.TYPE)
        }
        val interactive = requireNotNull(HukoriMethodContracts.optionalStatic(access.type("android.os.PowerManagerInternal"), "isInteractive", java.lang.Boolean.TYPE, Integer.TYPE))
        convert = ControlCalls(MethodHandles.lookup().unreflect(interactive), java.lang.Boolean.TYPE, Integer.TYPE)
        val localServices = access.type("com.android.server.LocalServices")
        val get = requireNotNull(HukoriMethodContracts.optionalStatic(localServices, "getService", Any::class.java, Class::class.java))
        displays = HukoriMethodContracts.invoke(get, null, displayType) ?: throw CapabilityUnavailable("本地显示服务不可用")
        check(displayType.isInstance(displays)) { "display_service_receiver_mismatch" }
        val info = access.type("android.view.DisplayInfo")
        val target = HukoriCallTarget(displays, displayType)
        displayInfo = ControlCalls(SystemControlAccess.fixed(target.required("getDisplayInfo", info, Integer.TYPE), 0, 0), Any::class.java)
        groupId = if (profile == HukoriWakefulnessProfile.SINGLE) null else target.optional("getGroupIdForDisplay", Integer.TYPE, Integer.TYPE)?.let {
            ControlCalls(SystemControlAccess.fixed(it, 0, 0), Integer.TYPE)
        }
        groupField = if (profile != HukoriWakefulnessProfile.SINGLE && groupId == null) SystemSourceMethods.field(info, "displayGroupId", "int") else null
    }
    fun isInteractive(state: Int) = convert.truth(state)
    /** Display state (OFF/AOD) is deliberately never read here. */
    fun mainGroup(): Int? {
        val info = displayInfo.value() ?: return null
        if (profile == HukoriWakefulnessProfile.SINGLE) return 0
        return (groupId?.integer() ?: requireNotNull(groupField).getInt(info)).takeIf { it >= 0 }
    }
    private fun state(group: Int): Int? {
        check(Thread.holdsLock(monitor))
        if (!service.valid) return null
        if (profile == HukoriWakefulnessProfile.SINGLE) return requireNotNull(stateField).getInt(owner)
        val map = if (groups != null) groups.get(owner) else requireNotNull(mapperGroups).get(mapper)
        if ((map as? SparseArray<*>)?.get(group) == null) return null
        return requireNotNull(groupedRead).readInteger(group)
    }
    fun <T> withState(group: Int?, use: (Int?) -> T): T = synchronized(monitor) { use(group?.let(::state)) }
    fun listener(): Any {
        val listener = SystemSourceMethods.field(type, "mPowerGroupWakefulnessChangeListener", "${type.name}\$PowerGroupWakefulnessChangeListener").get(owner)
        return requireNotNull(listener).also {
            check(SystemSourceMethods.field(it.javaClass, "this\$0", type.name).get(it) === owner) { "power_listener_owner_mismatch" }
        }
    }
    companion object {
        private fun optionalField(type: Class<*>, name: String, expected: String): Field? =
            try { SystemSourceMethods.field(type, name, expected) } catch (_: NoSuchFieldException) { null }
    }
}
