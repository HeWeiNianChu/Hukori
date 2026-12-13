package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** One detached ZenModeConfig copy, labelled by the service with its actual owning user. */
internal class QuickSettingsZenSnapshot(m: SystemBarMembers, source: Class<*>) {
    private val zenName = "com.android.settingslib.notification.modes.ZenMode"
    private val backendName = "com.android.settingslib.notification.modes.ZenModesBackend"
    private val configName = "android.service.notification.ZenModeConfig"
    private val zenInteractor = m.field(source.name, "zenModeInteractor")
    private val repository = m.field("com.android.systemui.statusbar.policy.domain.interactor.ZenModeInteractor", "zenModeRepository")
    private val repositoryType = m.type("com.android.settingslib.notification.data.repository.ZenModeRepositoryImpl")
    private val backend = m.field(repositoryType.name, "backend", backendName)
    private val manager = m.field(backendName, "mNotificationManager", "android.app.NotificationManager")
    private val current = m.method("android.app.NotificationManager", "getZenModeConfig", configName)
    private val configUser = m.field(configName, "user", "int")
    private val identifier = m.method("android.os.UserHandle", "getIdentifier", "int")
    private val originalManual = m.optional(backendName, "getManualDndMode", zenName, configName)
    private val manual = if (originalManual == null) ManualModel(m) else null

    data class Captured(val config: Any, val backend: Any, val user: Any, val userId: Int)

    fun capture(source: Any, user: Any): Captured {
        val userId = identifier.call(user) as Int
        if (userId < 0) throw CapabilityUnavailable("模式磁贴用户身份未确定")
        val owner = repository.get(zenInteractor.get(source))
        if (!repositoryType.isInstance(owner)) throw CapabilityUnavailable("模式磁贴仓库契约未匹配")
        val original = requireNotNull(backend.get(owner))
        val snapshot = current.call(manager.get(original))
            ?: throw CapabilityUnavailable("模式磁贴未返回当前配置")
        if (configUser.getInt(snapshot) != userId) throw CapabilityUnavailable("勿扰服务配置仍属于其他用户")
        return Captured(snapshot, original, user, userId)
    }

    fun manual(snapshot: Captured): Any = (if (originalManual != null)
        originalManual.call(snapshot.backend, snapshot.config)
        else requireNotNull(manual).read(snapshot.backend, snapshot.config))
        ?: throw CapabilityUnavailable("勿扰磁贴未返回当前模式")

    /** The reviewed R8 sample inlines getManualDndMode into getModes. Keep its exact builder fields. */
    private class ManualModel(m: SystemBarMembers) {
        private val configName = "android.service.notification.ZenModeConfig"
        private val ruleName = "$configName\$ZenRule"
        private val zenName = "com.android.settingslib.notification.modes.ZenMode"
        private val automaticName = "android.app.AutomaticZenRule"
        private val builderName = "$automaticName\$Builder"
        private val manual = m.field(configName, "manualRule", ruleName)
        private val active = m.method(configName, "isManualActive", "boolean")
        private val condition = m.field(ruleName, "conditionId", "android.net.Uri")
        private val zenMode = m.field(ruleName, "zenMode", "int")
        private val policy = m.field(ruleName, "zenPolicy", "android.service.notification.ZenPolicy")
        private val effects = m.field(ruleName, "zenDeviceEffects", "android.service.notification.ZenDeviceEffects")
        private val context = m.field("com.android.settingslib.notification.modes.ZenModesBackend", "mContext", "android.content.Context")
        private val resources = m.method("android.content.Context", "getResources", "android.content.res.Resources")
        private val packageName = m.method("android.content.Context", "getPackageName", "java.lang.String")
        private val resourceId = m.method("android.content.res.Resources", "getIdentifier", "int", "java.lang.String", "java.lang.String", "java.lang.String")
        private val string = m.method("android.content.Context", "getString", "java.lang.String", "int")
        private val filter = m.method("android.app.NotificationManager", "zenModeToInterruptionFilter", "int", "int")
        private val builder = m.type(builderName).getDeclaredConstructor(String::class.java, m.type("android.net.Uri"))
        private val setPackage = m.method(builderName, "setPackage", builderName, "java.lang.String")
        private val setType = m.method(builderName, "setType", builderName, "int")
        private val setPolicy = m.method(builderName, "setZenPolicy", builderName, "android.service.notification.ZenPolicy")
        private val setEffects = m.method(builderName, "setDeviceEffects", builderName, "android.service.notification.ZenDeviceEffects")
        private val setManual = m.method(builderName, "setManualInvocationAllowed", builderName, "boolean")
        private val setActivity = m.method(builderName, "setConfigurationActivity", builderName, "android.content.ComponentName")
        private val setFilter = m.method(builderName, "setInterruptionFilter", builderName, "int")
        private val build = m.method(builderName, "build", automaticName)
        private val factory = m.optional(zenName, "manualDndMode", zenName, automaticName, "boolean")
        private val constructor = if (factory == null) m.type(zenName).getDeclaredConstructor(String::class.java,
            m.type(automaticName), m.type("$zenName\$Kind"), m.type("$zenName\$Status"), m.type("java.time.Instant")) else null
        private val kind = if (factory == null) m.field("$zenName\$Kind", "MANUAL_DND").get(null) else null
        private val on = if (factory == null) m.field("$zenName\$Status", "ENABLED_AND_ACTIVE").get(null) else null
        private val off = if (factory == null) m.field("$zenName\$Status", "ENABLED").get(null) else null
        private val lastActivation = if (factory == null) m.field(ruleName, "lastManualActivation", "java.time.Instant") else null

        fun read(backend: Any, snapshot: Any): Any? {
            val rule = manual.get(snapshot) ?: throw CapabilityUnavailable("勿扰配置缺少手动模式")
            val isActive = active.call(snapshot) as Boolean
            val originalContext = requireNotNull(context.get(backend))
            val id = resourceId.call(resources.call(originalContext), "zen_mode_do_not_disturb_name", "string", packageName.call(originalContext)) as Int
            if (id == 0) throw CapabilityUnavailable("勿扰模式名称资源未匹配")
            val value = builder.newInstance(string.call(originalContext, id), condition.get(rule))
            setPackage.call(value, "android"); setType.call(value, 0)
            setPolicy.call(value, policy.get(rule)); setEffects.call(value, effects.get(rule))
            setManual.call(value, true); setActivity.call(value, null)
            setFilter.call(value, if (isActive) filter.call(null, zenMode.getInt(rule)) else 2)
            val automatic = requireNotNull(build.call(value))
            return if (factory != null) factory.call(null, automatic, isActive)
                else constructor!!.newInstance("MANUAL_RULE", automatic, kind, if (isActive) on else off, lastActivation!!.get(rule))
        }
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
