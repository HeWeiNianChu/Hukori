package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** A finite original-model flow built from a current config, not the repository's shared replay. */
internal class QuickSettingsModesTileSource(m: SystemBarMembers, source: Class<*>) {
    private val snapshots = QuickSettingsZenSnapshot(m, source)
    private val automatic = AutomaticModels(m)
    private val recent = m.optionalField(source.name, "recentlyDeactivatedModeIds")
    private val state = m.type("kotlinx.coroutines.flow.StateFlow")
    private val value = m.method(state.name, "getValue", "java.lang.Object")
    private val flowName = "kotlinx.coroutines.flow.Flow"
    private val flowOf = m.optional("kotlinx.coroutines.flow.FlowKt", "flowOf", flowName, "java.lang.Object")
        ?: m.method("kotlinx.coroutines.flow.FlowKt", "flowOf",
            "kotlinx.coroutines.flow.FlowKt__BuildersKt\$flowOf\$\$inlined\$unsafeFlow\$2", "java.lang.Object")
    // The checked R8 sample narrows buildTileData's continuation to ContinuationImpl.
    // Its own suspend lambda supplies that exact continuation and preserves suspend/exit semantics.
    private val transform = if (recent != null) m.type("${source.name}\$tileData\$1")
        .getDeclaredConstructor(source, m.type("kotlin.coroutines.Continuation")).apply { isAccessible = true } else null
    private val older = if (recent == null) OlderModels(m, source) else null
    private val combine = m.optional("kotlinx.coroutines.flow.FlowKt", "combine", flowName,
        flowName, flowName, "kotlin.jvm.functions.Function3")
        ?: m.optional("kotlinx.coroutines.flow.FlowKt", "flowCombine", flowName,
            flowName, flowName, "kotlin.jvm.functions.Function3")
        ?: m.method("kotlinx.coroutines.flow.FlowKt", "flowCombine",
            "kotlinx.coroutines.flow.FlowKt__ZipKt\$combine\$\$inlined\$unsafeFlow\$1",
            flowName, flowName, "kotlin.jvm.functions.Function3")

    fun flow(source: Any, user: Any): Any {
        val captured = snapshots.capture(source, user)
        val modes = automatic.read(captured, snapshots.manual(captured))
        val original: Any
        val extra: Any
        if (recent != null) {
            // Authoritative local interaction state, not a cached service result. Preserve the
            // actual IDs used to choose the quick mode after a mode was deactivated.
            val local = recent.get(source)
            if (!state.isInstance(local)) throw CapabilityUnavailable("模式磁贴最近关闭状态契约未匹配")
            val ids = value.call(local) as? List<*>
                ?: throw CapabilityUnavailable("模式磁贴未返回最近关闭模式")
            if (ids.size > MAX_MODES || ids.any { it !is String })
                throw CapabilityUnavailable("模式磁贴最近关闭模式数据超出契约")
            extra = ids.toList()
            original = requireNotNull(transform).newInstance(source, null)
        } else {
            // The older layout has no recent-mode state. Its two original model builders are
            // composed inside the same owned coroutine; the second finite input is only a token.
            val selected = requireNotNull(older)
            extra = selected.unit
            original = selected.transform(source)
        }
        return combine.call(null, flowOf.call(null, modes), flowOf.call(null, extra), original)
            ?: throw CapabilityUnavailable("模式磁贴未返回原模型数据流")
    }

    /** AOSP16 r1: the active-mode builder suspends for its icon, then the tile builder is local. */
    private class OlderModels(m: SystemBarMembers, source: Class<*>) {
        private val interactorName = "com.android.systemui.statusbar.policy.domain.interactor.ZenModeInteractor"
        private val interactor = m.field(source.name, "zenModeInteractor", interactorName)
        private val activeName = "com.android.systemui.statusbar.policy.domain.model.ActiveZenModes"
        private val active = m.method(interactorName, "buildActiveZenModes", "java.lang.Object", "java.util.List", "kotlin.coroutines.Continuation")
        private val model = m.method(source.name, "buildTileData", "com.android.systemui.qs.tiles.impl.modes.domain.model.ModesTileModel", activeName)
        private val function3 = m.type("kotlin.jvm.functions.Function3")
        private val continuation = m.type("kotlin.coroutines.Continuation")
        private val context = m.method(continuation.name, "getContext", "kotlin.coroutines.CoroutineContext")
        private val resume = m.method(continuation.name, "resumeWith", "void", "java.lang.Object")
        private val throwFailure = m.method("kotlin.ResultKt", "throwOnFailure", "void", "java.lang.Object")
        private val failure = m.optional("kotlin.ResultKt", "createFailure", "java.lang.Object", "java.lang.Throwable")
            ?: m.method("kotlin.ResultKt", "createFailure", "kotlin.Result\$Failure", "java.lang.Throwable")
        private val suspended = m.field("kotlin.coroutines.intrinsics.CoroutineSingletons", "COROUTINE_SUSPENDED").get(null)
        val unit: Any = requireNotNull(m.field("kotlin.Unit", "INSTANCE").get(null))

        fun transform(source: Any): Any = proxy(function3) { method, args ->
            check(method.name == "invoke")
            val completion = requireNotNull(args[2])
            val forwarded = proxy(continuation) { called, values ->
                when (called.name) {
                    "getContext" -> context.call(completion)
                    "resumeWith" -> {
                        val result = try {
                            throwFailure.call(null, values[0])
                            model.call(source, values[0])
                        } catch (error: Throwable) { failure.call(null, error) }
                        resume.call(completion, result)
                        unit
                    }
                    else -> error("Unexpected mode continuation member: ${called.name}")
                }
            }
            val result = active.call(interactor.get(source), args[0], forwarded)
            if (result === suspended) result else model.call(source, result)
        }
        private fun proxy(type: Class<*>, body: (Method, Array<out Any?>) -> Any?): Any =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { value, method, args ->
                if (method.declaringClass == Any::class.java) when (method.name) {
                    "equals" -> value === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(value)
                    else -> "HukoriModes${type.simpleName}"
                } else body(method, args ?: emptyArray())
            }
    }

    /** Equivalent to ZenModeHelper.zenRuleToAutomaticZenRule over the same captured config. */
    private class AutomaticModels(m: SystemBarMembers) {
        private val configName = "android.service.notification.ZenModeConfig"
        private val ruleName = "$configName\$ZenRule"
        private val zenName = "com.android.settingslib.notification.modes.ZenMode"
        private val automaticName = "android.app.AutomaticZenRule"
        private val builderName = "$automaticName\$Builder"
        private val rules = m.field(configName, "automaticRules")
        private val ruleType = m.type(ruleName)
        private val name = m.field(ruleName, "name", "java.lang.String")
        private val condition = m.field(ruleName, "conditionId", "android.net.Uri")
        private val packageName = m.field(ruleName, "pkg", "java.lang.String")
        private val iconName = m.field(ruleName, "iconResName", "java.lang.String")
        private val ruleId = m.field(ruleName, "id", "java.lang.String")
        private val enabled = m.field(ruleName, "enabled", "boolean")
        private val disabledOrigin = m.field(ruleName, "disabledOrigin", "int")
        private val active = m.method(ruleName, "isActive", "boolean")
        private val implicit = m.method(configName, "isImplicitRuleId", "boolean", "java.lang.String")
        private val builder = m.type(builderName).getDeclaredConstructor(String::class.java, m.type("android.net.Uri"))
        private val fields = listOf(
            Triple("allowManualInvocation", "boolean", "setManualInvocationAllowed"),
            Triple("pkg", "java.lang.String", "setPackage"),
            Triple("creationTime", "long", "setCreationTime"),
            Triple("type", "int", "setType"),
            Triple("zenPolicy", "android.service.notification.ZenPolicy", "setZenPolicy"),
            Triple("zenDeviceEffects", "android.service.notification.ZenDeviceEffects", "setDeviceEffects"),
            Triple("enabled", "boolean", "setEnabled"),
            Triple("component", "android.content.ComponentName", "setOwner"),
            Triple("configurationActivity", "android.content.ComponentName", "setConfigurationActivity"),
            Triple("triggerDescription", "java.lang.String", "setTriggerDescription"),
        ).map { (field, type, setter) -> m.field(ruleName, field, type) to m.method(builderName, setter, builderName, type) }
        private val zenMode = m.field(ruleName, "zenMode", "int")
        private val filter = m.method("android.app.NotificationManager", "zenModeToInterruptionFilter", "int", "int")
        private val setFilter = m.method(builderName, "setInterruptionFilter", builderName, "int")
        private val setIcon = m.method(builderName, "setIconResId", builderName, "int")
        private val build = m.method(builderName, "build", automaticName)
        private val context = m.field("com.android.settingslib.notification.modes.ZenModesBackend", "mContext", "android.content.Context")
        private val contextUser = m.method("android.content.Context", "getUserId", "int")
        private val asUser = m.method("android.content.Context", "createContextAsUser", "android.content.Context", "android.os.UserHandle", "int")
        private val packages = m.method("android.content.Context", "getPackageManager", "android.content.pm.PackageManager")
        private val resources = m.method("android.content.pm.PackageManager", "getResourcesForApplication", "android.content.res.Resources", "java.lang.String")
        private val identifier = m.method("android.content.res.Resources", "getIdentifier", "int", "java.lang.String", "java.lang.String", "java.lang.String")
        private val notFound = m.type("android.content.pm.PackageManager\$NameNotFoundException")
        private val ordinary = try { m.type(zenName).getDeclaredConstructor(String::class.java, m.type(automaticName), ruleType).apply { isAccessible = true } }
            catch (_: NoSuchMethodException) { null }
        private val optimized = if (ordinary == null) m.type(zenName).getDeclaredConstructor(String::class.java,
            m.type(automaticName), m.type("$zenName\$Kind"), m.type("$zenName\$Status"), m.type("java.time.Instant")) else null
        private val last = if (ordinary == null) m.field(ruleName, "lastManualActivation", "java.time.Instant") else null
        private val kinds = if (ordinary == null) listOf("NORMAL", "IMPLICIT").associateWith { m.field("$zenName\$Kind", it).get(null) } else emptyMap()
        private val statuses = if (ordinary == null) listOf("ENABLED", "ENABLED_AND_ACTIVE", "DISABLED_BY_USER", "DISABLED_BY_OTHER")
            .associateWith { m.field("$zenName\$Status", it).get(null) } else emptyMap()
        private val comparator = m.field(zenName, "PRIORITIZING_COMPARATOR", "java.util.Comparator")

        fun read(snapshot: QuickSettingsZenSnapshot.Captured, manual: Any): List<Any> {
            val values = rules.get(snapshot.config) as? Map<*, *>
                ?: throw CapabilityUnavailable("模式磁贴未返回自动模式配置")
            if (values.size >= MAX_MODES) throw CapabilityUnavailable("模式磁贴配置数量超出读取预算")
            val original = requireNotNull(context.get(snapshot.backend))
            val selected = if (contextUser.call(original) == snapshot.userId) original
                else asUser.call(original, snapshot.user, 0)
                    ?: throw CapabilityUnavailable("模式磁贴未取得目标用户上下文")
            if (contextUser.call(selected) != snapshot.userId) throw CapabilityUnavailable("模式磁贴资源上下文用户不匹配")
            val manager = requireNotNull(packages.call(selected))
            val modes = ArrayList<Any>(values.size + 1).apply { add(manual) }
            for ((key, raw) in values) {
                if (key !is String || key == "MANUAL_RULE" || !ruleType.isInstance(raw))
                    throw CapabilityUnavailable("模式磁贴自动模式身份不完整")
                val rule = requireNotNull(raw)
                if (ruleId.get(rule) != key) throw CapabilityUnavailable("模式磁贴自动模式ID不一致")
                val converted = builder.newInstance(name.get(rule), condition.get(rule))
                for ((field, setter) in fields) setter.call(converted, field.get(rule))
                setFilter.call(converted, filter.call(null, zenMode.getInt(rule)))
                val icon = iconName.get(rule) as String?
                val iconId = if (icon.isNullOrEmpty()) 0 else try {
                    identifier.call(resources.call(manager, packageName.get(rule)), icon, null, null) as Int
                } catch (error: Throwable) {
                    if (!notFound.isInstance(error)) throw error
                    0 // Same missing-package fallback as the original service conversion.
                }
                setIcon.call(converted, iconId)
                val publicRule = build.call(converted)
                    ?: throw CapabilityUnavailable("模式磁贴自动模式转换失败")
                val mode = if (ordinary != null) ordinary.newInstance(key, publicRule, rule) else {
                    val status = if (!enabled.getBoolean(rule)) {
                        if (disabledOrigin.getInt(rule) == 3) "DISABLED_BY_USER" else "DISABLED_BY_OTHER"
                    } else if (active.call(rule) as Boolean) "ENABLED_AND_ACTIVE" else "ENABLED"
                    val kind = if (implicit.call(null, key) as Boolean) "IMPLICIT" else "NORMAL"
                    optimized!!.newInstance(key, publicRule, kinds.getValue(kind), statuses.getValue(status), last!!.get(rule))
                }
                modes.add(mode)
            }
            @Suppress("UNCHECKED_CAST")
            val order = comparator.get(null) as? Comparator<Any>
                ?: throw CapabilityUnavailable("模式磁贴原排序契约未匹配")
            return modes.sortedWith(order)
        }
    }
    private companion object { const val MAX_MODES = 4096 }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
