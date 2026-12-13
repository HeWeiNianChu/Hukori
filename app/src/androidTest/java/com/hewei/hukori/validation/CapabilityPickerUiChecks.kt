package com.hewei.hukori.validation

import android.app.Instrumentation
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Isolated picker fixtures and app-local font/width overrides; no rules are executed. */
object CapabilityPickerUiChecks {
    const val AVAILABILITY_PACKAGE = "com.hewei.hukori.triggercatalog.editorcheck"
    const val FLOW_REVIEW_PACKAGE = "com.hewei.hukori.flow.editorcheck"

    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.picker.editorcheck","com.hewei.hukori.uiinput.editorcheck", AVAILABILITY_PACKAGE, FLOW_REVIEW_PACKAGE))
        val availabilityOnly = runner.targetContext.packageName in setOf(AVAILABILITY_PACKAGE, FLOW_REVIEW_PACKAGE)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val directory = File(app.getExternalFilesDir(null), "picker-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val passed = JSONArray()
        val geometry = JSONObject()
        var activity: MainActivity? = null
        var observation: AutoCloseable? = null
        val oldAppearance = repo.appearance.value
        val oldRecent = repo.catalogPreference("recent")
        val oldCollapsed = CapabilityKind.entries.associateWith(repo::pickerCollapsed)
        val prefix = "picker-owned-${System.currentTimeMillis()}"
        val names = listOf("屏幕亮度", "屏幕状态", "屏幕音量", "关灯", "关屏", "关闭",
            "打开指定应用并传递参数", "调整当前屏幕的显示状态", "显示当前界面的详细通知内容并保留完整标题")
        val definitions = names.mapIndexed { index, name -> CapabilityDefinition(id = "$prefix.$index", name = name,
            description = "说明：$name。此说明用于核对弹窗内容和独立点击区域。", category = "排布验证", keywords = listOf("布局", "layout"),
            icon = "miuix:Settings", script = ScriptNode(source = "true")) }
        val simpleDefinitions = listOf("立即停止", "关闭窗口").mapIndexed { index, name ->
            CapabilityDefinition(id = "$prefix.simple.$index", name = name, description = if (index == 0) "" else name,
                category = "简单项目", script = ScriptNode(source = "true"))
        }
        val direct = newCommandDefinition(true).copy(id = "$prefix.direct", name = "选择页验证",
            actions = listOf(ScriptNode(id = "$prefix.anchor", source = "true")))
        val automatic = newCommandDefinition(false).copy(id = "$prefix.auto", name = "类型验证", enabled = false)
        var kind by mutableStateOf(CapabilityKind.ACTION)
        var opened by mutableStateOf<Route?>(null)
        var libraryMode by mutableStateOf(false)
        var availabilityPage by mutableIntStateOf(0)
        var fontScale by mutableFloatStateOf(1f)
        var contentWidth by mutableIntStateOf(0)
        var backCount = 0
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
            val roots = if (availabilityOnly && android.os.Build.VERSION.SDK_INT >= 29)
                android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
            else listOf(activity!!.window.decorView)
            return roots.flatMap { owner(it)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty() }
        }
        fun node(tag: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }
        fun waitFor(message: String, test: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 12000
            while (true) {
                var ready = false
                ui { ready = test() }
                if (ready) return
                check(SystemClock.uptimeMillis() < deadline) { message }
                SystemClock.sleep(60)
            }
        }
        fun await(tag: String) = waitFor("Missing $tag") { node(tag) != null }
        fun click(tag: String) {
            await(tag)
            ui { check(requireNotNull(node(tag)).config[SemanticsActions.OnClick].action?.invoke() == true) { "Cannot click $tag" } }
            SystemClock.sleep(280)
        }
        fun search(text: String) {
            await("picker_search")
            ui { check(requireNotNull(node("picker_search")).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(text)) == true) }
            SystemClock.sleep(350)
        }
        fun capture(name: String) {
            SystemClock.sleep(220)
            runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
        fun textPresent(text: String) = nodes().any { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == text } }
        fun stableChrome(name: String, change: () -> Unit) {
            val samples = mutableListOf<Pair<Float, Float>>()
            fun sample() {
                val title = nodes().firstOrNull { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "选择${kind.label()}" } }
                val categories = node("picker_categories")
                if (title != null && categories != null) samples += title.boundsInWindow.top to categories.boundsInWindow.top
            }
            val callback = object : android.view.Choreographer.FrameCallback {
                override fun doFrame(time: Long) {
                    sample()
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                }
            }
            ui { sample(); android.view.Choreographer.getInstance().postFrameCallback(callback) }
            try { change(); SystemClock.sleep(450) }
            finally { ui { android.view.Choreographer.getInstance().removeFrameCallback(callback) } }
            check(samples.size >= 5) { "Insufficient chrome frames: $name" }
            check(samples.all { kotlin.math.abs(it.first - samples.first().first) <= 1f && kotlin.math.abs(it.second - samples.first().second) <= 1f }) {
                "Chrome shifted during $name: $samples"
            }
            geometry.put(name, JSONArray(samples.map { listOf(it.first, it.second) }))
        }
        fun selectCategory() = click("picker_filter_category:排布验证")
        fun verifyBounds(name: String, expectMixed: Boolean = false) {
            ui {
                val tiles = nodes().filter { it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("picker_select_$prefix.") }
                check(tiles.size == names.size) { "Expected all fixture tiles, got ${tiles.size}" }
                val area = requireNotNull(node("capability_picker")).boundsInWindow
                tiles.forEach { tile -> check(tile.positionInWindow.x >= area.left && tile.positionInWindow.x + tile.size.width <= area.right + 1f) }
                val rowCounts = tiles.groupBy { kotlin.math.round(it.positionInWindow.y).toInt() }.values.map { it.size }
                if (expectMixed) check(rowCounts.distinct().size >= 2 && rowCounts.any { it >= 3 }) { "Not adaptive: $rowCounts" }
                geometry.put(name, JSONArray(rowCounts))
            }
        }
        try {
            val runtime = EditorUiChecks.FakeRuntime(repo).apply { protocol = 9 }
            repo.runtime.value = runtime
            repo.save(direct)
            repo.save(automatic)
            val previousFixtures = mutableListOf<String>()
            var cursor = ""
            do {
                val page = repo.capabilityQuery(CapabilityQuery(origin = "CUSTOM", cursor = cursor, limit = 100))
                previousFixtures += page.items.filter { it.id.startsWith("picker-owned-") }.map { it.id }
                cursor = page.next
            } while (cursor.isNotEmpty())
            previousFixtures.forEach { repo.archiveCapability(it, true) }
            (definitions + simpleDefinitions).forEach(repo::publishCapability)
            runBlocking {
                repo.edits.open(direct.id, direct, true).declineRecovery()
                repo.edits.open(automatic.id, automatic, true).declineRecovery()
            }
            repo.setCatalogPreference("recent", emptyList())
            CapabilityKind.entries.forEach { repo.setPickerCollapsed(it, emptySet()) }
            repo.setAppearance { it.copy(themeMode = "LIGHT", scalePercent = 100) }
            val vm = HukoriViewModel(app)
            if (availabilityOnly) observation = vm.executions.observe()
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {
                if (availabilityOnly) {
                    activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    if (android.os.Build.VERSION.SDK_INT >= 27) {
                        activity.setTurnScreenOn(true)
                        activity.setShowWhenLocked(true)
                    }
                }
                activity.setContent {
                    val appearance by repo.appearance.collectAsState()
                    val density = LocalDensity.current
                    val holder = rememberSaveableStateHolder()
                    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                        HukoriAppTheme(parseThemeModeOrDefault(appearance.themeMode), appearance = appearance) {
                            Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).semantics { testTagsAsResourceId = true }, contentAlignment = Alignment.TopCenter) {
                                if (opened == null) holder.SaveableStateProvider("${kind.name}:$libraryMode:$availabilityPage") {
                                    val pageTag = "picker_test_page_$availabilityPage"
                                    Box((if (contentWidth == 0) Modifier.fillMaxSize() else Modifier.width(contentWidth.dp).fillMaxHeight())
                                        .semantics { testTag = pageTag }) {
                                        CapabilityCatalogPage(vm, Route.Capabilities(kind,
                                            if (libraryMode) "" else if (kind == CapabilityKind.ACTION) direct.id else automatic.id,
                                            if (kind == CapabilityKind.ACTION) InsertionTarget(kind, "$prefix.anchor", after = false) else InsertionTarget(kind)),
                                            back = { backCount++ }, open = { opened = it })
                                    }
                                } else if (availabilityOnly && opened is Route.CapabilityInstance) {
                                    val route = opened as Route.CapabilityInstance
                                    val edit = remember(route.draftKey) { requireNotNull(repo.edits.nodeEdit(route.draftKey)) }
                                    when (nodePresentation(edit.value, null)) {
                                        NodePresentation.SHEET -> NodeConfigurationSheet(vm, edit) { opened = null }
                                        NodePresentation.PAGE -> NodeConfigurationPage(vm, edit, back = { opened = null },
                                            saved = { opened = null }, open = { error("Unexpected subpage $it") })
                                        NodePresentation.CODE -> error("Unexpected code form")
                                    }
                                } else if (availabilityOnly && opened is Route.Editor) {
                                    HukoriApp(vm, initialRoute = opened as Route.Editor)
                                } else HukoriPage("已选择", back = { opened = null }) { padding ->
                                    TextButton("返回选择", { opened = null }, Modifier.padding(padding).semantics { testTag = "picker_test_return" })
                                }
                            }
                        }
                    }
                }
            }
            if (availabilityOnly) {
                val affected = BuiltinCapabilities.definitions.filter {
                    it.kind == CapabilityKind.TRIGGER && it.trigger?.provider in KeyTriggers.ids + TimeTriggers.ids + ScreenContent.WATCH
                }
                check(affected.size == 7)
                val cases = JSONArray()
                val connected = RuntimeState(connected = true, systemUiConnected = true)
                var callbackRefreshes = 0
                fun runtimeState(value: RuntimeState) {
                    waitFor("ExecutionMonitor did not register its state listener") { runtime.hasExecutionListener }
                    runtime.publishState(value)
                    callbackRefreshes++
                    waitFor("Runtime state did not reach the open catalog through ExecutionMonitor") { vm.state.value == value }
                }
                fun catalogInput(): SemanticsNode? {
                    val pageId = node("picker_test_page_$availabilityPage")?.id ?: return null
                    return nodes().firstOrNull { candidate ->
                        candidate.config.contains(SemanticsActions.SetText) &&
                            generateSequence(candidate) { it.parent }.any { it.id == pageId }
                    }
                }
                fun catalogSearch(value: String) {
                    waitFor("Missing catalog search") { catalogInput() != null }
                    ui { check(requireNotNull(catalogInput())
                        .config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true) }
                    waitFor("Catalog query was not applied: $value / page=$availabilityPage / library=$libraryMode / font=$fontScale") {
                        catalogInput()?.config?.getOrNull(SemanticsProperties.EditableText)?.text == value
                    }
                    SystemClock.sleep(350)
                }
                fun textNode(value: String) = nodes().firstOrNull {
                    it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text -> text.text == value }
                }
                fun clickText(value: String) {
                    ui {
                        var target = requireNotNull(textNode(value))
                        while (!target.config.contains(SemanticsActions.OnClick)) target = requireNotNull(target.parent)
                        check(target.config[SemanticsActions.OnClick].action?.invoke() == true)
                    }
                }
                fun assertNoWarning() { ui {
                    for (warning in listOf("当前系统构建尚未适配", "待适配", "暂不可用", "需连接模块", "需要连接系统模块"))
                        check(!textPresent(warning)) { "Unexpected catalog warning: $warning" }
                } }
                for (library in listOf(false, true)) {
                    for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (scale in listOf(1f, 1.4f)) {
                        runtimeState(connected)
                        repo.setAppearance { it.copy(themeMode = theme) }
                        ui { kind = CapabilityKind.TRIGGER; libraryMode = library; availabilityPage++; fontScale = scale; contentWidth = 0 }
                        await("picker_test_page_$availabilityPage")
                        waitFor("Catalog page missing") { textPresent(if (library) "组件库" else "选择触发器") }
                        for ((index, definition) in affected.withIndex()) {
                            catalogSearch(definition.name)
                            waitFor("Missing ${definition.name} / library=$library / $theme / $scale") { textNode(definition.name) != null }
                            assertNoWarning()
                            ui {
                                val label = requireNotNull(textNode(definition.name))
                                val layouts = mutableListOf<TextLayoutResult>()
                                label.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                                check(layouts.isNotEmpty() && layouts.all { kotlin.math.abs(it.layoutInput.density.fontScale - scale) < .01f }) {
                                    "Label font scale differs from the requested $scale: ${definition.name}"
                                }
                                check(label.boundsInWindow.width > 0 && label.boundsInWindow.left >= 0 &&
                                    label.boundsInWindow.right <= activity!!.window.decorView.width + 1f)
                            }
                            cases.put(JSONObject().put("provider", definition.trigger!!.provider).put("library", library)
                                .put("theme", theme).put("fontScale", scale).put("state", "connected_no_error"))
                            if (index == 0) capture("availability-${if(library) "library" else "picker"}-$theme-$scale")
                            if (theme != "LIGHT" || scale != 1f) continue
                            val provider = definition.trigger!!.provider
                            runtimeState(connected.copy(connected = false))
                            waitFor("Connection hint missing") { textPresent(if (library) "需要连接系统模块" else "需连接模块") }
                            val failure = "适配服务连接失败 / ${definition.name}"
                            val errorKey = when (provider) {
                                in KeyTriggers.ids -> "keys"
                                in TimeTriggers.ids -> "time"
                                ScreenContent.WATCH -> ScreenContent.SUBSCRIPTION_ERROR
                                else -> error("Unexpected trigger $provider")
                            }
                            val errors = mapOf(errorKey to failure)
                            runtimeState(connected.copy(connected = false, errors = errors))
                            waitFor("Source failure missing") { textPresent(if (library) failure else "暂不可用") }
                            if (!library) {
                                click("picker_info_${definition.id}")
                                await("picker_info_confirm")
                                waitFor("Detailed source failure missing") { textPresent(failure) }
                                click("picker_info_confirm")
                            }
                            cases.put(JSONObject().put("provider", provider).put("library", library)
                                .put("state", "connection_and_actual_error_precedence"))
                            runtimeState(connected.copy(errors = errors))
                            val badge = if (library) failure else "暂不可用"
                            waitFor("Active warning must remain when connected") { textPresent(badge) }
                            if (library) {
                                clickText(definition.name)
                                await("picker_test_return")
                                check((opened as Route.CapabilityEditor).id == definition.id)
                                click("picker_test_return")
                            } else {
                                val before = repo.edits.find(automatic.id)!!.working.value
                                val storedBefore = repo.getRule(automatic.id)
                                click("picker_select_${definition.id}")
                                await("node_config_save")
                                val pending = requireNotNull(repo.edits.nodeEdit((opened as Route.CapabilityInstance).draftKey))
                                val trigger = requireNotNull(pending.value.trigger)
                                check(trigger.spec.provider == provider)
                                when (provider) {
                                    in KeyTriggers.ids -> clickText("拦截匹配输入")
                                    ScreenContent.WATCH -> {
                                        clickText("捕获模式")
                                        val otherMode = if (ScreenContent.watch(trigger.spec).mode == ScreenCaptureMode.EVERY_CHANGE) "省电优先" else "及时捕获"
                                        waitFor("Missing screen capture choice") { textNode(otherMode) != null }
                                        clickText(otherMode)
                                    }
                                    else -> ui { pending.update(pending.value.copy(trigger = trigger.copy(enabled = !trigger.enabled))) }
                                }
                                waitFor("Form edit did not reach the child draft") { pending.modified }
                                if (nodePresentation(pending.value, null) == NodePresentation.SHEET) click("node_config_cancel")
                                else {
                                    ui {
                                        val back = nodes().first { "返回" in it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } }
                                        val button = generateSequence(back) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                                        check(button.config[SemanticsActions.OnClick].action?.invoke() == true)
                                    }
                                    click("node_discard_confirm")
                                }
                                waitFor("Child draft survived cancel") { pending.closed && repo.edits.nodeEdit(pending.key) == null }
                                check(repo.edits.find(automatic.id)!!.working.value == before && repo.getRule(automatic.id) == storedBefore) {
                                    "Cancelling modified the parent or persisted rule"
                                }
                            }
                            waitFor("Catalog return lost its active warning") { textNode(definition.name) != null && textPresent(badge) }
                            if (!library && provider in KeyTriggers.ids + ScreenContent.WATCH) {
                                val parent = requireNotNull(repo.edits.find(automatic.id))
                                val parentBefore = parent.working.value
                                val storedBefore = repo.getRule(automatic.id)
                                click("picker_select_${definition.id}")
                                await("node_config_save")
                                val pending = requireNotNull(repo.edits.nodeEdit((opened as Route.CapabilityInstance).draftKey))
                                if (provider in KeyTriggers.ids) clickText("拦截匹配输入") else {
                                    clickText("捕获模式")
                                    waitFor("Missing power-save choice") { textNode("省电优先") != null }
                                    clickText("省电优先")
                                }
                                waitFor("Confirmed fixture did not change the child") { pending.modified }
                                val expected = requireNotNull(pending.value.trigger)
                                click("node_config_save")
                                waitFor("Warning blocked node confirmation") { pending.closed && opened == null }
                                val inserted = parent.working.value.triggerInstances()
                                val previousIds = parentBefore.triggerInstances().map { it.id }.toSet()
                                val added = inserted.filter { it.id !in previousIds }
                                check(inserted.size == previousIds.size + 1 && added.size == 1)
                                check(added.single() == expected.copy(id = added.single().id))
                                check(repo.getRule(automatic.id) == storedBefore) { "Node confirmation published its parent command" }
                                waitFor("Warning disappeared merely because a node was saved") { textPresent(badge) }
                                cases.put(JSONObject().put("provider", provider).put("library", false)
                                    .put("state", "warning_does_not_block_real_node_confirmation"))
                            }
                            runtimeState(connected.copy(errors = mapOf("unrelated.provider" to failure)))
                            waitFor("Source error did not clear") { !textPresent(failure) && !textPresent("暂不可用") }
                            assertNoWarning()
                            cases.put(JSONObject().put("provider", provider).put("library", library).put("errorKey", errorKey)
                                .put("state", if (library) "open_with_warning_and_return" else "open_with_warning_and_cancel_real_form"))
                        }
                    }
                }
                val parent = requireNotNull(repo.edits.find(automatic.id))
                val expected = parent.working.value
                check(expected.triggerInstances().size == 4 && repo.getRule(automatic.id).triggerInstances().isEmpty())
                File(directory, "catalog-before-parent-confirm.json").writeText(JSONObject().put("cases", cases)
                    .put("stage", "catalog_and_node_confirmation_complete").toString(2))
                // Exercise the actual parent Save button, then reread the persistent repository.
                val saveWarnings = (KeyTriggers.ids + ScreenContent.WATCH).associateWith { "会话复核 / 保存时保留来源错误" }
                runtimeState(connected.copy(errors = saveWarnings))
                ui { fontScale = 1f; opened = Route.Editor(automatic.id, false) }
                click("command_save")
                waitFor("Parent confirmation did not close the command") { parent.closed && repo.edits.find(automatic.id) == null }
                val stored = repo.getRule(automatic.id)
                check(stored.triggerInstances() == expected.triggerInstances() && !stored.enabled)
                check(vm.state.value.errors == saveWarnings)
                val reopened = repo.edits.open(automatic.id, stored, true)
                check(reopened.working.value.triggerInstances() == expected.triggerInstances())
                runBlocking { reopened.discard() }
                runtimeState(connected)
                passed.put("seven_trigger_statuses_in_both_catalogs_four_themes_two_font_scales")
                passed.put("actual_errors_connection_hints_and_unrelated_failure_isolation")
                passed.put("seven_trigger_warning_selection_real_form_discard_and_library_return")
                passed.put("four_trigger_warning_real_node_confirm_parent_confirm_and_persistent_reopen")
                passed.put("runtime_callback_and_execution_monitor_refresh_update_both_open_catalogs")
                File(directory, "result.json").writeText(JSONObject().put("passed", passed).put("cases", cases).put("failed", 0)
                    .put("runtimeCallbackRefreshes", callbackRefreshes)
                    .put("fingerprint", android.os.Build.FINGERPRINT).put("sdk", android.os.Build.VERSION.SDK_INT).toString(2))
                runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_PICKER_UI failed=0 evidence=${directory.absolutePath}"); putString("directory", directory.absolutePath) })
                return
            }
            await("picker_filter_category:排布验证")
            selectCategory()
            await("picker_tile_${definitions[0].id}")
            verifyBounds("normal", expectMixed = true)
            ui { check(!textPresent("收藏") && !textPresent("筛选")) }
            capture("01-adaptive-light")
            passed.put("content_measured_flow_and_no_favorites")
            ui {
                val firstRow = definitions.take(3).map { requireNotNull(node("picker_select_${it.id}")).boundsInWindow }
                check(firstRow.all { kotlin.math.abs(it.top - firstRow.first().top) <= 1f }) { "Four-character items must fit three across: $firstRow" }
                val help = requireNotNull(node("picker_info_${definitions[0].id}")).boundsInWindow
                check(help.height < firstRow.first().height * .85f) { "Help feedback is too tall" }
            }
            // A press on the main label also paints the trailing help region.
            var tile=androidx.compose.ui.geometry.Rect.Zero
            var help=androidx.compose.ui.geometry.Rect.Zero
            ui {
                tile=requireNotNull(node("picker_select_${definitions[0].id}")).boundsInWindow
                help=requireNotNull(node("picker_info_${definitions[0].id}")).boundsInWindow
            }
            val beforePress=runner.uiAutomation.takeScreenshot()!!
            val sampleX=(help.right-5).toInt();val sampleY=help.center.y.toInt()
            val originalColor=beforePress.getPixel(sampleX,sampleY);beforePress.recycle()
            val downAt=SystemClock.uptimeMillis()
            fun pointer(action:Int) {android.view.MotionEvent.obtain(downAt,SystemClock.uptimeMillis(),action,tile.left+12,tile.center.y,0).let { runner.sendPointerSync(it);it.recycle() }}
            pointer(android.view.MotionEvent.ACTION_DOWN)
            try {
                SystemClock.sleep(160)
                val pressed=runner.uiAutomation.takeScreenshot()!!
                check(pressed.getPixel(sampleX,sampleY)!=originalColor){"Press did not cover trailing help region"}
                File(directory,"01a-whole-card-pressed.png").outputStream().use{pressed.compress(Bitmap.CompressFormat.PNG,100,it)};pressed.recycle()
            } finally {pointer(android.view.MotionEvent.ACTION_CANCEL)}
            passed.put("main_press_covers_trailing_help_region")
            stableChrome("search_focus") { click("picker_search") }
            stableChrome("search_cancel") { click("picker_search_cancel") }
            passed.put("fixed_title_search_focus_cancel_and_compact_four_character_row")
            click("picker_filter_category:简单项目")
            await("picker_tile_${simpleDefinitions.first().id}")
            ui { simpleDefinitions.forEach {
                check(node("picker_info_${it.id}") == null)
                val tile=requireNotNull(node("picker_select_${it.id}")).boundsInWindow
                val icon=requireNotNull(node("picker_icon_${it.id}")).boundsInWindow
                val label=requireNotNull(node("picker_label_${it.id}")).boundsInWindow
                check(kotlin.math.abs((icon.left-tile.left)-(tile.right-label.right))<=2f){"Uneven tile padding: $tile / $icon / $label"}
            } }
            selectCategory()
            passed.put("empty_and_repeated_descriptions_have_no_help_slot")


            val before = repo.edits.find(direct.id)!!.working.value.actions
            click("picker_info_${definitions[0].id}")
            await("picker_info_confirm")
            ui { check(textPresent(definitions[0].description)) }
            check(repo.edits.find(direct.id)!!.working.value.actions == before)
            capture("02-description")
            click("picker_info_confirm")
            passed.put("description_is_independent_and_does_not_insert")

            click("picker_group_category:排布验证")
            waitFor("Group did not collapse") { node("picker_tile_${definitions[0].id}") == null }
            search("layout")
            await("picker_tile_${definitions[0].id}")
            click("picker_search_cancel")
            waitFor("Collapsed state was not restored") { node("picker_tile_${definitions[0].id}") == null }
            check("category:排布验证" in repo.pickerCollapsed(CapabilityKind.ACTION))
            selectCategory()
            await("picker_tile_${definitions[0].id}")
            passed.put("collapse_persistence_and_search_temporary_expansion")

            search("JavaScript")
            waitFor("Category leaked a global result") { textPresent("没有匹配的动作") }
            click("picker_filter_all")
            await("picker_tile_builtin.action.js")
            search("does not exist")
            waitFor("Empty result missing") { textPresent("没有匹配的动作") }
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitFor("Back did not cancel search") { node("picker_search_cancel") == null }
            check(backCount == 0)
            passed.put("scoped_search_global_filter_and_back_cancels_query")

            selectCategory()
            click("picker_select_${definitions[0].id}")
            await("picker_test_return")
            val pendingRoute = opened as Route.CapabilityInstance
            val pending = requireNotNull(repo.edits.nodeEdit(pendingRoute.draftKey))
            check(repo.edits.find(direct.id)!!.working.value.actions == before)
            check(pendingRoute.instanceId == pending.id)
            runBlocking { pending.confirm() }
            val inserted = repo.edits.find(direct.id)!!.working.value.actions
            check(inserted.size == before.size + 1 && inserted.first().component?.id == definitions[0].id && inserted[1].id == "$prefix.anchor")
            click("picker_test_return")
            await("picker_tile_${definitions[0].id}")
            click("picker_select_${definitions[1].id}")
            await("picker_test_return")
            runBlocking { requireNotNull(repo.edits.nodeEdit((opened as Route.CapabilityInstance).draftKey)).confirm() }
            click("picker_test_return")
            click("picker_filter_recent")
            ui {
                val first = requireNotNull(node("picker_tile_${definitions[1].id}")).boundsInWindow
                val second = requireNotNull(node("picker_tile_${definitions[0].id}")).boundsInWindow
                check(first.top < second.top || first.left < second.left)
            }
            capture("03-recent")
            passed.put("insertion_target_return_state_and_recent_order")

            for (next in listOf(CapabilityKind.TRIGGER, CapabilityKind.CONDITION)) {
                ui { kind = next }
                waitFor("Picker type did not change") { textPresent("选择${next.label()}") }
                await("picker_search")
                search(if (next == CapabilityKind.TRIGGER) "广播" else "MVEL")
                val id = if (next == CapabilityKind.TRIGGER) "builtin.trigger.broadcast" else "builtin.condition.mvel"
                await("picker_info_$id")
                click("picker_info_$id")
                await("picker_info_confirm")
                capture("04-${next.name.lowercase()}-info")
                click("picker_info_confirm")
                click("picker_select_$id")
                await("picker_test_return")
                check((opened as Route.CapabilityInstance).kind == next)
                val parentBefore = repo.edits.find(automatic.id)!!.working.value
                runBlocking { requireNotNull(repo.edits.nodeEdit((opened as Route.CapabilityInstance).draftKey)).discard() }
                check(repo.edits.find(automatic.id)!!.working.value == parentBefore)
                click("picker_test_return")
            }
            passed.put("trigger_and_condition_share_picker_and_cancel_without_insertion")

            ui { kind = CapabilityKind.ACTION }
            waitFor("Action query was not restored independently") {
                textPresent("选择动作") && node("picker_search")?.config?.getOrNull(SemanticsProperties.EditableText)?.text == ""
            }
            selectCategory()
            repo.setAppearance { it.copy(themeMode = "DARK") }
            ui { fontScale = 1.5f; contentWidth = 320 }
            SystemClock.sleep(500)
            verifyBounds("large_narrow")
            capture("05-dark-large-narrow")
            passed.put("dark_large_font_and_narrow_layout_without_overflow")
            stableChrome("large_search_focus") { click("picker_search") }
            stableChrome("large_search_cancel") { click("picker_search_cancel") }
            var pinnedTitleTop = 0f
            fun titleTop() = nodes().first { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text -> text.text == "选择动作" } }.boundsInWindow.top
            ui { pinnedTitleTop = titleTop() }
            ui { check(requireNotNull(node("capability_picker")).config[SemanticsActions.ScrollBy].action?.invoke(0f, 450f) == true) }
            SystemClock.sleep(500)
            var scrollBefore = 0f
            ui { scrollBefore = requireNotNull(node("capability_picker")).config[SemanticsProperties.VerticalScrollAxisRange].value() }
            check(scrollBefore > 0f)
            ui { check(kotlin.math.abs(titleTop() - pinnedTitleTop) <= 1f) { "Title moved with list scroll" } }
            passed.put("large_font_focus_cancel_and_title_pinned_during_scroll")
            click("picker_select_${definitions.last().id}")
            await("picker_test_return")
            runBlocking { requireNotNull(repo.edits.nodeEdit((opened as Route.CapabilityInstance).draftKey)).discard() }
            click("picker_test_return")
            await("capability_picker")
            SystemClock.sleep(300)
            ui { check(kotlin.math.abs(requireNotNull(node("capability_picker")).config[SemanticsProperties.VerticalScrollAxisRange].value() - scrollBefore) < .001f) }
            passed.put("selection_return_restores_scroll_position")
            File(directory, "geometry.json").writeText(geometry.toString(2))
            File(directory, "result.json").writeText(JSONObject().put("passed", passed).put("failed", 0).toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_PICKER_UI failed=0"); putString("directory", directory.absolutePath) })
        } catch (failure: Throwable) {
            capture("failure")
            File(directory, "result.json").writeText(JSONObject().put("passed", passed).put("failed", 1).put("error", failure.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_PICKER_UI failed=1 evidence=${directory.absolutePath}\n${failure.stackTraceToString()}"); putString("directory", directory.absolutePath) })
        } finally {
            observation?.close()
            activity?.let { ui { it.finish() } }
            repo.setAppearance { oldAppearance }
            repo.setCatalogPreference("recent", oldRecent)
            oldCollapsed.forEach { (type, groups) -> repo.setPickerCollapsed(type, groups) }
            (definitions + simpleDefinitions).forEach { runCatching { repo.archiveCapability(it.id, true) } }
        }
    }
}
