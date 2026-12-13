package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable enum class AppInfoTarget { PACKAGE_NAME, APP_NAME, FOREGROUND }
@Serializable enum class AppInfoFieldGroup(val title: String, val keys: List<String>, val dynamic: Boolean = false) {
    BASIC("基础信息", listOf("packageName", "appLabel", "userId", "uid", "appId", "versionCode", "versionName", "enabled", "systemApp", "updatedSystemApp", "minSdk", "targetSdk", "firstInstallTime", "lastUpdateTime", "sourceDir", "splitSourceDirs", "dataDir", "deviceProtectedDataDir", "nativeLibraryDir")),
    INSTALL_SOURCE("安装来源", listOf("installSource")),
    STATE("运行 / 前台状态", listOf("isRunning", "isForeground"), true),
    PROCESSES("进程", listOf("processes"), true),
    COMPONENTS("组件", listOf("activities", "services", "receivers", "providers")),
    PERMISSIONS("权限", listOf("requestedPermissions", "declaredPermissions"), true),
    SIGNATURES("签名摘要", listOf("signatures")),
    ICON("图标 URI", listOf("iconUri", "iconLifetime"), true),
    STORAGE("应用 / 数据 / 缓存空间", listOf("storage"), true),
}
@Serializable data class AppInfoSpec(
    val version: Int = 1,
    val target: AppInfoTarget = AppInfoTarget.PACKAGE_NAME,
    val query: String = "",
    /** CURRENT is resolved once at action admission. */
    val userId: String = "CURRENT",
    val displayId: String = "0",
    val groups: Set<AppInfoFieldGroup> = setOf(AppInfoFieldGroup.BASIC),
)

object AppInfoAction {
    const val PROVIDER = "system.app.info"
    const val MIN_RUNTIME_VERSION = 62
    const val MAX_PAYLOAD_BYTES = 16384
    const val MAX_PACKAGES = 16384
    const val MAX_COMPONENTS = 8192
    const val MAX_RESULT_BYTES = 1024 * 1024
    val definition = CapabilityDefinition(id = "builtin.$PROVIDER", kind = CapabilityKind.ACTION, name = "获取 App 信息",
        description = "按包名、精确名称或前台应用查询；可选完整字段，高开销信息仅按需读取。",
        category = "应用", keywords = listOf("应用", "包名", "名称", "App", "信息", "版本", "权限", "签名"), icon = "material:Info",
        parameters = listOf(ParameterField("appInfo", "应用信息配置", defaultValue = JsonPrimitive(Wire.json.encodeToString(AppInfoSpec())))),
        script = ScriptNode(provider = PROVIDER), createdAt = 0)
    fun providerOf(node: ScriptNode): String = node.provider.takeIf { it == PROVIDER }
        ?: node.component?.id?.takeIf { it == "builtin.$PROVIDER" }?.removePrefix("builtin.").orEmpty()
    fun parse(node: ScriptNode): AppInfoSpec {
        val values = node.configuration + node.component?.arguments.orEmpty() + node.boundParameters
        require(values.keys.all { it == "appInfo" }) { "未知应用信息参数" }
        val raw = values["appInfo"] ?: return AppInfoSpec()
        val text = if(raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        require(text.toByteArray().size <= MAX_PAYLOAD_BYTES) { "应用信息配置过大" }
        DictionaryValues.checkJsonDepth(text, 6)
        return Wire.json.decodeFromString(text)
    }
    fun configuration(spec: AppInfoSpec) = mapOf("appInfo" to JsonPrimitive(Wire.json.encodeToString(spec)))
    fun withSpec(node: ScriptNode, spec: AppInfoSpec): ScriptNode {
        val config = configuration(spec)
        return if(node.component != null) node.copy(component = node.component.copy(arguments = node.component.arguments + config), boundParameters = node.boundParameters - "appInfo")
        else node.copy(configuration = node.configuration + config, boundParameters = node.boundParameters - "appInfo")
    }
    /** A picker enumerates its own Android user, so selection must bind that identity as well. */
    fun selectedApplication(spec: AppInfoSpec, packageName: String, userId: Int): AppInfoSpec {
        require(ApplicationActions.validPackage(packageName)) { "请选择有效包名" }
        require(userId >= 0) { "应用选择用户无效" }
        return spec.copy(target = AppInfoTarget.PACKAGE_NAME, query = packageName, userId = userId.toString())
    }
    fun validate(spec: AppInfoSpec, deferred: Boolean = false, template: Boolean = false) {
        require(spec.version == 1) { "未知应用信息配置版本" }
        require(spec.query.length <= 4096 && spec.userId.length <= 1024 && spec.displayId.length <= 1024) { "应用信息参数过长" }
        require(spec.groups.isNotEmpty()) { "请至少选择一组输出字段" }
        fun isDeferred(value: String) = deferred && InputReferences.mayDeferValidation(value)
        if(spec.target != AppInfoTarget.FOREGROUND && !template && !isDeferred(spec.query)) {
            require(spec.query.isNotBlank()) { "请填写包名或应用名称" }
            if(spec.target == AppInfoTarget.PACKAGE_NAME) require(ApplicationActions.validPackage(spec.query)) { "请填写有效包名" }
        }
        if(spec.userId != "CURRENT" && ApplicationProfileKey.parse(spec.userId) == null && !isDeferred(spec.userId)) require(spec.userId.toIntOrNull()?.let { it >= 0 } == true) { "用户 ID 需要 CURRENT 或非负整数" }
        if(!isDeferred(spec.displayId)) require(spec.displayId.toIntOrNull()?.let { it >= 0 } == true) { "显示屏 ID 需要非负整数" }
    }
    fun plan(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val spec = parse(node).also { validate(it, deferred, template) }
        return SystemControlPlan(PROVIDER, node.id, mapOf("appInfo" to Wire.json.encodeToString(spec)), spec)
    }
    fun spec(plan: SystemControlPlan): AppInfoSpec = plan.content as? AppInfoSpec ?: Wire.json.decodeFromString(plan.text("appInfo"))
    fun resolve(spec: AppInfoSpec, source: InputReferences.Source): AppInfoSpec {
        fun text(value: String): String = when(val v = InputReferences.resolve(value, source).value) {
            is String -> v
            is Number -> v.toString()
            else -> error("应用信息参数引用需要文本或数字")
        }
        return spec.copy(query = if(spec.target == AppInfoTarget.FOREGROUND) spec.query else text(spec.query).trim(),
            userId = text(spec.userId), displayId = text(spec.displayId)).also { validate(it) }
    }
}
