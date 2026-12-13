package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.dialog.DialogContent
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*

/** UI fixtures in the owned package only; never invokes a capability or framework bridge. */
object UiCorrectionChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.mishka.editorcheck","com.hewei.hukori.completion.editorcheck","com.hewei.hukori.uicorrection.editorcheck","com.hewei.hukori.disclosure.editorcheck"))
        val app = runner.targetContext.applicationContext as HukoriApplication
        val directory = File(app.getExternalFilesDir(null), "ui-correction-${System.currentTimeMillis()}").apply { mkdirs() }
        val passed = JSONArray()
        val geometry = JSONArray()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            File(directory, "uncaught.txt").writeText(error.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_UI_CORRECTION uncaught=1 dir=$directory\n") })
            Runtime.getRuntime().halt(2)
        }
        var activity: MainActivity? = null
        var host by mutableStateOf("page")
        var theme by mutableStateOf("LIGHT")
        var large by mutableStateOf(false)
        var multiline by mutableStateOf(false)
        var text by mutableStateOf("")
        var selection by mutableStateOf(TextFieldValue(""))
        var editorKey by mutableStateOf("")
        var command by mutableStateOf(false)
        var current by mutableStateOf<NodeEditSession?>(null)
        var runtimeSpec by mutableStateOf(DialogSpec(kind = DialogKind.INPUT))
        var density = 1f
        val vm = HukoriViewModel(app)
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (caught: Throwable) { error = caught } }
            error?.let { throw it }
        }
        data class Located(val root: View, val node: SemanticsNode)
        fun nodes(): List<Located> {
            fun owner(view: View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            val roots = if (android.os.Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(activity!!.window.decorView)
            return roots.filter { it.isShown }.flatMap { root ->
                owner(root)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty().filter { node ->
                    generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
                }.map { Located(root, it) }
            }
        }
        fun find(tag: String) = nodes().lastOrNull { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
        fun field(tag: String) = requireNotNull(find(tag)) { "Missing $tag" }.node
        fun bounds(tag: String) = field(tag).boundsInRoot
        fun label(tag: String, value: String): SemanticsNode {
            val parent = field(tag)
            return nodes().map { it.node }.single { candidate ->
                candidate.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } &&
                    generateSequence(candidate.parent) { it.parent }.any { it.id == parent.id }
            }
        }
        fun layout(node: SemanticsNode): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            check(node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true)
            return layouts.single()
        }
        fun await(message: String, predicate: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 12000
            while (true) { var ok = false; ui { ok = predicate() }; if (ok) return; check(SystemClock.uptimeMillis() < until) { message }; SystemClock.sleep(40) }
        }
        fun click(tag: String) { await("Missing click $tag") { find(tag) != null }; ui { check(field(tag).config[SemanticsActions.OnClick].action?.invoke() == true) }; SystemClock.sleep(450) }
        fun set(tag: String, value: String) { ui { check(field(tag).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true) }; SystemClock.sleep(400) }
        fun capture(name: String) {
            runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
        }
        fun glyphSize(tag: String): Pair<Int, Int> {
            var region = Rect.Zero
            ui {
                val located = requireNotNull(find(tag))
                val origin = IntArray(2)
                located.root.getLocationOnScreen(origin)
                val r = located.node.boundsInRoot
                region = Rect(r.left + origin[0], r.top + origin[1], r.right + origin[0], r.bottom + origin[1])
            }
            val bitmap = requireNotNull(runner.uiAutomation.takeScreenshot())
            var left = bitmap.width; var top = bitmap.height; var right = -1; var bottom = -1
            for (y in region.top.toInt().coerceAtLeast(0) until region.bottom.toInt().coerceAtMost(bitmap.height))
                for (x in region.left.toInt().coerceAtLeast(0) until region.right.toInt().coerceAtMost(bitmap.width)) {
                    val pixel = bitmap.getPixel(x, y)
                    if (android.graphics.Color.red(pixel) < 128 && android.graphics.Color.green(pixel) < 128 && android.graphics.Color.blue(pixel) < 128) {
                        left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
                    }
                }
            bitmap.recycle()
            check(right >= left && bottom >= top) { "No visible glyph in $tag: $region" }
            return right - left + 1 to bottom - top + 1
        }
        fun stable(a: Rect, b: Rect, context: String) {
            check(abs(a.top - b.top) <= 1f && abs(a.bottom - b.bottom) <= 1f) { "$context moved: $a -> $b" }
        }
        try {
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui { activity!!.setContent {
                val original = LocalDensity.current
                density = original.density
                CompositionLocalProvider(LocalDensity provides Density(original.density, if (large) 1.4f else 1f)) {
                    HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                        val stack = rememberNavBackStack<Route>(Route.Editor("ui-correction", false))
                        NavDisplay(stack, onBack = {}) { entry<Route.Editor> { Scaffold {
                            val inputs: @Composable () -> Unit = {
                                Column(Modifier.fillMaxWidth().testTag("field_body"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    HukoriTextField(text, { text = it }, Modifier.fillMaxWidth().testTag("string_field"), label = "文本提示", singleLine = !multiline)
                                    HukoriTextField(selection, { selection = it }, Modifier.fillMaxWidth().testTag("value_field"), label = "引用提示", singleLine = !multiline)
                                }
                            }
                            when (host) {
                                "page" -> Column(Modifier.fillMaxSize().padding(top = 100.dp, start = 12.dp, end = 12.dp)) { inputs() }
                                "window" -> FormDialog(true, Modifier.testTag("surface"), title = "输入验证", onDismissRequest = {}) {
                                    // Dialog creates a separate Android composition and replaces LocalDensity.
                                    // Apply the requested scale inside that window, then assert the actual text density.
                                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, if (large) 1.4f else 1f)) {
                                        inputs(); TextButton("确定", {})
                                    }
                                }
                                "overlay" -> FormOverlayDialog(true, Modifier.testTag("surface"), title = "输入验证", onDismissRequest = {}) { inputs(); TextButton("确定", {}) }
                                "runtime" -> DialogContent(runtimeSpec, appearance = AppearancePreferences(themeMode = theme), finish = {}, preview = true)
                                "editor" -> key(editorKey) { CommandEditor(vm, Route.Editor(editorKey, command), {}, {}) }
                                "section" -> Column(Modifier.padding(top = 100.dp)) {
                                    FormSection("测试分组") { Text("正文") }
                                    IconButton({}, Modifier.testTag("normal_description_button")) { Icon(ruleIcon("material:ArrowDropDown"), "原尺寸箭头") }
                                }
                                "picker" -> CapabilityPickerPage(vm, Route.Capabilities(CapabilityKind.ACTION, editorKey, InsertionTarget(CapabilityKind.ACTION)), {}, {})
                                "library" -> CapabilityCatalogPage(vm, Route.Capabilities(), {}, {})
                                "node" -> current?.let { NodeConfigurationSheet(vm, it) { current = null } }
                            }
                        } } }
                    }
                }
            } }
            // Labels must remain visible and move, while same-line text never resizes its host.
            for (mode in listOf("page", "window", "overlay")) for (t in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (big in listOf(false, true)) for (multi in listOf(false, true)) {
                ui { host = mode; theme = t; large = big; multiline = multi; text = ""; selection = TextFieldValue("") }
                SystemClock.sleep(600)
                val tags = listOf("string_field" to "文本提示", "value_field" to "引用提示")
                val empty = mutableMapOf<String, Pair<Rect, Float>>()
                ui { tags.forEach { (tag, hint) -> empty[tag] = label(tag, hint).boundsInRoot to layout(label(tag, hint)).layoutInput.style.fontSize.value } }
                var first: List<Rect>? = null
                var firstBaselines: List<Float>? = null
                val samples = JSONArray()
                for (value in listOf("123", "English", "123中", "English中文", "中文")) {
                    ui { text = value; selection = TextFieldValue(value, TextRange(value.length), if (value.contains('中')) TextRange(value.indexOf('中'), value.length) else null) }
                    SystemClock.sleep(350)
                    ui {
                        val regions = tags.map { bounds(it.first) } + bounds(if (mode == "page") "field_body" else "surface")
                        val layouts = tags.map { layout(field(it.first)) }
                        val baselines = layouts.map { it.firstBaseline }
                        val effectiveScales = layouts.map { it.layoutInput.density.fontScale }
                        check(effectiveScales.all { abs(it - if (big) 1.4f else 1f) < 0.001f }) { "Font scale did not reach $mode: $effectiveScales (large=$big)" }
                        first?.zip(regions)?.forEach { (a, b) -> stable(a, b, "$mode/$t/$big/$multi/$value") }
                        firstBaselines?.zip(baselines)?.forEach { (a, b) -> check(abs(a - b) <= 1f) { "Baseline moved: $a -> $b" } }
                        if (first == null) { first = regions; firstBaselines = baselines }
                        tags.forEach { (tag, hint) ->
                            val floated = label(tag, hint)
                            check(floated.boundsInRoot.top < empty.getValue(tag).first.top - density * 3f) { "Label did not float: $tag $mode" }
                            check(layout(floated).layoutInput.style.fontSize.value < empty.getValue(tag).second) { "Label did not shrink" }
                        }
                        samples.put(JSONObject().put("text", value).put("bounds", regions.toString()).put("baselines", baselines.toString()).put("effectiveFontScales", JSONArray(effectiveScales)))
                    }
                }
                if (multi) {
                    var multilineBounds: List<Rect>? = null
                    for (value in listOf("123\n456", "中文\n测试", "English\nText")) {
                        ui { text = value; selection = TextFieldValue(value) }; SystemClock.sleep(350)
                        ui {
                            val regions = tags.map { bounds(it.first) } + bounds(if (mode == "page") "field_body" else "surface")
                            check(regions.first().height > first!!.first().height) { "Multiline no longer grows" }
                            multilineBounds?.zip(regions)?.forEach { (a, b) -> stable(a, b, "multiline") }
                            multilineBounds = regions
                        }
                    }
                }
                if (mode != "page" && !multi) capture("$mode-$t-$big-floating")
                ui { text = ""; selection = TextFieldValue("") }; SystemClock.sleep(400)
                ui { tags.forEach { (tag, hint) -> stable(empty.getValue(tag).first, label(tag, hint).boundsInRoot, "Cleared label") } }
                geometry.put(JSONObject().put("host", mode).put("theme", t).put("large", big).put("multiline", multi).put("samples", samples))
                File(directory, "progress.txt").appendText("$mode/$t/$big/$multi passed\n")
            }
            passed.put("floating_labels_and_same_line_geometry_48_host_theme_scale_line_combinations")
            // Actual input-dialog content, including password masking and a visible dialog boundary.
            for (kind in listOf(DialogFieldKind.TEXT, DialogFieldKind.MULTILINE, DialogFieldKind.PASSWORD)) {
                ui { host = "runtime"; large = false; theme = "LIGHT"; runtimeSpec = DialogSpec(kind = DialogKind.INPUT, title = "输入对话框", fields = listOf(DialogField("input1", "名称", hint = "输入提示", kind = kind))) }
                await("Runtime field missing") { find("dialog_field_input1") != null }; SystemClock.sleep(500)
                var before: Rect? = null
                for (value in listOf("123", "123中文", "English中文")) {
                    set("dialog_field_input1", value)
                    ui { before?.let { stable(it, bounds("dialog_content"), "Runtime $kind") }; before = bounds("dialog_content"); label("dialog_field_input1", "输入提示") }
                }
                capture("runtime-${kind.name.lowercase()}")
            }
            passed.put("runtime_dialog_floating_hint_height_and_password")
            // Real node form with IME open, selection and cancellation; parent must remain untouched.
            val id = "ui-correction-${UUID.randomUUID()}"
            val rule = RuleDefinition(id = id, name = "验证", hook = null, automatic = true, actions = emptyList())
            app.repository.save(rule)
            val parent = app.repository.edits.open(id, rule, true)
            runBlocking { parent.declineRecovery() }
            val edit = app.repository.edits.beginNode(id, NodeFragment(CapabilityKind.ACTION, node = ScriptNode(provider = ToastCapability.SHOW)), InsertionTarget(CapabilityKind.ACTION))
            ui { current = edit; host = "node" }
            await("Node form missing") { find("reference_input_文本") != null }
            click("reference_input_文本")
            await("IME did not open") { nodes().any { ViewCompat.getRootWindowInsets(it.root)?.isVisible(WindowInsetsCompat.Type.ime()) == true } }
            set("reference_input_文本", "123")
            var dialogBefore = Rect.Zero
            ui { dialogBefore = bounds("node_configuration_dialog") }
            set("reference_input_文本", "123中文")
            ui { stable(dialogBefore, bounds("node_configuration_dialog"), "Node IME"); label("reference_input_文本", "文本"); check(field("reference_input_文本").config[SemanticsActions.SetSelection].action?.invoke(1, 3, false) == true) }
            capture("node-ime-floating")
            click("input_tools_文本")
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); SystemClock.sleep(500)
            click("node_config_cancel"); await("Node did not cancel") { edit.closed }
            check(parent.working.value.actions.isEmpty())
            passed.put("ime_dialog_geometry_selection_tools_cancel")
            ui { current = null; host = "section" }
            SystemClock.sleep(600)
            ui { check(abs(field("form_expansion_chevron").size.width - density * 20) <= 1) }
            val normalGlyph = glyphSize("normal_description_button")
            capture("normal-section-chevron"); click("form_section_测试分组"); capture("normal-section-expanded")
            for (direct in listOf(false, true)) {
                val key = "$id-$direct"
                val definition = rule.copy(id = key, automatic = !direct, name = "123")
                app.repository.save(definition)
                val session = app.repository.edits.open(key, definition, true)
                runBlocking { session.declineRecovery() }
                ui { editorKey = key; command = direct; host = "editor" }
                await("Editor missing") { find("command_description_toggle") != null }; SystemClock.sleep(600)
                var before = Rect.Zero
                ui {
                    before = bounds("command_description_toggle")
                    check(abs(before.width - density * 40) <= 1 && abs(before.height - density * 40) <= 1) { "Description button enlarged: $before" }
                    val title = bounds("command_title")
                    check(before.left >= title.left && before.right <= title.right + 1 && before.top >= title.top && before.bottom <= title.bottom + 1) { "Description button left the title field" }
                    check(find("command_description") == null) { "Empty description must start collapsed for both editors" }
                }
                val enlargedGlyph = glyphSize("command_description_toggle")
                check(abs(enlargedGlyph.first - normalGlyph.first * 1.2f) <= 2f && abs(enlargedGlyph.second - normalGlyph.second * 1.2f) <= 2f) { "Unexpected glyph scale: $normalGlyph -> $enlargedGlyph" }
                geometry.put(JSONObject().put("command", direct).put("button", before.toString()).put("normalGlyph", normalGlyph.toString()).put("enlargedGlyph", enlargedGlyph.toString()))
                capture("editor-$direct-before"); click("command_description_toggle")
                ui { stable(before, bounds("command_description_toggle"), "Description button"); check(bounds("command_description_toggle").width == before.width) }
                capture("editor-$direct-toggled")
                ui { host = "section" }; SystemClock.sleep(300); runBlocking { session.discard() }
            }
            passed.put("command_description_title_trailing_40dp_both_editors_glyph_scale_1_2")
            ui { editorKey = id; host = "picker" }
            await("Picker groups missing") { nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("picker_group_chevron_") } }
            ui { nodes().filter { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("picker_group_chevron_") }.forEach { check(abs(it.node.size.width - density * 20) <= 1) } }
            capture("picker-normal-chevrons")
            ui { host = "library" }; await("Library missing") { find("form_expansion_chevron") != null }
            ui { check(abs(field("form_expansion_chevron").size.width - density * 20) <= 1) }; capture("library-normal-chevron")
            passed.put("picker_and_library_normal_chevrons")
            File(directory, "result.json").writeText(JSONObject().put("passed", passed).put("geometry", geometry).toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_UI_CORRECTION passed=${passed.length()} dir=$directory\n") })
        } catch (error: Throwable) {
            File(directory, "failure.txt").writeText(error.stackTraceToString())
            File(directory, "partial-result.json").writeText(JSONObject().put("passed", passed).put("geometry", geometry).toString(2))
            capture("failure")
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_UI_CORRECTION failed=1 dir=$directory ${error.message}\n") })
        } finally { ui { activity?.finish() }; Thread.setDefaultUncaughtExceptionHandler(previous) }
    }
}
