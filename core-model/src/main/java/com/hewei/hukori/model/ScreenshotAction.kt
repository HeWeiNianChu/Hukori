package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class ScreenshotMode(val label: String) { FULL("全屏截图"), SELECT("运行时框选"), RECTANGLE("预设区域") }
@Serializable enum class ScreenshotUiHost(val label: String) {
    @kotlinx.serialization.SerialName("SYSTEM_UI") SYSTEM_SERVER("system_server 系统宿主"),
    APPLICATION("应弦应用宿主")
}
@Serializable enum class ScreenshotProtection(val label: String) {
    CAPTURE("请求特权捕获"), REDACT("遮蔽"), THROW_EXCEPTION("遇到即失败"), DEFAULT("遮蔽（兼容旧配置）");
    val policy: Int get() = when(this) { CAPTURE -> 1; THROW_EXCEPTION -> 2; else -> 0 }
}
@Serializable enum class ScreenshotStorage(val label: String) { GALLERY("保存文件"), TEMPORARY("临时输出（本次指令）") }
@Serializable enum class ScreenshotFormat(val mime: String, val extension: String) { PNG("image/png", "png"), JPEG("image/jpeg", "jpg") }
@Serializable enum class ScreenshotDirectory(val label: String, val path: String) {
    SCREENSHOTS("截图目录", "Pictures/Screenshots"), PICTURES("Pictures", "Pictures"),
    DCIM("DCIM/Screenshots", "DCIM/Screenshots"), DOWNLOAD("Download", "Download"), CUSTOM("自定义", "")
}
@Serializable enum class ScreenshotCorner(val label: String) { BOTTOM_LEFT("左下角"), BOTTOM_RIGHT("右下角"), TOP_LEFT("左上角"), TOP_RIGHT("右上角") }
@Serializable enum class ScreenshotCaptureMode(val label: String) { AUTO("自动"), REQUIRE_OPTIMIZED("要求优化捕获") }
@Serializable enum class ScreenshotUidMode(val label: String) { ALL("全部内容"), APPLICATION("指定应用"), UID("指定 UID") }
@Serializable enum class ScreenshotLayer(val label: String) {
    STATUS_BAR("状态栏"), NAVIGATION_BAR("导航栏"), INPUT_METHOD("输入法"), SYSTEM_OVERLAYS("系统覆盖窗口"), SCREENSHOT_UI("截图窗口")
}
@Serializable enum class ScreenshotExclusion(val label: String, val mask: Int) {
    MOUSE_CURSOR("鼠标指针", 1), SCREENSHOT_UI("截图界面", 2), STATUS_BAR("状态栏", 4), INPUT_METHOD("输入法", 8)
}
@Serializable enum class ScreenshotFeature {
    SECURE_CAPTURE, SECURE_THROW, PROTECTED_CAPTURE, PROTECTED_THROW, EXCLUDE_LAYERS,
    EXCLUSION_MASK, FRAME_SCALE, GRAYSCALE, UID_FILTER, PRESERVE_COLORS, INSTALLATION_ORIENTATION,
    SYSTEM_OVERLAYS, OPTIMIZED, LAYER_CAPTURE
}
@Serializable data class ScreenshotCapabilities(
    val features: Set<ScreenshotFeature> = emptySet(),
    val reasons: Map<ScreenshotFeature, String> = emptyMap(),
    val asynchronous: Boolean = false,
    val legacyGraphicBuffer: Boolean = false,
    val exclusionRequiresRedaction: Boolean = false,
    val layerRequired: Set<ScreenshotFeature> = emptySet(),
    val layerFeatures: Set<ScreenshotFeature> = emptySet(),
    val unsupportedSecurePolicies: Map<ScreenshotProtection, String> = emptyMap(),
) {
    fun reason(feature: ScreenshotFeature, spec: ScreenshotSpec): String? {
        if(feature !in features) return reasons[feature] ?: "当前捕获后端不支持此参数"
        val layerSelected = (spec.excludeLayers.isNotEmpty() && ScreenshotFeature.EXCLUDE_LAYERS in layerRequired) ||
            (spec.exclusionMask.isNotEmpty() && ScreenshotFeature.EXCLUSION_MASK in layerRequired) ||
            (spec.uidMode!=ScreenshotUidMode.ALL && ScreenshotFeature.UID_FILTER in layerRequired)
        if(layerSelected && feature !in layerFeatures) return "当前图层过滤路径不支持此参数"
        if(exclusionRequiresRedaction && ((feature==ScreenshotFeature.EXCLUDE_LAYERS && spec.secureContent.policy!=0) ||
            (feature==ScreenshotFeature.SECURE_CAPTURE && spec.excludeLayers.isNotEmpty())))
            return "此接口的图层排除与安全图层捕获不能同时使用"
        if(legacyGraphicBuffer && feature==ScreenshotFeature.EXCLUDE_LAYERS && (spec.displayId!="0" || spec.scaleX.toFloatOrNull()!=spec.scaleY.toFloatOrNull()))
            return "此旧版图层接口仅支持默认显示屏和等比例缩放"
        if(feature==ScreenshotFeature.OPTIMIZED && (spec.excludeLayers.isNotEmpty() || spec.exclusionMask.isNotEmpty() ||
            spec.uidMode!=ScreenshotUidMode.ALL || spec.grayscale || spec.scaleX.toFloatOrNull()!=1f || spec.scaleY.toFloatOrNull()!=1f || spec.mode!=ScreenshotMode.FULL))
            return "要求优化捕获仅适用于无过滤、无缩放的全屏截图"
        if(spec.captureMode==ScreenshotCaptureMode.REQUIRE_OPTIMIZED && feature in setOf(ScreenshotFeature.EXCLUDE_LAYERS,
                ScreenshotFeature.EXCLUSION_MASK,ScreenshotFeature.UID_FILTER,ScreenshotFeature.GRAYSCALE,ScreenshotFeature.FRAME_SCALE))
            return "请先将捕获方式设为自动"
        return null
    }
    fun validate(spec: ScreenshotSpec) {
        unsupportedSecurePolicies[spec.secureContent]?.let { throw IllegalArgumentException(it) }
        val requested=buildSet {
            if(spec.secureContent==ScreenshotProtection.CAPTURE)add(ScreenshotFeature.SECURE_CAPTURE)
            if(spec.secureContent==ScreenshotProtection.THROW_EXCEPTION)add(ScreenshotFeature.SECURE_THROW)
            // Protected CAPTURE is a preference: unavailable routes use resolveProtectedContent.
            if(spec.protectedContent==ScreenshotProtection.THROW_EXCEPTION)add(ScreenshotFeature.PROTECTED_THROW)
            if(spec.excludeLayers.isNotEmpty())add(ScreenshotFeature.EXCLUDE_LAYERS)
            if(spec.exclusionMask.isNotEmpty())add(ScreenshotFeature.EXCLUSION_MASK)
            if(spec.scaleX.toFloatOrNull()!=1f || spec.scaleY.toFloatOrNull()!=1f)add(ScreenshotFeature.FRAME_SCALE)
            if(spec.grayscale)add(ScreenshotFeature.GRAYSCALE)
            if(spec.uidMode!=ScreenshotUidMode.ALL)add(ScreenshotFeature.UID_FILTER)
            if(spec.preserveDisplayColors)add(ScreenshotFeature.PRESERVE_COLORS)
            if(spec.installationOrientation)add(ScreenshotFeature.INSTALLATION_ORIENTATION)
            if(spec.includeSystemOverlays)add(ScreenshotFeature.SYSTEM_OVERLAYS)
            if(spec.captureMode==ScreenshotCaptureMode.REQUIRE_OPTIMIZED)add(ScreenshotFeature.OPTIMIZED)
        }
        requested.forEach { feature -> require(reason(feature,spec)==null) { reason(feature,spec).orEmpty() } }
    }
    /** Resolve only this request; never rewrite the saved policy after a capability/failure fallback. */
    fun resolveProtectedContent(spec: ScreenshotSpec): ScreenshotSpec =
        if(spec.protectedContent==ScreenshotProtection.CAPTURE && reason(ScreenshotFeature.PROTECTED_CAPTURE,spec)!=null)
            spec.copy(protectedContent=ScreenshotProtection.REDACT) else spec
}
@Serializable data class ScreenshotFeedback(val silent: Boolean = false, val sound: Boolean = false,
    val vibration: Boolean = false, val flash: Boolean = false, val preview: Boolean = false, val saveNotice: Boolean = false,
    val corner: ScreenshotCorner = ScreenshotCorner.BOTTOM_LEFT, val marginX: Float = 16f, val marginY: Float = 32f) {
    fun effective() = if (silent) copy(sound=false, vibration=false, flash=false, preview=false, saveNotice=false) else this
}
@Serializable data class ScreenshotRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun validate(width: Int, height: Int) {
        require(width > 0 && height > 0 && left >= 0 && top >= 0 && right > left && bottom > top && right <= width && bottom <= height) { "截图范围为空或超出当前屏幕" }
    }
}
@Serializable data class ScreenshotSpec(val version: Int = 2, val mode: ScreenshotMode = ScreenshotMode.FULL,
    val uiHost: ScreenshotUiHost = ScreenshotUiHost.SYSTEM_SERVER, val windowType: Int = 2010,
    val confirmSelection: Boolean = true, val displayId: String = "0", val left: String = "0", val top: String = "0",
    val right: String = "", val bottom: String = "", val secureContent: ScreenshotProtection = ScreenshotProtection.CAPTURE,
    val protectedContent: ScreenshotProtection = ScreenshotProtection.CAPTURE, val storage: ScreenshotStorage = ScreenshotStorage.GALLERY,
    val directory: String = "Pictures/Screenshots", val fileName: String = "", val format: ScreenshotFormat = ScreenshotFormat.PNG,
    val jpegQuality: Int = 95, val feedback: ScreenshotFeedback = ScreenshotFeedback(),
    val directoryPreset: ScreenshotDirectory? = null, val mediaIndex: Boolean = true,
    val excludeLayers: Set<ScreenshotLayer> = emptySet(), val exclusionMask: Set<ScreenshotExclusion> = emptySet(),
    val scaleX: String = "1", val scaleY: String = "1", val lockAspectRatio: Boolean = true, val grayscale: Boolean = false,
    val uidMode: ScreenshotUidMode = ScreenshotUidMode.ALL, val uid: String = "", val application: String = "",
    val preserveDisplayColors: Boolean = false, val installationOrientation: Boolean = false,
    val includeSystemOverlays: Boolean = false, val captureMode: ScreenshotCaptureMode = ScreenshotCaptureMode.AUTO)
@Serializable data class ScreenshotRequest(val id: String, val userId: Int, val generation: Long, val spec: ScreenshotSpec, val selectOnly: Boolean = false)
@Serializable enum class ScreenshotMediaIndex { NOT_REQUESTED, INDEXED, FAILED, UNKNOWN }
@Serializable enum class ScreenshotUriLifetime { PERSISTENT, EXECUTION }
@Serializable data class ScreenshotResult(val uri: String, val path: String? = null, val width: Int, val height: Int,
    val displayId: Int, val capturedAt: Long, val rectangle: ScreenshotRect, val mimeType: String, val temporary: Boolean = false,
    val mediaIndex: ScreenshotMediaIndex = ScreenshotMediaIndex.NOT_REQUESTED, val mediaUri: String? = null,
    val indexError: String = "", val uriLifetime: ScreenshotUriLifetime = if(temporary) ScreenshotUriLifetime.EXECUTION else ScreenshotUriLifetime.PERSISTENT,
    val displayWidth: Int = 0, val displayHeight: Int = 0, val rotation: Int = 0) {
    fun asMap(): Map<String, Any?> = linkedMapOf("uri" to uri, "path" to path, "width" to width, "height" to height,
        "displayId" to displayId, "capturedAt" to capturedAt, "rectangle" to linkedMapOf("left" to rectangle.left,
            "top" to rectangle.top, "right" to rectangle.right, "bottom" to rectangle.bottom), "mimeType" to mimeType, "temporary" to temporary,
        "mediaIndex" to mediaIndex.name,"mediaUri" to mediaUri,"indexError" to indexError,"uriLifetime" to uriLifetime.name)
}
@Serializable data class ScreenshotReply(val status: String, val result: ScreenshotResult? = null,
    val rectangle: ScreenshotRect? = null, val error: String = "")
@Serializable data class ScreenshotHostState(val version: Int = 2, val connected: Boolean = false, val captureAvailable: Boolean = false,
    val backend: String = "", val error: String = "", val levels: List<DialogWindowLevel> = emptyList(),
    val headlessVersion: Int = 0, val capabilities: ScreenshotCapabilities = ScreenshotCapabilities())

object ScreenshotAction {
    const val PROVIDER = "system.screenshot.capture"
    const val MIN_RUNTIME_VERSION = 45
    const val MIN_BACKEND_VERSION = 3
    const val MAX_PAYLOAD_BYTES = 32768
    val windowTypes = linkedMapOf(2010 to "系统错误窗口", 2038 to "应用悬浮窗", 2002 to "电话窗口", 2003 to "系统警告窗口",
        2007 to "优先电话窗口", 2008 to "系统对话框", 2009 to "锁屏对话框", 2020 to "音量悬浮窗", 2035 to "无障碍悬浮窗")
    val definition = CapabilityDefinition(id="builtin.action.screenshot", name="截图", description="全屏、交互框选或预设区域截图，保存图片并输出结果",
        category="屏幕", keywords=listOf("截图", "区域", "框选", "静默", "Screenshot"), icon="material:Screenshot",
        script=ScriptNode(provider=PROVIDER), createdAt=0)
    fun parse(node: ScriptNode): ScreenshotSpec {
        require(node.provider == PROVIDER)
        val config = node.configuration + node.boundParameters
        require(config.keys.all { it == "screenshot" }) { "未知截图配置" }
        val raw = config["screenshot"] ?: return ScreenshotSpec()
        val text = if(raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        require(text.toByteArray().size <= MAX_PAYLOAD_BYTES) { "截图配置过大" }
        DictionaryValues.checkJsonDepth(text, 8)
        return Wire.json.decodeFromString<ScreenshotSpec>(text)
    }
    fun configuration(spec: ScreenshotSpec): Map<String, JsonElement> = mapOf("screenshot" to Wire.json.encodeToJsonElement(spec))
    fun resolve(spec: ScreenshotSpec, source: InputReferences.Source): ScreenshotSpec {
        fun value(text: String) = InputReferences.render(InputReferences.resolve(text, source).value)
        return spec.copy(displayId=value(spec.displayId), left=value(spec.left), top=value(spec.top), right=value(spec.right),
            bottom=value(spec.bottom), directory=value(spec.directory), fileName=value(spec.fileName),scaleX=value(spec.scaleX),
            scaleY=value(spec.scaleY),uid=value(spec.uid),application=value(spec.application)).also { validate(it) }
    }
    private fun integer(text: String, deferred: Boolean): Int? {
        require(text.length <= 1024) { "截图参数过长" }
        if(deferred && InputReferences.mayDeferValidation(text)) return null
        return requireNotNull(text.toIntOrNull()?.takeIf { it >= 0 }) { "显示屏及坐标需要非负整数" }
    }
    /** Picking coordinates never captures or saves; an unfinished parent draft is allowed. */
    fun validateSelection(spec: ScreenshotSpec, deferred: Boolean = false) {
        require(spec.version in 1..2) { "不支持的截图配置版本" }
        require(spec.windowType in windowTypes) { "不支持的框选窗口类型" }
        integer(spec.displayId,deferred)
    }
    fun validate(spec: ScreenshotSpec, deferred: Boolean = false) {
        validateSelection(spec,deferred)
        require(spec.jpegQuality in 1..100) { "JPEG 质量应为 1–100" }
        require(spec.feedback.marginX.isFinite() && spec.feedback.marginX in 0f..512f &&
            spec.feedback.marginY.isFinite() && spec.feedback.marginY in 0f..512f) { "预览边距应为 0–512 dp" }
        for(text in listOf(spec.scaleX,spec.scaleY)) {
            require(text.length<=1024) { "缩放参数过长" }
            if(!(deferred && InputReferences.mayDeferValidation(text)))
                require(text.toFloatOrNull()?.let { it.isFinite() && it in .05f..4f }==true) { "缩放比例应为 0.05–4" }
        }
        if(spec.uidMode==ScreenshotUidMode.UID)integer(spec.uid,deferred)
        if(spec.uidMode==ScreenshotUidMode.APPLICATION && !(deferred && InputReferences.mayDeferValidation(spec.application)))
            require(spec.application.length in 1..255 && spec.application.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)*"))) { "请选择应用或填写有效包名" }
        if(spec.mode == ScreenshotMode.RECTANGLE) {
            val l=integer(spec.left,deferred); val t=integer(spec.top,deferred); val r=integer(spec.right,deferred); val b=integer(spec.bottom,deferred)
            require(l==null || r==null || r>l) { "右坐标须大于左坐标" }
            require(t==null || b==null || b>t) { "下坐标须大于上坐标" }
        }
        require(spec.fileName.length <= 180 && spec.directory.length <= 2048) { "截图文件名或目录过长" }
        if(spec.storage!=ScreenshotStorage.TEMPORARY && !(deferred && InputReferences.mayDeferValidation(spec.directory))) {
            val parts=spec.directory.removePrefix("/").split('/')
            require(parts.all { it.isNotBlank() && it !in setOf(".", "..") && it.none { c -> c=='\\' || c.code<32 } }) { "请输入有效的相对公共目录或绝对路径，不允许 . / .. 或空路径段" }
        }
        if(!(deferred && InputReferences.mayDeferValidation(spec.fileName))) require(spec.fileName.none { it=='/' || it=='\\' || it.code<32 } && spec.fileName !in setOf(".", "..")) { "文件名不能包含路径" }
    }
    fun outputSize(spec: ScreenshotSpec, rect: ScreenshotRect): Pair<Int,Int> {
        val width=(rect.width*spec.scaleX.toFloat()).toLong()
        val height=(rect.height*spec.scaleY.toFloat()).toLong()
        require(width in 1..32768 && height in 1..32768 && width*height<=16_777_216L) { "缩放后的截图超过单次像素预算" }
        return width.toInt() to height.toInt()
    }
    fun rectangle(spec: ScreenshotSpec, width: Int, height: Int): ScreenshotRect = (if(spec.mode == ScreenshotMode.FULL)
        ScreenshotRect(0,0,width,height) else ScreenshotRect(spec.left.toInt(),spec.top.toInt(),spec.right.toInt(),spec.bottom.toInt())).also { it.validate(width,height) }
}
