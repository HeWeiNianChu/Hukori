package com.hewei.hukori.validation

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.HukoriThemeMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Own Activity/window/input connection only. Never executes one of the four actions. */
internal object ScreenToolsConfigurationGeometry {
    private val themes = listOf(HukoriThemeMode.LIGHT, HukoriThemeMode.DARK,
        HukoriThemeMode.MONET_LIGHT, HukoriThemeMode.MONET_DARK)
    private val fonts = listOf(1f, 1.4f)

    fun run(f: ScreenToolsDeviceChecks.ConfigurationFixture) {
        for (style in UiAppearance.entries) for (font in fonts) {
            f.ui { f.appearance = style }
            f.startActivity(font)
            for (mode in themes) {
                f.ui { f.theme = mode }
                for (definition in f.definitions) for (component in listOf(false, true)) {
                    val provider = definition.script!!.provider
                    f.case = "render-$provider-${mode.name}-$font-$component-${style.name}"
                    val edit = f.begin(definition, component)
                    val before = edit.value
                    val row = JSONObject().put("case", f.case).put("fontScale", font)
                        .put("appearance", style.name)
                    f.checkFont()
                    val geometry = inspectGeometry(f, provider)
                    row.put("geometry", geometry)
                    f.capture("geometry")
                    val target = when (provider) {
                        KeyChordAction.PROVIDER -> { { f.tag("collection_link_members") } }
                        AppInfoAction.PROVIDER -> { { f.label("查询应用") } }
                        else -> { { f.label("宿主身份") } }
                    }
                    row.put("press", pressCancel(f, target))
                    if (provider == KeyChordAction.PROVIDER) {
                        row.put("managementIconPress", pressCancel(f, { f.label("管理按键（按下顺序）") }, "management-icon-press"))
                    }
                    check(edit.value == before && f.routes.isEmpty()) { "Cancelled press changed a node or opened a child" }
                    f.discardThroughUi()
                    row.put("geometryPassed", true).put("pressCancelPreservesDraft", true)
                        .put("cancelPreservesParent", true)
                    f.record(row)
                }
                f.case = "motion-fields-${mode.name}-$font-${style.name}"
                f.begin(f.definitions.single { it.script?.provider == AppInfoAction.PROVIDER })
                val motion = fieldMotion(f)
                f.discardThroughUi()
                f.record(motion.put("case", f.case).put("motionPassed", true).put("cancelPreservesParent", true))
                for (provider in listOf(ScreenToolActions.COPY, ScreenToolActions.DRAWBOARD)) {
                    f.case = "motion-host-$provider-${mode.name}-$font-${style.name}"
                    f.begin(f.definitions.single { it.script?.provider == provider })
                    val host = hostMotion(f)
                    f.discardThroughUi()
                    f.record(host.put("case", f.case).put("motionPassed", true).put("cancelPreservesParent", true))
                }
            }
        }
        // Real docked IME and Activity rotation, with the same unconfirmed draft.
        for (style in UiAppearance.entries) for (font in fonts) {
            f.ui { f.appearance = style; f.theme = HukoriThemeMode.MONET_DARK }
            f.startActivity(font)
            for (definition in f.definitions) for (component in listOf(false, true)) {
                val provider = definition.script!!.provider
                f.case = "ime-$provider-$font-$component-${style.name}"
                f.begin(definition, component)
                val result = imeAndRotation(f, provider)
                f.discardThroughUi()
                f.record(result.put("case", f.case).put("imeRotationPassed", true).put("cancelPreservesParent", true))
            }
        }
    }

    /** One failing case for diagnosis, never a replacement for the 208-case formal matrix. */
    fun runRotationDiagnostic(f: ScreenToolsDeviceChecks.ConfigurationFixture) {
        f.ui { f.appearance = UiAppearance.GLASS; f.theme = HukoriThemeMode.MONET_DARK }
        f.startActivity(1f)
        f.case = "ime-${ScreenToolActions.COPY}-1.0-false-GLASS"
        f.begin(f.definitions.single { it.script?.provider == ScreenToolActions.COPY })
        val result = imeAndRotation(f, ScreenToolActions.COPY)
        f.discardThroughUi()
        f.record(result.put("case", f.case).put("imeRotationPassed", true).put("cancelPreservesParent", true))
    }

    /** The exact failed form/theme/font, with unchanged major-motion acceptance. */
    fun runMotionDiagnostic(f: ScreenToolsDeviceChecks.ConfigurationFixture) {
        f.ui { f.appearance = UiAppearance.GLASS; f.theme = HukoriThemeMode.MONET_LIGHT }
        f.startActivity(1.4f)
        f.case = "motion-fields-MONET_LIGHT-1.4-GLASS"
        f.begin(f.definitions.single { it.script?.provider == AppInfoAction.PROVIDER })
        val result = fieldMotion(f)
        f.discardThroughUi()
        f.record(result.put("case", f.case).put("motionPassed", true).put("cancelPreservesParent", true))
    }

    private fun fieldName(provider: String) = when (provider) {
        AppInfoAction.PROVIDER -> "应用包名"
        KeyChordAction.PROVIDER -> "保持时间（毫秒）"
        else -> "显示屏 ID"
    }

    private fun inspectGeometry(f: ScreenToolsDeviceChecks.ConfigurationFixture, provider: String): JSONObject {
        val result = JSONObject()
        f.reveal { f.tag("node_config_save") }
        f.ui { result.put("save", fullBounds(f.tag("node_config_save"), minTouch = true)) }
        if (provider == KeyChordAction.PROVIDER) {
            f.ui { result.put("cancel", fullBounds(f.tag("node_config_cancel"), minTouch = true)) }
            f.reveal { f.tag("reference_input_显示屏 ID") }
            f.ui {
                val first = f.tag("reference_input_保持时间（毫秒）")
                val second = f.tag("reference_input_显示屏 ID")
                val density = first.root.resources.displayMetrics.density
                val gap = (second.node.positionInWindow.y - first.node.positionInWindow.y - first.node.size.height) / density
                check(abs(gap - 6f) < .6f) { "Key chord field gap is $gap dp, expected 6" }
                result.put("fieldGapDp", gap.toDouble())
                result.put("field", fullBounds(second))
                val hint = f.nodes().filter { it.root === second.root && it.node.config.getOrElse(DescriptionBlock) { false } &&
                    it.node.positionInWindow.y >= second.node.positionInWindow.y + second.node.size.height - 1 }
                    .minBy { it.node.positionInWindow.y }
                val hintGap = (hint.node.positionInWindow.y - second.node.positionInWindow.y - second.node.size.height) / density
                check(abs(hintGap - 12f) < .6f) { "Key chord description gap is $hintGap dp, expected 12" }
                result.put("descriptionGapDp", hintGap.toDouble())
            }
        } else {
            val firstLabel = if (provider == AppInfoAction.PROVIDER) "查询应用" else "宿主身份"
            val secondLabel = if (provider == AppInfoAction.PROVIDER) "选择应用" else "窗口类型"
            f.reveal { f.label(firstLabel) }
            f.ui {
                val first = f.label(firstLabel)
                val second = f.label(secondLabel)
                val density = first.root.resources.displayMetrics.density
                val gap = (second.node.positionInWindow.y - first.node.positionInWindow.y - first.node.size.height) / density
                check(abs(gap) < .6f) { "Consecutive outlined rows have an unexpected $gap dp gap" }
                val surface = generateSequence(first.node) { it.parent }.first {
                    it.config.getOrElse(PreferenceContourKey) { "" } == "surface"
                }
                val left = surface.positionInWindow.x / density
                val right = (first.root.width - surface.positionInWindow.x - surface.size.width) / density
                check(abs(left - 12f) < .6f && abs(right - 12f) < .6f) { "Page gutters differ: $left / $right dp" }
                result.put("preferenceGapDp", gap.toDouble()).put("leftGutterDp", left.toDouble()).put("rightGutterDp", right.toDouble())
            }
            f.reveal { f.tag("reference_input_" + fieldName(provider)) }
            f.ui { result.put("field", fullBounds(f.tag("reference_input_" + fieldName(provider)))) }
        }
        return result
    }

    private fun fullBounds(target: ScreenToolsDeviceChecks.Located, minTouch: Boolean = false): JSONObject {
        val node = target.node
        val rect = node.boundsInWindow
        val density = target.root.resources.displayMetrics.density
        check(rect.width >= node.size.width - 1 && rect.height >= node.size.height - 1 &&
            rect.width > 0 && rect.height > 0) { "Clipped interactive content: $rect / ${node.size}" }
        if (minTouch) {
            check(node.size.width / density >= 47.5f && node.size.height / density >= 47.5f) {
                "Touch target is smaller than 48dp: tag=${node.config.getOrElse(SemanticsProperties.TestTag) { "untagged" }}, " +
                    "sizePx=${node.size}, density=$density, sizeDp=${node.size.width / density}x${node.size.height / density}"
            }
            check(node.config.contains(SemanticsActions.OnClick) && !node.config.contains(SemanticsProperties.Disabled))
        }
        val screen = IntArray(2).also { target.root.getLocationOnScreen(it) }
        val window = IntArray(2).also { target.root.getLocationInWindow(it) }
        val visible = Rect().also { target.root.getWindowVisibleDisplayFrame(it) }
        val left = rect.left + screen[0] - window[0]
        val top = rect.top + screen[1] - window[1]
        val right = rect.right + screen[0] - window[0]
        val bottom = rect.bottom + screen[1] - window[1]
        check(left >= visible.left - 1 && top >= visible.top - 1 && right <= visible.right + 1 && bottom <= visible.bottom + 1) {
            "Input/action is outside the actual visible window: [$left,$top,$right,$bottom] / $visible"
        }
        return JSONObject().put("left", left.toDouble()).put("top", top.toDouble())
            .put("right", right.toDouble()).put("bottom", bottom.toDouble())
            .put("widthDp", node.size.width / density.toDouble()).put("heightDp", node.size.height / density.toDouble())
            .put("visibleWindow", visible.toShortString())
    }

    private fun pressCancel(f: ScreenToolsDeviceChecks.ConfigurationFixture,
                            target: () -> ScreenToolsDeviceChecks.Located, sampleName: String = "press"): JSONObject {
        f.reveal(target)
        f.frames(36)
        var region = Rect()
        f.ui {
            val item = target()
            fullBounds(item)
            val offset = IntArray(2).also { item.root.getLocationOnScreen(it) }
            val window = IntArray(2).also { item.root.getLocationInWindow(it) }
            val rect = item.node.boundsInWindow
            region = Rect((rect.left + offset[0] - window[0]).toInt(), (rect.top + offset[1] - window[1]).toInt(),
                (rect.right + offset[0] - window[0]).toInt(), (rect.bottom + offset[1] - window[1]).toInt())
        }
        fun capture(name: String): Bitmap {
            f.checkVisible()
            val image = requireNotNull(f.runner.uiAutomation.takeScreenshot())
            try { File(f.directory, f.case + "-$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            catch (error: Throwable) { image.recycle(); throw error }
            return image
        }
        val before = capture("$sampleName-before")
        var changed = 0
        var heldFrames = emptyList<Long>()
        fun proof() = JSONObject().put("changedInnerSamples", changed).put("region", region.toShortString())
            .put("heldDrawNanos", JSONArray(heldFrames)).put("heldDrawFrames", heldFrames.size)
            .put("heldDrawMillis", if (heldFrames.size >= 2) (heldFrames.last() - heldFrames.first()) / 1_000_000.0 else 0.0)
            .put("inputPath", "MotionEvent dispatch through the owned window; no system input injection")
        try {
            f.touch(target, cancel = true, revealFirst = false, whilePressed = { times ->
                heldFrames = times
                val down = capture("$sampleName-down")
                try {
                    check(down.width == before.width && down.height == before.height)
                    val inset = max(2, region.height() / 6)
                    val stride = max(1, region.width() / 160)
                    for (y in max(0, region.top + inset) until min(down.height, region.bottom - inset) step stride)
                        for (x in max(0, region.left + inset) until min(down.width, region.right - inset) step stride)
                            if (before.getPixel(x, y) != down.getPixel(x, y)) changed++
                } finally { down.recycle() }
            })
            capture("$sampleName-cancel").recycle()
            check(changed >= 12) { "No visible pressed feedback within the actual control: $changed changed samples" }
        } finally {
            before.recycle()
            // Preserve the raw timed/pixel observations even when the acceptance assertion fails.
            File(f.directory, f.case + "-$sampleName-evidence.json").writeText(proof().toString(2))
        }
        return proof()
    }

    /** Bounded after-draw sampler, shared pattern with UiCompletionChecks. Not GPU/performance data. */
    private fun drawFrames(f: ScreenToolsDeviceChecks.ConfigurationFixture, name: String, mutate: () -> Unit,
                           probe: () -> JSONObject, atFrame: (Int) -> Unit = {}): List<JSONObject> {
        val samples = ArrayList<JSONObject>()
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        var time = 0L
        var sampled = -1L
        var actionFrame = -1
        lateinit var callback: Choreographer.FrameCallback
        fun observe(frameTime: Long): JSONObject {
            val started = System.nanoTime()
            val row = probe()
            val finished = System.nanoTime()
            // Keep the original frame timestamp; diagnostics never synthesize missing frames.
            return row.put("ns", frameTime).put("observedAtNs", started)
                .put("probeNanos", finished - started).put("observationLagNanos", started - frameTime)
        }
        f.ui {
            samples += observe(System.nanoTime())
            callback = Choreographer.FrameCallback { next ->
                try {
                    time = next
                    if (actionFrame != samples.size) { actionFrame = samples.size; atFrame(actionFrame) }
                    f.drawTick++
                    f.activity!!.window.decorView.invalidate()
                }
                catch (error: Throwable) { failure = error; done.countDown() }
                if (done.count > 0) Choreographer.getInstance().postFrameCallback(callback)
            }
            f.afterDraw = {
                if (time != sampled && time != 0L && done.count > 0) {
                    sampled = time
                    try {
                        samples += observe(time)
                        if (samples.size >= 72 && time - samples[1].getLong("ns") >= 1_100_000_000L) done.countDown()
                    } catch (error: Throwable) { failure = error; done.countDown() }
                }
            }
            Choreographer.getInstance().postFrameCallback(callback)
            try { mutate() } catch (error: Throwable) { failure = error; done.countDown() }
        }
        try { check(done.await(15, TimeUnit.SECONDS)) { "No complete rendered frame sample: $name" } }
        finally {
            f.ui { Choreographer.getInstance().removeFrameCallback(callback); f.afterDraw = null }
            File(f.directory, f.case + "-$name-frames.json").writeText(JSONObject()
                .put("sampling", "Choreographer timestamps / Compose root after child measure, placement and drawing; not GPU frame time")
                .put("frames", JSONArray(samples)).toString(2))
        }
        failure?.let { throw it }
        return samples
    }

    /** Called on the main thread while the after-draw observer is already installed. */
    private fun tapNow(target: ScreenToolsDeviceChecks.Located) {
        val point = target.node.boundsInWindow.center
        val offset = IntArray(2).also { target.root.getLocationInWindow(it) }
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                point.x - offset[0], point.y - offset[1], 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { check(target.root.dispatchTouchEvent(event)) { "Owned window rejected the UI touch" } }
            finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        try { send(MotionEvent.ACTION_UP) } catch (error: Throwable) { send(MotionEvent.ACTION_CANCEL); throw error }
    }

    private fun section(f: ScreenToolsDeviceChecks.ConfigurationFixture, title: String,
                        snapshot: List<ScreenToolsDeviceChecks.Located> = f.nodes()): SemanticsNode =
        generateSequence(f.label(title, snapshot).node) { it.parent }.first {
            it.config.getOrElse(FormContentKindKey) { "" } == FormContentKind.SECTION.name
        }

    private fun fieldMotion(f: ScreenToolsDeviceChecks.ConfigurationFixture): JSONObject {
        f.reveal { f.tag("form_section_输出字段") }
        fun probe(): JSONObject {
            // One fresh tree per sample; never retain semantics nodes across a changing form.
            val snapshot = f.nodes()
            return JSONObject().put("height", section(f, "输出字段", snapshot).size.height)
                .put("bodyActive", snapshot.any { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text -> text.text == "基础信息" } })
        }
        val collapse = drawFrames(f, "long-collapse", { tapNow(f.tag("form_section_输出字段")) }, ::probe)
        val expand = drawFrames(f, "long-expand", { tapNow(f.tag("form_section_输出字段")) }, ::probe)
        val scale = Settings.Global.getFloat(f.app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        check(scale > 0f) { "System animation is disabled; perceptible-motion acceptance remains unverified, do not change phone settings" }
        fun major(rows: List<JSONObject>): JSONObject {
            val start = rows.first().getDouble("height")
            val end = rows.last().getDouble("height")
            check(abs(end - start) > 80) { "The actual long form did not change height" }
            val middle = rows.drop(1).filter { (it.getDouble("height") - start) / (end - start) in .1.. .9 }
            check(middle.size >= 7) { "Long form had too few rendered major-change frames" }
            val ms = (middle.last().getLong("ns") - middle.first().getLong("ns")) / 1_000_000.0
            check(ms >= 140.0 * scale) { "Long form major height interval is imperceptible: $ms ms at animation scale $scale" }
            return JSONObject().put("fromPx", start).put("toPx", end).put("majorFrames", middle.size).put("majorMs", ms)
        }
        val collapsed = collapse.last().getDouble("height")
        check(!collapse.last().getBoolean("bodyActive")) { "Retired form body is still interactive/accessibility-visible" }
        val quick = drawFrames(f, "quick-reverse", { tapNow(f.tag("form_section_输出字段")) }, ::probe,
            atFrame = { frame -> if (frame == 6 || frame == 12) tapNow(f.tag("form_section_输出字段")) })
        check(abs(quick.last().getDouble("height") - collapsed) <= 1) { "Quick reversed section did not settle at its own target" }
        check(quick.drop(1).any { it.getDouble("height") > collapsed + 2 }) { "Quick reversal has no independent intermediate geometry" }
        f.click("查询应用")
        fun queryProbe(): JSONObject {
            val snapshot = f.nodes()
            return JSONObject().put("top", section(f, "用户与显示屏", snapshot).positionInWindow.y.toDouble())
                .put("queryActive", snapshot.any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_应用包名" })
        }
        val hide = drawFrames(f, "query-hide", { tapNow(f.label("当前前台应用")) }, ::queryProbe)
        check(!hide.last().getBoolean("queryActive") && abs(hide.first().getDouble("top") - hide.last().getDouble("top")) > 16)
        f.click("查询应用")
        val show = drawFrames(f, "query-show", { tapNow(f.label("包名")) }, ::queryProbe)
        check(show.last().getBoolean("queryActive") && abs(show.last().getDouble("top") - hide.first().getDouble("top")) <= 1)
        val beforeSwitch = f.edit!!.value
        f.click("查询应用")
        fun findQueryMenuItem(title: String, nodes: List<ScreenToolsDeviceChecks.Located> = f.nodes()): ScreenToolsDeviceChecks.Located? {
            val found = nodes.lastOrNull {
                it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text -> text.text == title }
            } ?: return null
            return found.copy(node = generateSequence(found.node) { it.parent }.firstOrNull {
                it.config.contains(SemanticsActions.OnClick)
            } ?: found.node)
        }
        val queryTouches = ArrayList<JSONObject>()
        var reversePhase = 0
        var querySampleCount = 0
        var reopenOpportunityFrame = -1
        var returnOpportunityFrame = -1
        fun interactionEvidence() = JSONObject().put("inputPath", "owned-window-MotionEvent")
            .put("actions", JSONArray(queryTouches)).put("sampledFrames", querySampleCount)
            .put("reopenOpportunityFrame", reopenOpportunityFrame).put("returnOpportunityFrame", returnOpportunityFrame)
        fun targetTouch(action: String, frame: Int, target: ScreenToolsDeviceChecks.Located) {
            val row = JSONObject().put("action", action).put("frame", frame).put("ns", System.nanoTime())
                .put("targetBefore", AppInfoAction.parse(f.currentBody()).target.name)
                .put("menuPresent", findQueryMenuItem("当前前台应用") != null).put("dispatched", false)
            queryTouches += row
            tapNow(target)
            row.put("dispatched", true)
        }
        fun targetProbe(): JSONObject {
            val nodes = f.nodes()
            val tags = nodes.map { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } }
            check(tags.count { it == "reference_input_应用名称" || it == "reference_input_应用包名" } <= 1) {
                "Outgoing query field retained interaction semantics"
            }
            querySampleCount++
            return JSONObject().put("target", AppInfoAction.parse(f.currentBody()).target.name)
                .put("menuPresent", findQueryMenuItem("当前前台应用", nodes) != null).put("phase", reversePhase)
        }
        // A retiring beta01 popup still intercepts touches. Frame 6 is not a dismissal receipt.
        // Use the first observed eligible frame, with exactly one real touch for each step.
        // This remains the bounded case-local draw observer, not a product polling loop.
        val reversed = try {
            drawFrames(f, "query-target-quick-reverse",
                { targetTouch("select-app-name", 0, f.label("应用名称（精确匹配）")) }, ::targetProbe,
                atFrame = { frame ->
                    when (reversePhase) {
                        0 -> if (AppInfoAction.parse(f.currentBody()).target == AppInfoTarget.APP_NAME &&
                            findQueryMenuItem("当前前台应用") == null) {
                            reopenOpportunityFrame = frame
                            reversePhase = 1
                            targetTouch("reopen-query-menu", frame, f.label("查询应用"))
                        }
                        1 -> {
                            check(AppInfoAction.parse(f.currentBody()).target == AppInfoTarget.APP_NAME) {
                                "Query target changed before the return choice"
                            }
                            val option = findQueryMenuItem("包名")
                            if (findQueryMenuItem("当前前台应用") != null && option != null &&
                                option.node.boundsInWindow.width > 8f && option.node.boundsInWindow.height > 8f) {
                                returnOpportunityFrame = frame
                                reversePhase = 2
                                targetTouch("select-package-name", frame, option)
                            }
                        }
                    }
                })
        } finally {
            File(f.directory, f.case + "-query-target-interaction.json").writeText(interactionEvidence().toString(2))
        }
        check(reversePhase == 2 && queryTouches.size == 3 &&
            reversed.any { it.getString("target") == AppInfoTarget.APP_NAME.name } &&
            reversed.last().getString("target") == AppInfoTarget.PACKAGE_NAME.name && f.edit!!.value == beforeSwitch) {
            "Quick query target reversal did not restore the same node draft through an observed reopened menu"
        }
        return JSONObject().put("collapse", major(collapse)).put("expand", major(expand)).put("animationScale", scale.toDouble())
            .put("quickReversalSettled", true).put("queryRetiredAndRestored", true).put("queryTargetReversalSettled", true)
            .put("queryTargetInteraction", interactionEvidence())
    }

    /** Diagnostic receipts, not a replacement for the original height/mid-frame assertions. */
    private fun hostGeometry(f: ScreenToolsDeviceChecks.ConfigurationFixture): JSONObject {
        val nodes = f.nodes()
        fun text(value: String) = nodes.lastOrNull { located ->
            located.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value }
        }?.node
        fun bounds(node: SemanticsNode?): Any {
            if (node == null) return JSONObject.NULL
            val visible = node.boundsInWindow
            return JSONObject().put("id", node.id).put("top", node.positionInWindow.y.toDouble())
                .put("left", node.positionInWindow.x.toDouble()).put("height", node.size.height).put("width", node.size.width)
                .put("visibleTop", visible.top.toDouble()).put("visibleBottom", visible.bottom.toDouble())
                .put("kind", node.config.getOrElse(FormContentKindKey) { "" })
        }
        fun container(title: String) = text(title)?.parent?.let { parent ->
            generateSequence(parent) { it.parent }.firstOrNull {
                it.config.getOrElse(FormContentKindKey) { "" } == FormContentKind.SECTION.name
            }
        }
        val permissionText = text("悬浮窗权限")
        val permission = permissionText?.let { generateSequence(it) { it.parent }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick)
        } }
        val spec = ScreenToolActions.parse(f.currentBody())
        val completion = section(f, "完成方式")
        val rendered = completion.boundsInWindow
        // The legacy layout coordinate stayed constant while the rendered bounds moved.
        // Clipped headings cannot stand in for measured motion: check the full natural size.
        check(completion.size.height > 0 && completion.size.width > 0 &&
            abs(rendered.height - completion.size.height) <= 1f && abs(rendered.width - completion.size.width) <= 1f) {
            "Host-motion heading is clipped; rendered height acceptance is unavailable"
        }
        return JSONObject().put("top", rendered.top.toDouble()).put("layoutTop", completion.positionInWindow.y.toDouble())
            .put("host", spec.host.name).put("windowType", spec.windowType)
            .put("completionTitle", bounds(text("完成方式"))).put("completionContainer", bounds(container("完成方式")))
            .put("windowContainer", bounds(container("窗口"))).put("permissionTextPresent", permissionText != null)
            .put("permissionControl", bounds(permission))
            .put("descriptions", JSONArray(nodes.filter { it.node.config.getOrElse(DescriptionBlock) { false } }
                .map { bounds(it.node) }))
            .put("scroll", JSONArray(nodes.filter { it.node.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                .map { located ->
                    val axis = located.node.config[SemanticsProperties.VerticalScrollAxisRange]
                    JSONObject().put("node", bounds(located.node)).put("value", axis.value().toDouble())
                        .put("maximum", axis.maxValue().toDouble())
                }))
    }

    private fun hostMotion(f: ScreenToolsDeviceChecks.ConfigurationFixture): JSONObject {
        fun probe() = hostGeometry(f)
        f.capture("host-before")
        f.click("宿主身份")
        val show = drawFrames(f, "application-host", { tapNow(f.label("应弦应用")) }, ::probe)
        f.capture("application-host-settled")
        check(ScreenToolActions.parse(f.currentBody()).let { it.host == ScreenToolHost.APPLICATION && it.windowType == 2038 })
        f.click("宿主身份")
        val hide = drawFrames(f, "system-host", { tapNow(f.label("系统宿主")) }, ::probe)
        f.capture("system-host-settled")
        check(ScreenToolActions.parse(f.currentBody()).let { it.host == ScreenToolHost.SYSTEM_SERVER && it.windowType == 2010 })
        val delta = abs(show.first().getDouble("top") - show.last().getDouble("top"))
        check(delta > 16 && abs(hide.last().getDouble("top") - show.first().getDouble("top")) <= 1) {
            "Host-dependent content did not visibly transition and restore its height"
        }
        check(show.drop(1).any { abs(it.getDouble("top") - show.first().getDouble("top")) in 2.0..(delta - 2) })
        val endpoints = listOf(show.first(), show.last(), hide.last())
        val windowHeights = endpoints.map { it.getJSONObject("windowContainer").getInt("height") }
        check(abs(abs(windowHeights[1] - windowHeights[0]) - delta) <= 1 &&
            abs(windowHeights[2] - windowHeights[0]) <= 1) { "Visible heading and window section height disagree" }
        val measured = JSONObject().put("coordinateSpace", "fully-visible-boundsInWindow")
            .put("completionTopPx", JSONArray(endpoints.map { it.getDouble("top") }))
            .put("headingNaturalHeightsPx", JSONArray(endpoints.map { it.getJSONObject("completionTitle").getInt("height") }))
            .put("headingVisibleHeightsPx", JSONArray(endpoints.map {
                val title = it.getJSONObject("completionTitle")
                title.getDouble("visibleBottom") - title.getDouble("visibleTop")
            }))
            .put("windowHeightsPx", JSONArray(windowHeights))
            .put("permissionTextPresent", JSONArray(endpoints.map { it.getBoolean("permissionTextPresent") }))
            .put("sampledFrames", JSONArray(listOf(show.size, hide.size)))
            .put("intermediateFrames", show.drop(1).count {
                abs(it.getDouble("top") - show.first().getDouble("top")) in 2.0..(delta - 2)
            })
        return JSONObject().put("heightDeltaPx", delta).put("hostAndWindowTypePreserved", true)
            .put("finalGeometryRestored", true).put("hostRenderedGeometry", measured)
    }

    private fun imeAndRotation(f: ScreenToolsDeviceChecks.ConfigurationFixture, provider: String): JSONObject {
        val name = fieldName(provider)
        val edit = requireNotNull(f.edit)
        val manager = f.app.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        fun imeBottom(): Int {
            val target = f.field(name)
            val insets = ViewCompat.getRootWindowInsets(target.root)
            return if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true)
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
        }
        fun showIme() {
            f.touch({ f.field(name) })
            f.ui { manager.showSoftInput(f.field(name).root.findFocus(), InputMethodManager.SHOW_IMPLICIT) }
            f.awaitUi("Real docked IME did not compress the owned window") {
                imeBottom() >= 100 * f.field(name).root.resources.displayMetrics.density
            }
            f.reveal { f.tag("reference_input_" + name) }
        }
        val value = if (provider == AppInfoAction.PROVIDER) ScreenToolsDeviceChecks.PACKAGE else "123"
        val trace = ScreenToolsRotationTrace(f, name, value)
        f.ui { f.runner.ownedActivityEvent = trace::observe }
        var failure: Throwable? = null
        try {
            showIme()
            val heights = ArrayList<Int>()
            for (text in listOf("", "123", "English", "中文 abc123", "")) {
                f.setText(name, text)
                f.reveal { f.tag("reference_input_" + name) }
                f.ui { heights += f.tag("reference_input_" + name).node.size.height; fullBounds(f.tag("reference_input_" + name)) }
            }
            check(heights.max() - heights.min() <= 1) { "Floating label/mixed-script input changed its single-line height: $heights" }
            f.setText(name, value)
            f.ui { check(f.field(name).node.config[SemanticsActions.SetSelection].action!!.invoke(1, 2, false)) }
            val before = edit.value
            val selection = TextRange(1, 2)
            fun inspect(suffix: String): JSONObject {
                f.reveal { f.tag("reference_input_" + name) }
                f.checkFont()
                val result = JSONObject()
                f.ui {
                    check(f.field(name).node.config.getOrNull(SemanticsProperties.TextSelectionRange) == selection) { "Input selection was lost" }
                    result.put("imeBottomPx", imeBottom())
                        .put("imeBottomDp", imeBottom() / f.field(name).root.resources.displayMetrics.density.toDouble())
                        .put("input", fullBounds(f.tag("reference_input_" + name)))
                }
                f.capture(suffix + "-input")
                f.reveal { f.tag("node_config_save") }
                f.ui { result.put("save", fullBounds(f.tag("node_config_save"), minTouch = true)) }
                if (f.presentation(edit.value) == NodePresentation.SHEET) {
                    f.reveal { f.tag("node_config_cancel") }
                    f.ui { result.put("cancel", fullBounds(f.tag("node_config_cancel"), minTouch = true)) }
                }
                f.capture(suffix + "-actions")
                return result
            }
            trace.phase("portrait-selection-set")
            val portrait = inspect("portrait-ime")
            trace.phase("portrait-inspected-before-rotation")
            val previous = f.activity
            f.ui { f.runner.ownedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE; f.activity!!.requestedOrientation = f.runner.ownedOrientation }
            f.awaitUi("Owned Activity did not actually recreate in landscape") {
                f.activity !== previous && f.activity?.resources?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                    f.nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_" + name }
            }
            trace.phase("landscape-composed-before-focus")
            check(f.edit === edit && edit.value == before) { "Rotation replaced or published the independent draft" }
            // Request the same input connection without replacing its restored text/selection.
            f.ui {
                f.field(name).node.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
                manager.showSoftInput(f.field(name).root.findFocus(), InputMethodManager.SHOW_IMPLICIT)
            }
            trace.phase("landscape-focus-request-returned")
            f.awaitUi("Landscape IME is floating or absent; compression is not verified") {
                imeBottom() >= 100 * f.field(name).root.resources.displayMetrics.density
            }
            trace.phase("landscape-ime-visible-before-inspect")
            val landscape = inspect("landscape-ime")
            f.ui { manager.hideSoftInputFromWindow(f.field(name).root.windowToken, 0) }
            f.awaitUi("Owned IME did not close") { imeBottom() == 0 }
            val landscapeActivity = f.activity
            f.ui { f.runner.ownedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT; f.activity!!.requestedOrientation = f.runner.ownedOrientation }
            f.awaitUi("Owned Activity did not return to portrait") {
                f.activity !== landscapeActivity && f.activity?.resources?.configuration?.orientation == Configuration.ORIENTATION_PORTRAIT &&
                    f.nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" }
            }
            check(f.edit === edit && edit.value == before && f.parent.working.value.actions.isEmpty())
            return JSONObject().put("portrait", portrait).put("landscape", landscape)
                .put("mixedFontHeightsPx", JSONArray(heights)).put("selectionSurvivedRotation", true)
                .put("sameNodeDraft", true).put("globalSettingsChanged", false)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                f.ui { f.runner.ownedActivityEvent = null }
                trace.write()
            } catch (cleanup: Throwable) {
                val original = failure
                if (original == null) throw cleanup else original.addSuppressed(cleanup)
            }
        }
    }
}
