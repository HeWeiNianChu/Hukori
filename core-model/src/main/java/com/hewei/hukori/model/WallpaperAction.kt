package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class WallpaperTarget(val flags: Int) { HOME(1), LOCK(2), BOTH(3) }
@Serializable data class WallpaperSpec(val image: String = "", val target: WallpaperTarget = WallpaperTarget.BOTH)
@Serializable data class ImageAsset(val sha256: String, val data: String)

object WallpaperAction {
    const val PROVIDER = "system.wallpaper.set"
    const val MAX_BYTES = 16 * 1024 * 1024
    const val MAX_PIXELS = 64L * 1024 * 1024
    const val MAX_SIDE = 16384
    const val BITMAP_BUDGET = 64L * 1024 * 1024
    const val ASSET_PREFIX = "hukori-image:"
    const val MIN_RUNTIME_VERSION = ControlCapabilities.MIN_RUNTIME_VERSION
    private val referencePattern = Regex("hukori-image:([a-f0-9]{64})(?![a-zA-Z0-9])")
    fun referencesInText(text: String): Set<String> = referencePattern.findAll(text).map { it.groupValues[1] }.toSet()
    fun hash(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    fun decodeAsset(asset: ImageAsset): ByteArray {
        assetId(ASSET_PREFIX + asset.sha256)
        require(asset.data.length <= ((MAX_BYTES + 2) / 3) * 4) { "壁纸资源超过 16 MiB" }
        val bytes = java.util.Base64.getDecoder().decode(asset.data)
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES && hash(bytes) == asset.sha256) { "壁纸资源校验失败" }
        return bytes
    }
    fun isAsset(value: String) = value.startsWith(ASSET_PREFIX)
    fun assetId(value: String): String = value.removePrefix(ASSET_PREFIX).also { require(isAsset(value) && it.matches(Regex("[a-f0-9]{64}"))) { "壁纸资产引用无效" } }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): WallpaperSpec {
        val values = node.configuration + node.boundParameters + node.component?.arguments.orEmpty()
        require(values.keys.all { it in setOf("image", "target") }) { "未知壁纸参数" }
        fun text(key: String, default: String = "") = (values[key] as? JsonPrimitive)?.also { require(it.isString) }?.content ?: default
        val image = text("image")
        require(image.length <= 8192 && (template || image.isNotBlank())) { "请选择图片或填写图片地址" }
        if (image.isNotBlank() && !(deferred && InputReferences.mayDeferValidation(image))) {
            if (isAsset(image)) assetId(image) else require(image.startsWith('/') || image.startsWith("file://") || image.startsWith("content://") ||
                image.startsWith("https://") || image.startsWith("http://")) { "壁纸需要本地路径、content URI、HTTP(S) 或图片引用" }
        }
        return WallpaperSpec(image, WallpaperTarget.valueOf(text("target", "BOTH")))
    }
    fun withSpec(node: ScriptNode, spec: WallpaperSpec): ScriptNode {
        val values = mapOf("image" to JsonPrimitive(spec.image), "target" to JsonPrimitive(spec.target.name))
        return if (node.component != null) node.copy(component = node.component.copy(arguments = node.component.arguments + values))
        else node.copy(configuration = node.configuration + values, boundParameters = node.boundParameters - values.keys)
    }
    fun reference(node: ScriptNode): String? {
        val image = (node.configuration + node.boundParameters + node.component?.arguments.orEmpty())["image"] as? JsonPrimitive
        return image?.content?.takeIf(::isAsset)?.let(::assetId)
    }
    fun references(rules: List<RuleDefinition>, components: List<CapabilityDefinition> = emptyList()): Set<String> =
        (rules.flatMap { NodeTree.draftWalk(it.conditions + it.actions) } + components.flatMap { definition -> definition.script?.let { body ->
            val defaults=definition.parameters.filter { it.defaultValue!=JsonNull }.associate { it.key to it.defaultValue }
            NodeTree.draftWalk(listOf(body)) + NodeTree.draftWalk(listOf(body.copy(boundParameters=body.boundParameters+defaults)))
        }.orEmpty() }).mapNotNull(::reference).toSet()
    val definitions by lazy { listOf(CapabilityDefinition(id = "builtin.$PROVIDER", name = "设置壁纸", category = "显示", icon = "material:Wallpaper",
        description = "使用本地图片或 HTTP(S) 图片设置桌面、锁屏壁纸。居中填充并保持图片比例。", parameters = listOf(
            ParameterField("image", "图片"), ParameterField("target", "设置范围", ParameterType.CHOICE, defaultValue = JsonPrimitive("BOTH"), choices = WallpaperTarget.entries.map { it.name })),
        script = ScriptNode(provider = PROVIDER), createdAt = 0, outputs = "result：wallpaperId、target、stage；完成回调确认服务已准备壁纸，不等同于屏幕渲染验证")) }
}
