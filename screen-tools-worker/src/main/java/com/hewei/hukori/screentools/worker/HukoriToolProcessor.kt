package com.hewei.hukori.screentools.worker

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.hewei.hukori.ipc.HukoriScreenToolFrame
import com.hewei.hukori.ipc.HukoriScreenToolBuffer
import com.hewei.hukori.model.ScreenToolImageLimits
import com.hewei.hukori.model.DictionaryValues
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import com.hewei.hukori.screentools.inspire.imageeditor.model.HukoriEditorScene
import com.hewei.hukori.screentools.inspire.imageeditor.utils.EditorExportEngine
import com.hewei.hukori.screentools.worker.ocr.HukoriOcrEngine
import com.hewei.hukori.screentools.worker.ocr.OcrRequest
import com.hewei.hukori.screentools.worker.text.HukoriSegmenter
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal data class HukoriToolReply(val data: JSONObject, val frame: HukoriScreenToolFrame? = null, val buffer: HukoriScreenToolBuffer? = null)

/** All heavy algorithms, encoding, clipboard URI creation and persistence live in the app process. */
internal class HukoriToolProcessor(
    private val context: Context, private val report: (Throwable) -> Unit, private val changed: (String) -> Unit,
) : AutoCloseable {
    private val repository = HukoriToolRepository(context)
    private val images = HukoriToolImageStore(context)
    private val reminders = HukoriToolReminders(context, repository)
    private val links = HukoriToolLinks(context, repository)
    private val applications = HukoriToolApplications(context)
    private val notifications = HukoriToolNotifications(context)
    private val gallery = HukoriToolGallery(context, repository)
    private val storage = Any()
    // Accessed exclusively by the single model lane, or after that lane has actually terminated.
    private var ocr: HukoriOcrEngine? = null
    private var segmenter: HukoriSegmenter? = null
    private val scenes = Json { ignoreUnknownKeys = false; encodeDefaults = true }
    private fun ocr() = ocr ?: HukoriOcrEngine(context).also { ocr = it }
    private fun segmenter() = segmenter ?: HukoriSegmenter.load(context).also { segmenter = it }
    fun launchIntent(session: String, payload: String): android.content.Intent {
        ScreenToolWorkerProtocol.validatePayload(payload)
        return HukoriToolIntents(context, images).build(session, JSONObject(payload), repository.preferences())
    }
    fun pickImage(session: String, uri: android.net.Uri, control: HukoriToolCancellation): JSONObject =
        HukoriToolPickedImage.read(context, uri, control).use { image ->
            images.write(image.requireBitmap(), control::ensureActive, session, temporary = true)
        }

    fun execute(session: String, display: Int, operation: String, payload: String, frame: HukoriScreenToolFrame?, scene: HukoriScreenToolBuffer?,
                control: HukoriToolCancellation, resources: HukoriToolResources): HukoriToolReply {
        control.ensureActive()
        val input = JSONObject(payload)
        fun text(name: String = "text"): String = input.getString(name).also {
            require(it.length <= ScreenToolWorkerProtocol.MAX_TEXT_UNITS) { "文本超过工具处理预算" }
        }
        fun bitmap(): Bitmap = resources.own(ManagedBitmap.from(
            if (frame != null) frame.decode() else images.load(input.getString("imageId"), session))).requireBitmap()
        fun result(value: JSONObject) = HukoriToolReply(value)
        fun transferDirectory() = File(context.cacheDir, "hukori-screen-tools/frames").apply { check(isDirectory || mkdirs()) }
        return when (operation) {
            "allocateImage" -> {
                val width = input.getInt("width"); val height = input.getInt("height")
                val buffer = resources.own(HukoriScreenToolBuffer.allocateFile(ScreenToolImageLimits.bytes(width, height), transferDirectory()))
                HukoriToolReply(JSONObject().put("width", width).put("height", height), HukoriScreenToolFrame(width, height, buffer))
            }
            "allocateScene" -> {
                val bytes = input.getInt("bytes")
                require(bytes in 1..ScreenToolWorkerProtocol.MAX_SCENE_BYTES)
                HukoriToolReply(JSONObject().put("bytes", bytes), buffer = resources.own(HukoriScreenToolBuffer.allocateFile(bytes, transferDirectory())))
            }
            "ocr", "ocrBoxes", "ocrLine", "ocrWarm" -> {
                val request = resources.own(OcrRequest())
                control.attach(request::cancel)
                val engine = ocr()
                when (operation) {
                    "ocrWarm" -> { engine.warm(request); result(JSONObject().put("ready", true)) }
                    "ocrLine" -> result(JSONObject().put("text", engine.line(bitmap(), request)))
                    else -> {
                        val source = bitmap()
                        val padding = input.optInt("paddingPx", 0).also { require(it in 0..160) }
                        val target = if (padding == 0) source else {
                            val width = source.width + 2 * padding; val height = source.height + 2 * padding
                            ScreenToolImageLimits.bytes(width, height)
                            resources.own(ManagedBitmap.from(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)))
                                .requireBitmap().also { padded ->
                                    android.graphics.Canvas(padded).apply {
                                        drawColor(android.graphics.Color.WHITE)
                                        drawBitmap(source, padding.toFloat(), padding.toFloat(), null)
                                    }
                                }
                        }
                        val found = engine.recognize(target, request, operation == "ocrBoxes")
                        result(JSONObject().put("regions", JSONArray().apply {
                            found.forEach { region -> put(JSONObject().put("corners", JSONArray(region.corners)).put("text", region.text)) }
                        }).put("text", found.joinToString("\n") { it.text }))
                    }
                }
            }
            "segment" -> result(JSONObject().put("tokens", JSONArray(segmenter().segment(text()))))
            "barcode" -> {
                val found = HukoriBarcodeScanner.scan(bitmap(), control::ensureActive)
                result(JSONObject().put("found", found != null).put("text", found?.text ?: JSONObject.NULL)
                    .put("format", found?.barcodeFormat?.name ?: JSONObject.NULL)
                    .put("tokens", if (found == null) JSONArray() else JSONArray(segmenter().segment(found.text))))
            }
            "preferences" -> result(JSONObject().put("preferences", repository.preferences()))
            "applications" -> result(applications.targets(session, input, control::ensureActive))
            "appIcon" -> {
                val icon = resources.own(ManagedBitmap.from(applications.icon(input))).requireBitmap()
                HukoriToolReply(JSONObject(), resources.own(HukoriScreenToolFrame.pack(icon, ::transferDirectory)))
            }
            "engineIcon" -> {
                val uri = android.net.Uri.parse(input.getString("uri"))
                require(uri.scheme == "content" && uri.authority == "${android.os.Process.myUid() / 100000}@${context.packageName}.screen-tools-images" &&
                    uri.pathSegments.size == 2 && uri.pathSegments[0] == "images" && uri.query == null && uri.fragment == null)
                val image = resources.own(ManagedBitmap.from(images.load(uri.pathSegments[1], session))).requireBitmap()
                val icon = resources.own(ManagedBitmap.from(Bitmap.createScaledBitmap(image, 96, 96, true).let {
                    if (it === image) requireNotNull(it.copy(Bitmap.Config.ARGB_8888, false)) else it
                })).requireBitmap()
                HukoriToolReply(JSONObject(), resources.own(HukoriScreenToolFrame.pack(icon, ::transferDirectory)))
            }
            "editIcon" -> {
                fun number(name: String, default: Double, range: ClosedFloatingPointRange<Float>) =
                    input.optDouble(name, default).toFloat().also { require(it.isFinite() && it in range) }
                val icon = com.hewei.hukori.screentools.utils.icon.EditableIconDrawable(bitmap()).apply {
                    scale = number("scale", 1.0, .25f..3f)
                    roundPercent = number("round", 0.0, 0f..1f)
                    offsetX = number("x", 0.0, -1f..1f); offsetY = number("y", 0.0, -1f..1f)
                }
                val rendered = resources.own(ManagedBitmap.from(icon.renderBitmap())).requireBitmap()
                result(images.write(rendered, control::ensureActive, session, temporary = true))
            }
            "persistIcon" -> result(images.write(bitmap(), control::ensureActive, session))
            "routeLink" -> result(links.route(input, control))
            "linkPreview" -> {
                val route = links.route(JSONObject(input.toString()).put("preview", true), control)
                val target = HukoriToolIntents(context, images).build(session, route.put("kind", "routedLink"), repository.preferences())
                result(applications.preview(target))
            }
            "linkHit" -> { control.ensureActive(); links.hit(input.getString("id")); result(JSONObject().put("recorded", true)) }
            "notificationState" -> result(JSONObject().put("enabled", notifications.enabled()))
            "notifyImage" -> {
                val image = bitmap()
                val saved = images.write(image, control::ensureActive, session)
                result(notifications.image(image, saved, repository.preferences(), control::ensureActive))
            }
            "setPreference" -> {
                control.ensureActive(); repository.setPreference(input.getString("key"), input.get("value")); changed("preferences")
                result(JSONObject().put("written", true))
            }
            "engineSettings", "linkSettings" -> {
                control.ensureActive()
                var icon: JSONObject? = null
                var writeStarted = false
                try {
                    if (operation == "engineSettings" && input.getString("action") == "save" && input.has("iconImageId")) {
                        val engine = requireNotNull(com.hewei.hukori.screentools.search.config.SearchEngine.toModel(input.getString("value")))
                        com.hewei.hukori.screentools.search.config.SearchEngine.validate(listOf(engine))
                        val image = resources.own(ManagedBitmap.from(images.load(input.getString("iconImageId"), session))).requireBitmap()
                        icon = images.write(image, control::ensureActive, session)
                        engine.icon = icon.getString("uri")
                        engine.iconType = com.hewei.hukori.screentools.search.config.IconType.URI
                        engine.textIcon = null
                        input.put("value", engine.toJson())
                    }
                    control.ensureActive()
                    HukoriToolSettingsStore(repository).update(operation, input) { writeStarted = true }
                } catch (error: Throwable) {
                    icon?.let {
                        // SQLite completion can be uncertain after endTransaction fails. Retain that
                        // published URI; a failed reply must never delete an icon the config may use.
                        if (!writeStarted) try { images.discardUnpublishedIcon(it.getString("imageId")) }
                        catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
                        else report(IllegalStateException("Engine icon write outcome requires review: ${it.getString("imageId")}", error))
                    }
                    throw error
                }
                changed("preferences")
                result(JSONObject().put("preferences", repository.preferences()))
            }
            "pins" -> synchronized(storage) {
                if (input.optBoolean("forDisplay", true)) {
                    val days = repository.preferences().optInt("key_pin_pool_auto_delete_days", 0).coerceIn(0, 30)
                    if (days > 0) repository.expiredAutoSaved(System.currentTimeMillis() - days * 86_400_000L).forEach { pin ->
                        control.ensureActive(); removePin(pin, preservePinned = true)
                    }
                }
                result(repository.pins(input.optInt("offset", 0), input.optInt("limit", 100), input.optString("category", "all"), input.optBoolean("preview", false)))
            }
            "pin" -> result(requireNotNull(repository.find(input.getString("id"))) { "Pin 已不存在" }.also {
                if (it.getString("type") == "IMAGE") {
                    val image = images.describe(it.getString("imageId"), session)
                    for (key in listOf("uri", "width", "height", "mimeType", "uriLifetime")) it.put(key, image.get(key))
                }
            })
            "addTextPin" -> synchronized(storage) {
                control.ensureActive()
                val pin = repository.add("TEXT", text(), null, input.optString("category", "general")); changed("pins"); result(pin)
            }
            "addImagePin" -> {
                val source = bitmap()
                val category = input.optString("category", "general")
                // Pin images own dedicated copies: deleting a pin never deletes an export/source.
                synchronized(storage) {
                    val hash = if (category == "screen_content") fingerprint(source) else ""
                    val existing = if (hash.isNotEmpty()) repository.findByHash(category, hash) else null
                    if (existing != null) result(existing.put("duplicate", true))
                    else {
                        val image = images.write(source, control::ensureActive, session)
                        val imageId = image.getString("imageId")
                        val pin = try { control.ensureActive(); repository.add("IMAGE", null, imageId, category, hash) }
                        catch (error: Throwable) {
                            try { images.deletePinCopy(imageId) } catch (cleanup: Throwable) { if (error !== cleanup) error.addSuppressed(cleanup) }
                            throw error
                        }
                        changed("pins"); result(pin.put("uri", images.uri(imageId).toString()))
                    }
                }
            }
            "pinTop" -> HukoriToolItemLocks.withItem("pin:${input.getString("id")}") { control.ensureActive(); result(repository.toggleTop(input.getString("id"))).also { changed("pins") } }
            "pinReminder" -> synchronized(storage) { control.ensureActive(); result(reminders.set(input.getString("id"), input.getLong("time"))).also { changed("pins") } }
            "deletePin" -> synchronized(storage) {
                control.ensureActive(); val pin = repository.find(input.getString("id")); if (pin != null) removePin(pin)
                result(JSONObject().put("removed", pin != null))
            }
            "clearPins" -> synchronized(storage) {
                var count = 0
                repository.clearCandidates(input.optString("category", "general")).forEach { control.ensureActive(); if (removePin(it, preservePinned = true)) count++ }
                result(JSONObject().put("removed", count).put("keptPinned", true))
            }
            "importImage" -> result(images.write(bitmap(), control::ensureActive, session, temporary = true))
            "discardImage" -> { control.ensureActive(); images.discardSource(session, input.getString("imageId")); result(JSONObject().put("discarded", true)) }
            "loadImage" -> {
                val image = if (input.has("maxWidth") || input.has("maxHeight"))
                    resources.own(ManagedBitmap.from(images.load(input.getString("imageId"), session,
                        input.getInt("maxWidth"), input.getInt("maxHeight")))).requireBitmap()
                else bitmap()
                val packed = resources.own(HukoriScreenToolFrame.pack(image) { File(context.cacheDir, "hukori-screen-tools/frames").apply { check(isDirectory || mkdirs()) } })
                HukoriToolReply(JSONObject().put("width", image.width).put("height", image.height), packed)
            }
            "rotateImage" -> {
                val degrees = input.getInt("degrees").also { require(it in setOf(90, 180, 270)) }
                val source = bitmap()
                val rotated = resources.own(ManagedBitmap.from(Bitmap.createBitmap(source, 0, 0, source.width, source.height,
                    Matrix().apply { postRotate(degrees.toFloat()) }, true))).requireBitmap()
                control.ensureActive()
                val packed = resources.own(HukoriScreenToolFrame.pack(rotated, ::transferDirectory))
                HukoriToolReply(JSONObject().put("width", rotated.width).put("height", rotated.height), packed)
            }
            "exportImage", "saveImage", "copyImage" -> {
                require(scene == null || !input.has("scene")) { "不能同时提供两个编辑场景" }
                val sceneWire = scene?.utf8(ScreenToolWorkerProtocol.MAX_SCENE_BYTES) ?: input.optJSONObject("scene")?.toString()
                val image = if (sceneWire != null) {
                    DictionaryValues.checkJsonDepth(sceneWire, 12)
                    render(scenes.decodeFromString(sceneWire), session, frame, resources, control)
                } else bitmap()
                val saved = if (operation == "saveImage") gallery.save(image, input.optInt("deleteAfterMinutes", 0), control::ensureActive)
                    else images.write(image, control::ensureActive, session)
                if (operation == "copyImage") {
                    control.ensureActive()
                    val uri = android.net.Uri.parse(saved.getString("uri"))
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData("应弦图片", arrayOf("image/png"), ClipData.Item(uri)))
                    saved.put("clipboardAccepted", true)
                }
                result(saved)
            }
            "copyText" -> {
                val value = text(); control.ensureActive()
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("应弦", value))
                result(JSONObject().put("text", value).put("clipboardAccepted", true).put("displayId", display))
            }
            else -> error("未知工具操作")
        }
    }
    /** Geometry transforms precede actions, whose points are in the final editor bitmap space. */
    private fun render(scene: HukoriEditorScene, session: String, frame: HukoriScreenToolFrame?, resources: HukoriToolResources, control: HukoriToolCancellation): Bitmap {
        scene.validate(); control.ensureActive()
        var image = resources.own(ManagedBitmap.from(if (frame != null) frame.decode()
            else images.load(requireNotNull(scene.sourceId) { "请先冻结截图后导出" }, session)))
        require(image.requireBitmap().width == scene.width && image.requireBitmap().height == scene.height) { "编辑底图尺寸已变化" }
        fun replace(next: Bitmap) {
            if (next !== image.requireBitmap()) { val old = image; image = resources.own(ManagedBitmap.from(next)); old.close() }
        }
        if (scene.rotation != 0) {
            val value = image.requireBitmap()
            replace(Bitmap.createBitmap(value, 0, 0, value.width, value.height, Matrix().apply { postRotate(scene.rotation.toFloat()) }, true))
        }
        scene.crop?.let { crop ->
            val value = image.requireBitmap()
            replace(Bitmap.createBitmap(value, crop.left, crop.top, crop.right - crop.left, crop.bottom - crop.top))
        }
        control.ensureActive()
        val rendered = requireNotNull(EditorExportEngine.exportBitmap(image.requireBitmap(), scene.actions, scene.scale, report)) { "图片渲染失败" }
        return resources.own(ManagedBitmap.from(rendered)).requireBitmap()
    }
    private fun removePin(pin: JSONObject, preservePinned: Boolean = false): Boolean = HukoriToolItemLocks.withItem("pin:${pin.getString("id")}") {
        val id = pin.getString("id")
        val current = repository.find(id) ?: return@withItem false
        if (preservePinned && current.getLong("pinnedAt") > 0) return@withItem false
        if (current.getString("type") == "IMAGE") images.deletePinCopy(current.getString("imageId"))
        reminders.cancel(id); repository.delete(id); changed("pins"); true
    }
    fun closeSession(session: String) { applications.releaseSession(session); images.releaseSession(session) }
    fun closeModels() {
        segmenter = null
        ocr?.close(); ocr = null
    }
    override fun close() {
        var failure: Throwable? = null
        try { closeModels() } catch (error: Throwable) { failure = error }
        try { repository.close() } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    /** Same 48x48 ARGB SHA-256 identity as GestureEVO's auto-saved screen-image deduplication. */
    private fun fingerprint(bitmap: Bitmap): String {
        val scaled = Bitmap.createScaledBitmap(bitmap, 48, 48, true)
        try {
            val pixels = IntArray(48 * 48); scaled.getPixels(pixels, 0, 48, 0, 0, 48, 48)
            val bytes = ByteArray(pixels.size * 4)
            pixels.forEachIndexed { index, value -> for (i in 0..3) bytes[index * 4 + i] = (value ushr (24 - i * 8)).toByte() }
            return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        } finally { if (scaled !== bitmap) scaled.recycle() }
    }
}
