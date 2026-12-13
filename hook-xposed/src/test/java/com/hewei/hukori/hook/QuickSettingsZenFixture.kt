package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import java.time.Instant

internal class QuickSettingsZenFixture(val optimized: Boolean) {
    val loader = QuickSettingsFixtureLoader()
    private val zen = "com.android.settingslib.notification.modes.ZenMode"
    private val config = "android.service.notification.ZenModeConfig"
    private val automatic = "android.app.AutomaticZenRule"
    private val backendName = "com.android.settingslib.notification.modes.ZenModesBackend"
    val sourceName = "com.android.systemui.qs.tiles.impl.modes.domain.interactor.ModesDndTileDataInteractor"
    val source: Any
    val context: Any
    val userContext: Any
    val user: Any
    val snapshot: Any
    val rule: Any
    val manager: Any
    val resources: Any
    val reader: QuickSettingsDndTileSource
    var resourceRead: (String) -> Any? = { resourcesValue }
    private var resourcesValue: Any? = null
    val automaticRules = linkedMapOf<String, Any>()
    var reads = 0
    var query: () -> Any? = { error("Fixture is not initialized") }
    var lastMode: Any? = null
    var descriptionUser: Int? = null
    var description: String? = "until 10:30"
    private fun desc(name: String) = "L${name.replace('.', '/')};"
    fun instance(name: String): Any = loader.loadClass(name).getConstructor().newInstance()
    fun get(value: Any, field: String): Any? = value.javaClass.getField(field).get(value)
    fun put(value: Any, field: String, content: Any?) = value.javaClass.getField(field).set(value, content)
    private fun constructor(fields: List<Pair<String, String>>): MethodVisitor.(String) -> Unit = { name ->
        visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        var index = 1
        fields.forEach { (field, type) ->
            visitVarInsn(ALOAD, 0); visitVarInsn(Type.getType(type).getOpcode(ILOAD), index)
            visitFieldInsn(PUTFIELD, name, field, type); index += Type.getType(type).size
        }
        visitInsn(RETURN)
    }
    init {
        // All referenced platform field types precede reflective access to their owners.
        for (n in listOf("android.net.Uri", "android.content.ComponentName", "android.service.notification.ZenPolicy",
            "android.service.notification.ZenDeviceEffects")) loader.define(n, emptyMap())
        val resourcesName = "android.content.res.Resources"
        loader.define(resourcesName, mapOf("id" to "I"), mapOf("getIdentifier(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I" to "id"))
        val packagesName = "android.content.pm.PackageManager"
        loader.define("$packagesName\$NameNotFoundException", emptyMap(), superName = "java/lang/Exception")
        loader.define(packagesName, mapOf("read" to "Lkotlin/jvm/functions/Function1;"), methods = mapOf(
            "getResourcesForApplication(Ljava/lang/String;)${desc(resourcesName)}" to { name ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 1)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitTypeInsn(CHECKCAST, resourcesName.replace('.', '/')); visitInsn(ARETURN)
            }))
        loader.define("android.os.UserHandle", mapOf("id" to "I"), mapOf("getIdentifier()I" to "id"))
        val contextName = "android.content.Context"
        loader.define(contextName, mapOf("id" to "I", "resources" to desc(resourcesName), "pkg" to "Ljava/lang/String;",
            "label" to "Ljava/lang/String;", "packages" to desc(packagesName), "userContext" to desc(contextName)), mapOf("getUserId()I" to "id",
            "getResources()${desc(resourcesName)}" to "resources", "getPackageManager()${desc(packagesName)}" to "packages", "getPackageName()Ljava/lang/String;" to "pkg",
            "getString(I)Ljava/lang/String;" to "label", "createContextAsUser(Landroid/os/UserHandle;I)Landroid/content/Context;" to "userContext"))
        resources = instance(resourcesName); resourcesValue = resources; put(resources, "id", 42)
        val packages = instance(packagesName); put(packages, "read", { pkg: String -> resourceRead(pkg) })
        context = instance(contextName); userContext = instance(contextName)
        for (c in listOf(context, userContext)) {
            put(c, "resources", resources); put(c, "packages", packages); put(c, "pkg", "com.android.systemui"); put(c, "label", "Do not disturb")
            put(c, "userContext", userContext)
        }
        put(context, "id", 0); put(userContext, "id", 10)
        user = instance("android.os.UserHandle"); put(user, "id", 10)
        val ruleName = "$config\$ZenRule"
        loader.define(ruleName, mapOf("conditionId" to "Landroid/net/Uri;", "zenMode" to "I",
            "zenPolicy" to "Landroid/service/notification/ZenPolicy;", "zenDeviceEffects" to "Landroid/service/notification/ZenDeviceEffects;",
            "lastManualActivation" to "Ljava/time/Instant;", "name" to "Ljava/lang/String;", "pkg" to "Ljava/lang/String;",
            "iconResName" to "Ljava/lang/String;", "id" to "Ljava/lang/String;", "enabled" to "Z", "disabledOrigin" to "I", "active" to "Z",
            "allowManualInvocation" to "Z", "creationTime" to "J", "type" to "I", "component" to "Landroid/content/ComponentName;",
            "configurationActivity" to "Landroid/content/ComponentName;", "triggerDescription" to "Ljava/lang/String;"), mapOf("isActive()Z" to "active"))
        loader.define(config, mapOf("user" to "I", "manualRule" to desc(ruleName), "active" to "Z", "automaticRules" to "Ljava/util/Map;"),
            mapOf("isManualActive()Z" to "active"), methods = mapOf("isImplicitRuleId(Ljava/lang/String;)Z" to { _ ->
                visitVarInsn(ALOAD, 0); visitLdcInsn("implicit:"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "startsWith", "(Ljava/lang/String;)Z", false); visitInsn(IRETURN)
            }), staticMethods = setOf("isImplicitRuleId"))
        rule = instance(ruleName); put(rule, "conditionId", instance("android.net.Uri")); put(rule, "zenMode", 3)
        put(rule, "zenPolicy", instance("android.service.notification.ZenPolicy"))
        put(rule, "zenDeviceEffects", instance("android.service.notification.ZenDeviceEffects"))
        put(rule, "lastManualActivation", Instant.ofEpochSecond(123))
        snapshot = instance(config); put(snapshot, "user", 10); put(snapshot, "manualRule", rule); put(snapshot, "automaticRules", automaticRules)
        query = { snapshot }
        val ruleFields = linkedMapOf("name" to "Ljava/lang/String;", "conditionId" to "Landroid/net/Uri;", "pkg" to "Ljava/lang/String;",
            "type" to "I", "policy" to "Landroid/service/notification/ZenPolicy;", "effects" to "Landroid/service/notification/ZenDeviceEffects;",
            "manual" to "Z", "activity" to "Landroid/content/ComponentName;", "filter" to "I", "creation" to "J", "icon" to "I",
            "enabled" to "Z", "owner" to "Landroid/content/ComponentName;", "trigger" to "Ljava/lang/String;")
        loader.define(automatic, ruleFields)
        val builderName = "$automatic\$Builder"
        val builderMethods = linkedMapOf<String, MethodVisitor.(String) -> Unit>()
        builderMethods["<init>(Ljava/lang/String;Landroid/net/Uri;)V"] = constructor(ruleFields.entries.take(2).map { it.key to it.value })
        for ((method, field) in mapOf("setPackage" to "pkg", "setType" to "type", "setZenPolicy" to "policy", "setDeviceEffects" to "effects",
            "setManualInvocationAllowed" to "manual", "setConfigurationActivity" to "activity", "setInterruptionFilter" to "filter",
            "setCreationTime" to "creation", "setIconResId" to "icon", "setEnabled" to "enabled", "setOwner" to "owner", "setTriggerDescription" to "trigger")) {
            val type = ruleFields.getValue(field)
            builderMethods["$method($type)${desc(builderName)}"] = { name ->
                visitVarInsn(ALOAD, 0); visitVarInsn(Type.getType(type).getOpcode(ILOAD), 1); visitFieldInsn(PUTFIELD, name, field, type)
                visitVarInsn(ALOAD, 0); visitInsn(ARETURN)
            }
        }
        builderMethods["build()${desc(automatic)}"] = { name ->
            val target = automatic.replace('.', '/')
            visitTypeInsn(NEW, target); visitInsn(DUP); visitMethodInsn(INVOKESPECIAL, target, "<init>", "()V", false); visitVarInsn(ASTORE, 1)
            ruleFields.forEach { (field, type) ->
                visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, field, type); visitFieldInsn(PUTFIELD, target, field, type)
            }
            visitVarInsn(ALOAD, 1); visitInsn(ARETURN)
        }
        loader.define(builderName, ruleFields, methods = builderMethods)
        val managerName = "android.app.NotificationManager"
        loader.define(managerName, mapOf("read" to "Lkotlin/jvm/functions/Function0;"), methods = mapOf(
            "getZenModeConfig()${desc(config)}" to { name ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function0;")
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                visitTypeInsn(CHECKCAST, config.replace('.', '/')); visitInsn(ARETURN)
            }, "zenModeToInterruptionFilter(I)I" to { _ -> visitVarInsn(ILOAD, 0); visitIntInsn(BIPUSH, 10); visitInsn(IADD); visitInsn(IRETURN) }
        ), staticMethods = setOf("zenModeToInterruptionFilter"))
        manager = instance(managerName); put(manager, "read", { reads++; query() })
        for ((type, constants) in mapOf("Kind" to listOf("MANUAL_DND", "NORMAL", "IMPLICIT"), "Status" to listOf("ENABLED", "ENABLED_AND_ACTIVE", "DISABLED_BY_USER", "DISABLED_BY_OTHER"))) {
            val name = "$zen\$$type"
            val c = loader.define(name, constants.associateWith { desc(name) }, staticFields = constants.toSet())
            for (f in constants) c.getField(f).set(null, instance(name))
        }
        val zenFields = linkedMapOf("id" to "Ljava/lang/String;", "rule" to desc(automatic), "kind" to desc("$zen\$Kind"),
            "status" to desc("$zen\$Status"), "last" to "Ljava/time/Instant;", "active" to "Z", "raw" to desc(ruleName),
            "PRIORITIZING_COMPARATOR" to "Ljava/util/Comparator;")
        loader.define(zen, zenFields, getters = if (optimized) emptyMap() else mapOf("isActive()Z" to "active"),
            methods = if (!optimized) mapOf("<init>(Ljava/lang/String;${desc(automatic)}${desc(ruleName)})V" to
                constructor(listOf("id" to "Ljava/lang/String;", "rule" to desc(automatic), "raw" to desc(ruleName)))) else mapOf(
                "<init>(Ljava/lang/String;${desc(automatic)}${desc("$zen\$Kind")}${desc("$zen\$Status")}Ljava/time/Instant;)V" to constructor(zenFields.entries.take(5).map { it.key to it.value }),
                "isActive()Z" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "status", desc("$zen\$Status"))
                    visitFieldInsn(GETSTATIC, ("$zen\$Status").replace('.', '/'), "ENABLED_AND_ACTIVE", desc("$zen\$Status"))
                    visitMethodInsn(INVOKESTATIC, "java/util/Objects", "equals", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false); visitInsn(IRETURN)
                }), staticFields = setOf("PRIORITIZING_COMPARATOR"))
        loader.loadClass(zen).getField("PRIORITIZING_COMPARATOR").set(null, Comparator<Any> { left, right ->
            (get(left, "id") as String).compareTo(get(right, "id") as String)
        })
        loader.define(backendName, mapOf("mContext" to desc(contextName), "mNotificationManager" to desc(managerName), "manual" to "Lkotlin/jvm/functions/Function1;"),
            methods = if (optimized) emptyMap() else mapOf("getManualDndMode(${desc(config)})${desc(zen)}" to { name ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "manual", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 1)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitTypeInsn(CHECKCAST, zen.replace('.', '/')); visitInsn(ARETURN)
            }))
        val backend = instance(backendName); put(backend, "mContext", context); put(backend, "mNotificationManager", manager)
        put(backend, "manual", { captured: Any -> assertSame(snapshot, captured); instance(zen).also {
            put(it, "id", "MANUAL_RULE"); put(it, "active", get(captured, "active"))
        } })
        val repoName = "com.android.settingslib.notification.data.repository.ZenModeRepositoryImpl"
        loader.define(repoName, mapOf("backend" to desc(backendName)))
        val repo = instance(repoName); put(repo, "backend", backend)
        val interactorName = "com.android.systemui.statusbar.policy.domain.interactor.ZenModeInteractor"
        loader.define("com.android.systemui.statusbar.policy.domain.model.ActiveZenModes", mapOf("payload" to "Ljava/lang/Object;"))
        loader.define("com.android.systemui.qs.tiles.impl.modes.domain.model.ModesTileModel", mapOf("payload" to "Ljava/lang/Object;"))
        loader.define(interactorName, mapOf("zenModeRepository" to desc(repoName), "activeBuilder" to "Lkotlin/jvm/functions/Function2;"), methods = mapOf(
            "buildActiveZenModes(Ljava/util/List;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" to { name ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "activeBuilder", "Lkotlin/jvm/functions/Function2;")
                visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 2)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true); visitInsn(ARETURN)
            }))
        val interactor = instance(interactorName); put(interactor, "zenModeRepository", repo)
        val descriptionsName = "com.android.settingslib.notification.modes.ZenModeDescriptions"
        val descriptionsType = loader.define(descriptionsName, mapOf("mContext" to desc(contextName), "describe" to "Lkotlin/jvm/functions/Function2;"),
            methods = mapOf("<init>(${desc(contextName)})V" to constructor(listOf("mContext" to desc(contextName))),
                "getTriggerDescription(${desc(zen)})Ljava/lang/String;" to { name ->
                    visitFieldInsn(GETSTATIC, name, "describe", "Lkotlin/jvm/functions/Function2;")
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "mContext", desc(contextName)); visitVarInsn(ALOAD, 1)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/String"); visitInsn(ARETURN)
                }), staticFields = setOf("describe"))
        descriptionsType.getField("describe").set(null, { c: Any, mode: Any -> descriptionUser = get(c, "id") as Int; lastMode = mode; description })
        val descriptions = descriptionsType.getConstructor(loader.loadClass(contextName)).newInstance(context)
        loader.define(sourceName, mapOf("zenModeInteractor" to desc(interactorName), "zenModeDescriptions" to desc(descriptionsName)))
        source = instance(sourceName); put(source, "zenModeInteractor", interactor); put(source, "zenModeDescriptions", descriptions)
        val modelName = "com.android.systemui.qs.tiles.impl.modes.domain.model.ModesDndTileModel"
        loader.define(modelName, mapOf("isActivated" to "Z", "extraStatus" to "Ljava/lang/String;"), methods = if (optimized) emptyMap()
            else mapOf("<init>(ZLjava/lang/String;)V" to constructor(listOf("isActivated" to "Z", "extraStatus" to "Ljava/lang/String;"))))
        reader = QuickSettingsDndTileSource(SystemBarMembers(loader), loader.loadClass(sourceName))
    }
    fun read() = reader.read(source, user)
}
