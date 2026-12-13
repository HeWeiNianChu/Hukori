package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.IInterface
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.model.SystemStateCapabilities as S
import com.hewei.hukori.runtime.*

/** Prepared service handles are owned by one existing per-user control binding. */
internal abstract class SystemStateBinding(protected val access: SystemControlAccess) : SystemControlBinding {
    private val services = java.util.concurrent.CopyOnWriteArrayList<SystemControlAccess.Service>()
    protected fun service(name: String, type: String) = access.service(name, type).also(services::add)
    override val valid get() = services.all { it.valid }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any = error("不是动作")
    override fun read(plan: SystemControlPlan, token: RunToken): Any = error("不是条件")
    override fun matches(plan: SystemControlPlan, value: Any): Boolean = plan.state(value as Boolean)
    override fun close() {
        var failure: Throwable? = null
        services.toList().asReversed().forEach { s -> try { s.close(); services.remove(s) }
            catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        failure?.let { throw it }
    }
    protected fun submitted() = mapOf("status" to "SUBMITTED")
}

internal class AppearanceControls(access: SystemControlAccess, private val user: Int) : SystemStateBinding(access) {
    private val ui by lazy { service("uimode", "android.app.IUiModeManager") }
    private val activate by lazy { AppearanceCall(HukoriCallTarget(ui.api, ui.type), user) }
    private val am by lazy { service("activity", "android.app.IActivityManager") }
    private val configuration by lazy { HukoriCallTarget(am.api, am.type).required("getConfiguration", Configuration::class.java) }
    private fun dark(): Boolean = when((configuration.invokeWithArguments() as? Configuration)?.uiMode?.and(Configuration.UI_MODE_NIGHT_MASK)) {
        Configuration.UI_MODE_NIGHT_YES -> true
        Configuration.UI_MODE_NIGHT_NO -> false
        else -> throw CapabilityUnavailable("系统当前明暗外观无法确认")
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val call = activate
        val target = plan.target(::dark)
        token.check()
        call.set(target, token::check)
        return submitted()
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any { token.check(); return dark() }
    override fun sampleKey(plan: SystemControlPlan) = S.DARK_MATCH
}

internal class RotationControls(private val context: Context, access: SystemControlAccess) : SystemStateBinding(access) {
    private val wm by lazy { service("window", "android.view.IWindowManager") }
    private val target by lazy { HukoriCallTarget(wm.api, wm.type) }
    private val int = Integer.TYPE
    private val calls by lazy { RotationCalls(target) }
    private val displays by lazy { context.getSystemService(DisplayManager::class.java) ?: throw CapabilityUnavailable("显示服务不可用") }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        calls.set(plan.text("rotation"), token::check)
        return submitted()
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        val display = displays.getDisplay(0) ?: throw CapabilityUnavailable("主屏不可用")
        // getDisplayInfo copies rotation and dimensions together from DisplayManager's snapshot.
        val info = displayInfoConstructor.newInstance()
        if(getInfo.invoke(display, info) != true) throw CapabilityUnavailable("主屏信息不可用")
        return SystemStateRuntime.Display(rotationField.getInt(info), widthField.getInt(info), heightField.getInt(info))
    }
    private val displayInfoType by lazy { access.type("android.view.DisplayInfo") }
    private val displayInfoConstructor by lazy { displayInfoType.getDeclaredConstructor() }
    private val getInfo by lazy { ApplicationMembers.method(android.view.Display::class.java, "getDisplayInfo", java.lang.Boolean.TYPE, displayInfoType) }
    private val rotationField by lazy { StateConditionMembers.field(displayInfoType, "rotation", int) }
    private val widthField by lazy { StateConditionMembers.field(displayInfoType, "logicalWidth", int) }
    private val heightField by lazy { StateConditionMembers.field(displayInfoType, "logicalHeight", int) }
    override fun matches(plan: SystemControlPlan, value: Any) = SystemStateRuntime.orientation(value as SystemStateRuntime.Display, plan.text("orientation"))
    override fun sampleKey(plan: SystemControlPlan) = S.ORIENTATION
}

internal class RecentsControls(access: SystemControlAccess) : SystemStateBinding(access) {
    private val status by lazy { service("statusbar", "com.android.internal.statusbar.IStatusBarService") }
    private val ownerType by lazy { access.type("com.android.server.statusbar.StatusBarManagerService") }
    private val barType by lazy { access.type("com.android.internal.statusbar.IStatusBar") }
    private val bar by lazy { StateConditionMembers.field(ownerType, "mBar", barType) }
    private val show by lazy { RecentsCall(barType) }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val method = show
        if(!ownerType.isInstance(status.api)) throw CapabilityUnavailable("最近任务需要本地状态栏服务")
        val host = bar.get(status.api) as? IInterface ?: throw CapabilityUnavailable("最近任务宿主尚未连接")
        if(!host.asBinder().isBinderAlive) throw CapabilityUnavailable("最近任务宿主已退出")
        token.check()
        // Same terminal call as StatusBarManagerInternal.showRecentApps; preserve remote failure.
        method.show(host)
        return submitted()
    }
}

internal class PluggedControls(private val context: Context, access: SystemControlAccess) : SystemStateBinding(access) {
    private val reader: () -> Boolean by lazy {
        try {
            val cls = access.type("com.android.server.BatteryService")
            val binderType = access.type("com.android.server.BatteryService\$BinderService")
            val binder = access.type("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "battery")
            if(!binderType.isInstance(binder)) throw NoSuchFieldException("本地电池服务布局不可用")
            val owner = requireNotNull(StateConditionMembers.field(binderType, "this\$0", cls).get(binder))
            val health = StateConditionMembers.optionalField(cls, "mHealthInfo") ?: StateConditionMembers.field(cls, "mBatteryProps")
            if(health.type.name !in setOf("android.hardware.health.HealthInfo", "android.hardware.health.V1_0.HealthInfo", "android.os.BatteryProperties"))
                throw NoSuchFieldException("未知电池数据布局")
            PluggedStateReader(owner, health.name)::read
        } catch(_: ClassNotFoundException) { sticky() }
        catch(_: NoSuchFieldException) { sticky() }
        catch(_: NoSuchMethodException) { sticky() }
    }
    private fun sticky(): () -> Boolean {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        return {
            val intent = context.registerReceiver(null, filter) ?: throw CapabilityUnavailable("外部电源状态尚未就绪")
            val value = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
            if(value < 0) throw CapabilityUnavailable("外部电源字段缺失")
            value != 0
        }
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any { token.check(); return reader() }
    override fun sampleKey(plan: SystemControlPlan) = S.PLUGGED
}
