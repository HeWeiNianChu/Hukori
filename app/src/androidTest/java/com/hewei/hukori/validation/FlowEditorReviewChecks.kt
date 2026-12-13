package com.hewei.hukori.validation

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real editor routes in the owned UI package. Never executes a rule or changes device settings. */
object FlowEditorReviewChecks {
    fun run(runner: Instrumentation, directory: File): JSONObject {
        check(runner.targetContext.packageName == "com.hewei.hukori.flow.editorcheck")
        check(android.os.Build.VERSION.SDK_INT >= 29) { "Window inspection requires an authorized API 29+ test phone" }
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val oldAppearance = repo.appearance.value
        val oldRuntime = repo.runtime.value
        val checks = JSONArray()
        val problems = JSONArray()
        val geometry = JSONArray()
        val result = JSONObject().put("checks", checks).put("problems", problems).put("geometry", geometry)
        directory.mkdirs()
        var activity: MainActivity? = null
        var fontScale by mutableFloatStateOf(1f)
        var narrow by mutableStateOf(false)
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (failure: Throwable) { error = failure } }
            error?.let { throw it }
        }
        fun nodes(): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
                .flatMap { owner(it)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty() }
                .filter { node -> generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics } }
        }
        fun tag(value: String) = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == value }
        fun label(value: String) = nodes().lastOrNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true }
        fun await(reason: String, test: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15000
            while (true) {
                var ready = false
                ui { ready = test() }
                if (ready) return
                check(SystemClock.uptimeMillis() < deadline) { reason }
                SystemClock.sleep(60)
            }
        }
        fun tap(value: String, find: () -> SemanticsNode? = { tag(value) }) {
            await("Missing $value") { find() != null }
            ui { check(generateSequence(find()) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                .config[SemanticsActions.OnClick].action?.invoke() == true) }
            runner.waitForIdleSync(); SystemClock.sleep(400)
        }
        fun text(value: String) = tap(value) { label(value) }
        fun field(title: String): SemanticsNode? = nodes().firstOrNull { n ->
            n.config.contains(SemanticsActions.SetText) &&
                (title in n.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } ||
                    nodes().any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true &&
                        generateSequence(child) { it.parent }.any { it.id == n.id } })
        }
        fun enter(title: String, value: String) {
            await("Missing input $title") { field(title) != null }
            ui { check(requireNotNull(field(title)).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true) }
            SystemClock.sleep(150)
        }
        fun edit(): NodeEditSession = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
            .single { it.startsWith("node_editor_") }.removePrefix("node_editor_").let { requireNotNull(repo.edits.nodeEdit(it)) }
        fun tabNode(title: String) = generateSequence(label(title)) { it.parent }.firstOrNull { it.config.contains(SemanticsProperties.Selected) }
        fun bitmap(): Bitmap {
            val done = CountDownLatch(1)
            var image: Bitmap? = null
            var status = -1
            ui {
                val current = requireNotNull(activity)
                image = Bitmap.createBitmap(current.window.decorView.width, current.window.decorView.height, Bitmap.Config.ARGB_8888)
                android.view.PixelCopy.request(current.window, requireNotNull(image), { status = it; done.countDown() },
                    android.os.Handler(android.os.Looper.getMainLooper()))
            }
            if (!done.await(4, TimeUnit.SECONDS) || status != android.view.PixelCopy.SUCCESS) {
                image?.recycle(); error("Owned window capture failed: $status")
            }
            return requireNotNull(image)
        }
        fun Bitmap.save(name: String) { File(directory, "$name.png").outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) } }
        fun tabBounds(title: String): Rect { var bounds = Rect.Zero; ui { bounds = requireNotNull(tabNode(title)).boundsInWindow }; return bounds }
        fun colorAtTab(title: String): Int {
            val bounds = tabBounds(title)
            return bitmap().let { image -> try { image.getPixel(bounds.center.x.toInt(), (bounds.top + bounds.height * .12f).toInt()) } finally { image.recycle() } }
        }
        fun press(title: String, name: String) {
            val bounds = tabBounds(title)
            var selected = false
            ui { selected = requireNotNull(tabNode(title)).config[SemanticsProperties.Selected] }
            val before = bitmap().also { it.save("$name-before") }
            val downAt = SystemClock.uptimeMillis()
            val location = IntArray(2)
            ui { activity!!.window.decorView.getLocationOnScreen(location) }
            fun pointer(action: Int) {
                MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action,
                    bounds.center.x + location[0], bounds.center.y + location[1], 0).let { runner.sendPointerSync(it); it.recycle() }
            }
            var changed = 0
            var cornerChanged = false
            try {
                pointer(MotionEvent.ACTION_DOWN); SystemClock.sleep(250)
                val during = bitmap().also { it.save("$name-pressed") }
                try {
                    val y = (bounds.top + bounds.height * .15f).toInt()
                    for (x in (bounds.left + bounds.width * .25f).toInt()..(bounds.right - bounds.width * .25f).toInt())
                        if (before.getPixel(x, y) != during.getPixel(x, y)) changed++
                    cornerChanged = before.getPixel(bounds.left.toInt() + 1, bounds.top.toInt() + 1) !=
                        during.getPixel(bounds.left.toInt() + 1, bounds.top.toInt() + 1)
                } finally { during.recycle() }
            } finally { pointer(MotionEvent.ACTION_CANCEL); SystemClock.sleep(650) }
            val cancelled = bitmap().also { it.save("$name-cancelled") }
            try {
                val x = bounds.center.x.toInt(); val y = (bounds.top + bounds.height * .15f).toInt()
                check(before.getPixel(x, y) == cancelled.getPixel(x, y)) { "Cancelled tab press did not recover: $name" }
                ui { check(requireNotNull(tabNode(title)).config[SemanticsProperties.Selected] == selected) { "Cancelled press selected another tab: $name" } }
                if (changed == 0) problems.put("$name: tab has no transient press feedback")
                if (cornerChanged) problems.put("$name: tab press escaped its visible rounded outline")
                geometry.put(JSONObject().put("name", name).put("pressChangedPixels", changed).put("cornerChanged", cornerChanged))
            } finally { before.recycle(); cancelled.recycle() }
        }
        try {
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = KeyTriggers.MIN_RUNTIME_VERSION }
            val vm = HukoriViewModel(app)
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui { activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setTurnScreenOn(true); activity!!.setShowWhenLocked(true) }
            for (provider in listOf(FlowCapabilities.IF, FlowCapabilities.SWITCH)) {
                val isIf = provider == FlowCapabilities.IF
                val originalSpec = FlowSpec(branches = List(5) { FlowBranch(condition = FlowCondition(
                    node = ScriptNode(language = Language.MVEL, source = "true")),
                    block = FlowBlock(listOf(ScriptNode(language = Language.MVEL, source = "true")))) })
                val node = ScriptNode(provider = provider, configuration = FlowCapabilities.config(originalSpec))
                val fixture = newCommandDefinition(true).copy(name = "会话复核 $provider", enabled = false, actions = listOf(node))
                repo.save(fixture)
                repo.setAppearance { it.copy(themeMode = "LIGHT", scalePercent = 100) }
                ui {
                    narrow = false; fontScale = 1f
                    activity!!.setContent {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                Box(if (narrow) Modifier.width(320.dp).fillMaxHeight() else Modifier.fillMaxSize()) {
                                    key(fixture.id) { HukoriApp(vm, initialRoute = Route.Editor(fixture.id, true)) }
                                }
                            }
                        }
                    }
                }
                tap("node_row_${node.id}")
                var owner: NodeEditSession? = null
                await("Flow editor missing") { runCatching { owner = edit() }.isSuccess }
                fun current() = FlowCapabilities.parse(requireNotNull(owner!!.value.node))
                fun title(id: String) = current().branches.withIndex().first { it.value.id == id }.let { flowBranchLabel(isIf, it.index, it.value) }
                fun scrollTab(id: String) {
                    val index = if (id == "default") current().branches.size else current().branches.indexOfFirst { it.id == id }
                    ui {
                        val tabs = requireNotNull(tag("flow_tabs"))
                        nodes().first { it.config.contains(SemanticsActions.ScrollToIndex) &&
                            generateSequence(it) { p -> p.parent }.any { p -> p.id == tabs.id } }
                            .config[SemanticsActions.ScrollToIndex].action!!.invoke(index)
                    }
                }
                fun select(id: String) {
                    scrollTab(id)
                    val name = if (id == "default") if (isIf) "否则" else "默认分支" else title(id)
                    tap(name) { tabNode(name) }
                    await("Wrong selected branch $name") { tabNode(name)?.config?.getOrNull(SemanticsProperties.Selected) == true }
                    SystemClock.sleep(450)
                }
                val target = originalSpec.branches[3].id
                select(target)
                val selectedColor = colorAtTab(title(target))
                tap("flow_branch_menu"); text("重命名")
                val longName = "需要完整保留的分支名称".repeat(24).take(256)
                enter("名称", longName); text("确定")
                await("Rename changed branch identity") { current().branches.single { it.id == target }.name == longName }
                SystemClock.sleep(700)
                bitmap().let { try { it.save("$provider-renamed") } finally { it.recycle() } }
                if (colorAtTab(title(target)) != selectedColor) problems.put("$provider: selected background moved away from the renamed tab")
                checks.put("$provider: rename retains identity and selection")
                for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (scale in listOf(1f, 1.4f)) {
                    repo.setAppearance { it.copy(themeMode = theme) }
                    ui { narrow = true; fontScale = scale }
                    SystemClock.sleep(700)
                    select(target)
                    ui {
                        val add = requireNotNull(tag("flow_add_branch")).boundsInWindow
                        val tabs = requireNotNull(tag("flow_tabs")).boundsInWindow
                        val selected = requireNotNull(tabNode(title(target))).boundsInWindow
                        check(selected.left >= tabs.left - 1 && selected.right <= add.left + 1)
                        check(add.height > 0 && add.right <= tabs.right + 1)
                        val layouts = mutableListOf<TextLayoutResult>()
                        requireNotNull(label(title(target))).config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                        check(layouts.single().lineCount == 1 && layouts.single().isLineEllipsized(0))
                        check(kotlin.math.abs(layouts.single().layoutInput.density.fontScale - scale) < .01f)
                    }
                    press(title(target), "$provider-$theme-$scale")
                    val other = originalSpec.branches.first().id
                    scrollTab(other)
                    SystemClock.sleep(450)
                    press(title(other), "$provider-$theme-$scale-unselected")
                }
                checks.put("$provider: 320dp / 256-character name / four themes / two font scales / selected and unselected press and cancel")
                ui { narrow = false; fontScale = 1f }; repo.setAppearance { it.copy(themeMode = "LIGHT") }
                SystemClock.sleep(600)
                select(target)
                if (!isIf) {
                    val savedConditions = current().branches.map { it.condition }
                    tap("flow_switch_options"); text("按值")
                    enter("Switch 匹配值", Long.MAX_VALUE.toString())
                    enter("比较值", "2")
                    text("比较方式"); text("数值区间（含边界）")
                    enter("区间上限", "1")
                    select(originalSpec.branches.first().id)
                    tap("node_config_save")
                    await("Invalid branch was not selected") { tabNode(title(target))?.config?.getOrNull(SemanticsProperties.Selected) == true && label("请检查配置") != null }
                    text("继续编辑"); enter("区间上限", "3")
                    check(current().selector == JsonPrimitive(Long.MAX_VALUE))
                    tap("flow_switch_options"); text("按条件")
                    await("Condition mode did not return") { current().mode == FlowMode.CONDITIONS && tag("flow_condition_options") != null }
                    check(current().branches.map { it.condition } == savedConditions)
                    check(current().branches.single { it.id == target }.match.upper == JsonPrimitive(3))
                    checks.put("switch: typed Int64 / mode roundtrip / invalid branch focus / hidden fields retained")
                }
                tap("flow_branch_menu"); text("复制分支")
                val copy = current().branches.last()
                check(copy.id != target && copy.name == longName.take(253) + " 副本" &&
                    copy.condition.id != originalSpec.branches[3].condition.id)
                check(current().branches.single { it.id == target }.name == longName)
                await("Copied branch not selected") { tabNode(title(copy.id))?.config?.getOrNull(SemanticsProperties.Selected) == true }
                tap("flow_branch_menu"); text("停用分支")
                check(!current().branches.last().enabled)
                tap("flow_branch_menu"); text("启用分支")
                tap("flow_branch_menu"); text("删除分支")
                check(current().branches.size == 5 && current().branches.none { it.id == copy.id })
                select(target)
                tap("flow_branch_menu"); text("排序")
                await("Sort page missing") { tag("collection_row_$target") != null }
                ui {
                    val row = requireNotNull(tag("collection_row_$target"))
                    val actions = nodes().first { n -> n.config.contains(SemanticsActions.CustomActions) &&
                        generateSequence(n) { it.parent }.any { it.id == row.id } }.config[SemanticsActions.CustomActions]
                    check(actions.single { it.label == "上移" }.action.invoke())
                }
                tap("collection_save")
                await("Reorder lost the selected stable branch") { current().branches[2].id == target && tabNode(title(target))?.config?.getOrNull(SemanticsProperties.Selected) == true }
                tap("flow_add_branch"); text(if (isIf) "添加否则" else "添加默认分支")
                await("Default missing") { current().fallback != null }
                select("default")
                tap("flow_add_branch"); text(if (isIf) "添加否则如果" else "添加 Case")
                val added = current().branches.last()
                check(current().branches.size == 6 && added.condition.node == null && added.condition.children.isEmpty() && current().fallback != null)
                await("Added branch not selected") { tabNode(title(added.id))?.config?.getOrNull(SemanticsProperties.Selected) == true }
                tap("flow_branch_menu"); text("删除分支")
                select("default"); tap("flow_branch_menu"); text(if (isIf) "删除否则" else "删除默认分支")
                check(current().fallback == null && current().branches.size == 5)
                checks.put("$provider: copy / enable / delete / reorder / add / default stays last")
                val expected = requireNotNull(owner!!.value.node)
                tap("node_config_save")
                await("Node confirmation missing") { tag("command_save") != null && owner!!.closed }
                check(repo.getRule(fixture.id).actions.single() == node)
                tap("command_save")
                await("Parent confirmation missing") { repo.edits.find(fixture.id) == null }
                check(repo.getRule(fixture.id).actions.single() == expected)
                checks.put("$provider: real node and command confirmation / persistent reread")
                ui { activity!!.setContent {} }
            }
            File(directory, "result.json").writeText(result.toString(2))
            check(problems.length() == 0) { "Flow editor review: $problems" }
            return result
        } catch (failure: Throwable) {
            result.put("error", failure.stackTraceToString())
            File(directory, "result.json").writeText(result.toString(2))
            runCatching { bitmap().let { try { it.save("failure") } finally { it.recycle() } } }
            throw failure
        } finally {
            activity?.let { current -> ui { current.setContent {}; current.finish() } }
            repo.setAppearance { oldAppearance }; repo.runtime.value = oldRuntime
        }
    }
}
