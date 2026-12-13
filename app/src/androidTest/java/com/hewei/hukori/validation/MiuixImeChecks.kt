package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.AppearancePreferences
import com.hewei.hukori.model.AppearanceOverride
import com.hewei.hukori.model.UiAppearance
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Small owned fixture: actual docked IME, short-window geometry and late-input cancellation. */
object MiuixImeChecks {
    @JvmStatic fun run(runner: Instrumentation, landscape: Boolean) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.miuixperfcurrenthewei.editorcheck", "com.hewei.hukori.miuixbeta03.editorcheck", "com.hewei.hukori.miuixoverhaul.editorcheck", "com.hewei.hukori.miuixoverhaulhewei.editorcheck"))
        val app = runner.targetContext.applicationContext as Application
        val directory = File(app.getExternalFilesDir(null), "miuix-ime-${System.currentTimeMillis()}").apply { mkdirs() }
        // Publish the owned evidence location before any rendering/native failure.
        runner.sendStatus(0, Bundle().apply { putString("directory", directory.absolutePath) })
        val results = JSONArray()
        var activity: MainActivity? = null
        var render: (() -> Unit)? = null
        var appearance by mutableStateOf(AppearancePreferences())
        var show by mutableStateOf(false)
        var host by mutableStateOf("window")
        var draft by mutableStateOf("")
        var saved = "保存值"
        var callbacks = 0
        var menuShown by mutableStateOf(false)
        var menuSelections = 0
        var density = 1f
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            File(directory, "uncaught.txt").writeText(error.stackTraceToString())
            Runtime.getRuntime().halt(2)
        }
        fun ui(block: () -> Unit) {
            var failure: Throwable? = null
            runner.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
            failure?.let { throw it }
        }
        fun await(message: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15000
            while (true) {
                var ready = false
                ui { ready = condition() }
                if (ready) return
                check(SystemClock.uptimeMillis() < deadline) { message }
                SystemClock.sleep(50)
            }
        }
        data class Located(val root: View, val node: SemanticsNode)
        fun nodes(): List<Located> {
            fun owner(view: View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                owner(root)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
                    .filter { node -> generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics } }
                    .map { Located(root, it) }
            }
        }
        fun field() = nodes().last { it.node.config.contains(SemanticsActions.SetText) }
        fun action(text: String): Located {
            val textNode = nodes().last { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == text } }
            return textNode.copy(node = generateSequence(textNode.node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) })
        }
        // Native selectable semantics include framework click-sound dispatch, which
        // cannot run after its node detaches. Keep the supplied handler to exercise
        // the app's late-action guard after the popup content has been disposed.
        @Suppress("UNCHECKED_CAST")
        fun retainedMenuSelection(node: SemanticsNode): () -> Unit {
            val handlers = node.layoutInfo.getModifierInfo().mapNotNull { info ->
                val inspector = info.modifier as? androidx.compose.ui.platform.InspectableValue
                if (inspector?.nameFallback != "selectable") null
                else inspector.inspectableElements.firstOrNull { it.name == "onClick" }?.value as? (() -> Unit)
            }
            check(handlers.size == 1) { "Expected one native menu handler for node ${node.id}, got ${handlers.size}" }
            return handlers.single()
        }
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) {
                if (value is MainActivity && value !== activity) { activity = value; render?.invoke() }
            }
            override fun onActivityCreated(value: Activity, state: Bundle?) {}
            override fun onActivityStarted(value: Activity) {}
            override fun onActivityPaused(value: Activity) {}
            override fun onActivityStopped(value: Activity) {}
            override fun onActivitySaveInstanceState(value: Activity, state: Bundle) {}
            override fun onActivityDestroyed(value: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(lifecycle)
        var failure: Throwable? = null
        val orientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val configurationOrientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        try {
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {
                render = { val renderActivity = checkNotNull(activity); renderActivity.setContent {
                    density = LocalDensity.current.density
                        HukoriAppTheme(parseThemeModeOrDefault(appearance.themeMode), appearance = appearance) {
                            val dark = appearance.themeMode in setOf("DARK", "MONET_DARK")
                            SideEffect { if (!renderActivity.isFinishing && !renderActivity.isDestroyed) renderActivity.setSystemBarDarkMode(dark) }
                            HukoriPopupScaffold {
                                val body: @Composable () -> Unit = {
                                    FormDialogBody(actions = {
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            TextButton("取消", { show = false }, modifier = Modifier.weight(1f))
                                            TextButton("确定", { saved = draft; show = false }, modifier = Modifier.weight(1f))
                                        }
                                    }) {
                                        HukoriTextField(draft, { draft = it; callbacks++ }, label = "输入", modifier = Modifier.fillMaxWidth())
                                    }
                                }
                                when (host) {
                                    "glass-menu", "ordinary-menu" -> Column(
                                        Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(12.dp),
                                    ) {
                                        HukoriTextField(draft, { draft = it; callbacks++ }, label = "输入", modifier = Modifier.fillMaxWidth())
                                        Spacer(Modifier.weight(1f))
                                        Box(Modifier.align(Alignment.End)) {
                                            TextButton("打开菜单", { menuShown = true })
                                            CommandPopup(menuShown, { menuShown = false }, listOf(DropdownEntry(
                                                List(40) { index -> DropdownItem("菜单条目 $index", onClick = { menuSelections++ }) },
                                            )))
                                        }
                                    }
                                    "theme" -> Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                                        IntegerSliderPreference(title = "主题数值验证", value = 50, range = 0..100, unit = "%",
                                            tag = "ime_theme", preview = {}, save = { saved = it.toString(); callbacks++ })
                                    }
                                    "overlay" -> FormOverlayDialog(show = show, title = "输入验证", scrollHeader = true, onDismissRequest = { show = false }, content = body)
                                    else -> FormDialog(show = show, title = "输入验证", scrollHeader = true, onDismissRequest = { show = false }, content = body)
                                }
                            }
                        }
                } }
                render!!.invoke()
                activity!!.requestedOrientation = orientation
            }
            await("Requested window orientation missing") { activity!!.resources.configuration.orientation == configurationOrientation }
            for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (scale in listOf(1f, 1.4f)) for (dialogHost in listOf("window", "overlay", "theme", "glass-menu", "ordinary-menu")) {
                val id = "$theme-$scale-$dialogHost"
                if (abs(activity!!.resources.configuration.fontScale - scale) > .01f) {
                    val previousActivity = activity
                    ui {
                        activity!!.intent.putExtra("ownedMiuixImeFontScale", scale)
                        activity!!.recreate()
                    }
                    await("Window font override missing $id") {
                        activity !== previousActivity && abs(activity!!.resources.configuration.fontScale - scale) < .01f
                    }
                }
                ui {
                    appearance = AppearancePreferences(themeMode = theme, uiAppearance = UiAppearance.GLASS,
                        menuAppearance = if (dialogHost == "ordinary-menu") AppearanceOverride.ORDINARY else AppearanceOverride.GLASS)
                    host = dialogHost; draft = "123Ag"; show = true; menuShown = false; menuSelections = 0
                }
                if (dialogHost == "theme") {
                    await("Theme input entry missing $id") { nodes().any { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { value -> value.text == "主题数值验证" } } }
                    ui { check(action("主题数值验证").node.config[SemanticsActions.OnClick].action!!.invoke()) }
                }
                await("Field missing $id") { nodes().any { it.node.config.contains(SemanticsActions.SetText) } }
                SystemClock.sleep(400)
                lateinit var input: Located
                var x = 0f
                var y = 0f
                ui {
                    input = field()
                    val screen = IntArray(2).also { input.root.getLocationOnScreen(it) }
                    val window = IntArray(2).also { input.root.getLocationInWindow(it) }
                    val center = input.node.boundsInWindow.center
                    x = center.x + screen[0] - window[0]
                    y = center.y + screen[1] - window[1]
                }
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                await("Docked keyboard missing $id") { ViewCompat.getRootWindowInsets(input.root)?.let { it.isVisible(WindowInsetsCompat.Type.ime()) && it.getInsets(WindowInsetsCompat.Type.ime()).bottom >= 100 * density } == true }
                SystemClock.sleep(500)
                if (dialogHost.endsWith("-menu")) {
                    val tag = if (dialogHost == "glass-menu") "command_glass_popup" else "command_ordinary_popup"
                    val beforeMenu = draft
                    ui { check(action("打开菜单").node.config[SemanticsActions.OnClick].action!!.invoke()) }
                    await("Command menu missing $id") { nodes().any { it.node.config.getOrNull(SemanticsProperties.TestTag) == tag } }
                    SystemClock.sleep(600)
                    var imeBottom = 0
                    var menuBottom = 0f
                    var visibleBottom = 0
                    val readableRows = JSONArray()
                    fun checkReadableMenuRow(index: Int) {
                        val label = "菜单条目 $index"
                        val text = nodes().last { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { value -> value.text == label } }.node
                        val row = action(label).node
                        check(row.boundsInWindow.height >= row.size.height - 1 && row.boundsInWindow.width >= row.size.width - 1) {
                            "Menu row clipped $id/$index: ${row.boundsInWindow} / ${row.size}"
                        }
                        check(text.boundsInWindow.height >= text.size.height - 1 && text.boundsInWindow.width >= text.size.width - 1) {
                            "Menu text clipped $id/$index: ${text.boundsInWindow} / ${text.size}"
                        }
                        readableRows.put(JSONObject().put("index", index).put("rowHeightPx", row.size.height)
                            .put("visibleRowHeightPx", row.boundsInWindow.height).put("textHeightPx", text.size.height)
                            .put("visibleTextHeightPx", text.boundsInWindow.height))
                    }
                    fun menuScroller() = nodes().last { it.node.config.getOrNull(SemanticsProperties.TestTag) == "command_popup" }.node
                    ui {
                        val popup = nodes().last { it.node.config.getOrNull(SemanticsProperties.TestTag) == tag }
                        val insets = requireNotNull(ViewCompat.getRootWindowInsets(popup.root))
                        imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                        check(insets.isVisible(WindowInsetsCompat.Type.ime()) && imeBottom >= 100 * density) {
                            "Menu test lost its docked IME $id"
                        }
                        val frame = android.graphics.Rect().also { popup.root.getWindowVisibleDisplayFrame(it) }
                        val screen = IntArray(2).also { popup.root.getLocationOnScreen(it) }
                        val window = IntArray(2).also { popup.root.getLocationInWindow(it) }
                        // GlassPopup places its panel with a layout modifier whose
                        // OUTER semantics span the host. LayoutInfo coordinates refer
                        // to the inner measured panel, including its real padding.
                        val coordinates = popup.node.layoutInfo.coordinates
                        val bounds = coordinates.boundsInWindow()
                        val uncut = coordinates.boundsInWindow(clipBounds = false)
                        menuBottom = bounds.bottom + screen[1] - window[1]
                        visibleBottom = frame.bottom
                        check(bounds.height > 0 && bounds.height >= uncut.height - 1 && bounds.width >= uncut.width - 1) {
                            "Clipped menu $id: $bounds / $uncut"
                        }
                        check(menuBottom <= visibleBottom + 1 && bounds.top + screen[1] - window[1] >= frame.top - 1) {
                            "Menu outside keyboard-safe window $id: $bounds / $frame"
                        }
                        check(bounds.left + screen[0] - window[0] >= frame.left - 1 &&
                            bounds.right + screen[0] - window[0] <= frame.right + 1) { "Menu exceeds horizontal window $id" }
                        checkReadableMenuRow(0)
                    }
                    runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                        File(directory, "$id.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        bitmap.recycle()
                    }
                    ui {
                        val scroll = menuScroller()
                        check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f,
                            scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()))
                    }
                    await("Menu end did not become reachable $id") {
                        val range = menuScroller().config[SemanticsProperties.VerticalScrollAxisRange]
                        abs(range.value() - range.maxValue()) < 1f
                    }
                    ui { checkReadableMenuRow(39) }
                    runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                        File(directory, "$id-last.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        bitmap.recycle()
                    }
                    ui {
                        val scroll = menuScroller()
                        check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f,
                            -scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()))
                    }
                    await("Menu start did not become reachable $id") {
                        menuScroller().config[SemanticsProperties.VerticalScrollAxisRange].value() < 1f
                    }
                    lateinit var choose: () -> Unit
                    ui {
                        checkReadableMenuRow(0)
                        val item = action("菜单条目 0").node
                        choose = retainedMenuSelection(item)
                        check(item.config[SemanticsActions.OnClick].action!!.invoke())
                        choose()
                        check(menuSelections == 1 && !menuShown) { "Command menu accepted a same-frame duplicate $id" }
                    }
                    await("Command menu retained its exit host $id") { nodes().none { it.node.config.getOrNull(SemanticsProperties.TestTag) == tag } }
                    ui {
                        choose()
                        check(menuSelections == 1 && !menuShown) { "Command menu accepted a duplicate/late selection $id" }
                        check(draft == beforeMenu && saved == "保存值") { "Command menu changed an input draft $id" }
                        show = false; host = "window"
                        app.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.root.windowToken, 0)
                    }
                    await("Keyboard did not hide $id") { ViewCompat.getRootWindowInsets(activity!!.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) != true }
                    results.put(JSONObject().put("id", id).put("imeBottomPx", imeBottom).put("menuBottomPx", menuBottom)
                        .put("visibleBottomPx", visibleBottom).put("renderedFontScale", scale).put("menuAboveIme", true)
                        .put("readableRows", readableRows).put("firstAndLastRowsReadable", true)
                        .put("singleSelection", true).put("lateSelectionRejected", true).put("nativeHostReleased", true).put("draftPreserved", true))
                    continue
                }
                if (dialogHost != "theme") {
                    fun composeView(view: View): View? {
                        if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") return view
                        if (view is ViewGroup) repeat(view.childCount) { composeView(view.getChildAt(it))?.let { return it } }
                        return null
                    }
                    lateinit var connection: android.view.inputmethod.InputConnection
                    ui {
                        check(field().node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("")))
                        connection = requireNotNull(composeView(input.root)?.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                        check(connection.setComposingText("ni", 1))
                    }
                    runner.waitForIdleSync()
                    ui {
                        check(draft == "ni") { "Composing edit did not reach draft $id" }
                        check(field().node.config.getOrNull(SemanticsProperties.TextCompositionRange) != null) { "Model echo cleared composition $id" }
                        appearance = appearance.copy(glassEffectsEnabled = false)
                    }
                    runner.waitForIdleSync()
                    ui {
                        check(field().node.config.getOrNull(SemanticsProperties.TextCompositionRange) != null) { "Appearance recomposition cleared composition $id" }
                        check(connection.commitText("你", 1)); check(connection.finishComposingText())
                    }
                    runner.waitForIdleSync()
                    ui {
                        check(draft == "你") { "Composing commit did not replace preedit $id: $draft" }
                        check(connection.setSelection(0, 1))
                    }
                    runner.waitForIdleSync()
                    ui {
                        check(field().node.config[SemanticsProperties.TextSelectionRange] == androidx.compose.ui.text.TextRange(0, 1))
                        connection.closeConnection()
                        appearance = appearance.copy(glassEffectsEnabled = true)
                        check(field().node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("123Ag")))
                    }
                }
                var latinHeight = 0
                var latinVisibleHeight = 0f
                ui {
                    val current = field().node
                    val layouts = mutableListOf<TextLayoutResult>()
                    check(current.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                    check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - scale) < .01f }) {
                        "Window did not render requested font scale $id: ${layouts.map { it.layoutInput.density.fontScale }}"
                    }
                    latinHeight = current.size.height
                    latinVisibleHeight = current.boundsInWindow.height
                    check(current.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("未保存国Ag")))
                }
                SystemClock.sleep(350)
                var imeBottom = 0
                var mixedVisibleHeight = 0f
                var scrolledForInput = false
                val scrollGeometry = JSONObject().put("id", "$id-input-scroll")
                fun geometry(node: SemanticsNode): JSONObject = JSONObject()
                    .put("size", node.size.toString()).put("visible", node.boundsInWindow.toString())
                    .put("position", node.positionInWindow.toString())
                    .put("unclipped", node.layoutInfo.coordinates.boundsInWindow(clipBounds = false).toString())
                    .put("scrollValue", node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke())
                    .put("scrollMax", node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke())
                ui {
                    val current = field().node
                    // boundsInWindow is clipped by the scroll viewport. Caret reveal may change
                    // that clipping without changing the mixed-font line box or the field size.
                    check(current.size.height == latinHeight) {
                        "Mixed font resized IME field $id: $latinHeight -> ${current.size.height}"
                    }
                    mixedVisibleHeight = current.boundsInWindow.height
                    val scroll = generateSequence(current.parent) { it.parent }
                        .first { it.config.contains(SemanticsActions.ScrollBy) }
                    val viewport = scroll.boundsInWindow
                    scrollGeometry.put("fieldBefore", geometry(current)).put("viewportBefore", geometry(scroll))
                    check(current.size.height <= viewport.height + 1) {
                        File(directory, "$id-viewport-failure.json").writeText(scrollGeometry.toString(2))
                        "Field cannot fit readable viewport $id: field=${current.size.height}px, viewport=${viewport.height}px"
                    }
                    // Compose 1.13 localToRoot may use the cached rect-list offset, while
                    // boundsInWindow walks the actual coordinator/layer chain. In the theme
                    // dialog the former remained 63px behind the rendered field after scroll.
                    // Use the same bounding-box path with clipping disabled to reveal the
                    // whole editor; retain the strict clipped-height assertion below.
                    val rendered = current.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
                    check(abs(rendered.height - current.size.height) <= 1f &&
                        abs(rendered.width - current.size.width) <= 1f) {
                        "Input coordinate owner differs $id: rendered=$rendered, size=${current.size}"
                    }
                    val top = rendered.top
                    val bottom = rendered.bottom
                    val delta = when {
                        bottom > viewport.bottom -> bottom - viewport.bottom
                        top < viewport.top -> top - viewport.top
                        else -> 0f
                    }
                    scrollGeometry.put("requestedDelta", delta)
                    if (abs(delta) > 1f) {
                        check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, delta))
                        scrolledForInput = true
                    }
                    imeBottom = ViewCompat.getRootWindowInsets(input.root)!!.getInsets(WindowInsetsCompat.Type.ime()).bottom
                }
                SystemClock.sleep(350)
                ui {
                    val current = field().node
                    scrollGeometry.put("fieldAfter", geometry(current)).put("ancestorsAfter", JSONArray().apply {
                        generateSequence(current.parent) { it.parent }.forEach { put(geometry(it)) }
                    })
                    results.put(scrollGeometry)
                    check(current.boundsInWindow.height >= current.size.height - 1) {
                        "Unreadable field $id: visible=${current.boundsInWindow}, size=${current.size}"
                    }
                    check(current.config.getOrElse(SemanticsProperties.Focused) { false }) { "Input lost focus $id" }
                    if (dialogHost != "theme") {
                    val label = nodes().last { located -> located.node.config
                        .getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "输入" } }.node
                    // Native TextField draws the fixed-size label through a scale layer.
                    // Compare its visible bounds with the transformed, unclipped corners,
                    // not with the larger pre-transform layout size.
                    val coordinates = label.layoutInfo.coordinates
                    val corners = listOf(
                        androidx.compose.ui.geometry.Offset.Zero,
                        androidx.compose.ui.geometry.Offset(label.size.width.toFloat(), 0f),
                        androidx.compose.ui.geometry.Offset(0f, label.size.height.toFloat()),
                        androidx.compose.ui.geometry.Offset(label.size.width.toFloat(), label.size.height.toFloat()),
                    ).map(coordinates::localToWindow)
                    val rendered = androidx.compose.ui.geometry.Rect(
                        corners.minOf { it.x }, corners.minOf { it.y },
                        corners.maxOf { it.x }, corners.maxOf { it.y },
                    )
                    val visible = label.boundsInWindow
                    check(rendered.height >= 8 * density && visible.left <= rendered.left + 1 &&
                        visible.top <= rendered.top + 1 && visible.right >= rendered.right - 1 &&
                        visible.bottom >= rendered.bottom - 1) {
                        "Floating label clipped $id: visible=$visible, rendered=$rendered, layout=${label.size}"
                    }
                    results.put(JSONObject().put("id", "$id-label").put("layoutHeightPx", label.size.height)
                        .put("renderedHeightPx", rendered.height).put("visibleHeightPx", visible.height))
                    }
                }
                runner.uiAutomation.takeScreenshot()?.let { bitmap -> File(directory, "$id-input.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                var scrolledForActions = false
                ui {
                    val button = action("确定")
                    if (button.node.boundsInWindow.height < button.node.size.height - 1) {
                        val scroll = generateSequence(button.node.parent) { it.parent }.first { it.config.contains(SemanticsActions.ScrollBy) }
                        check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 10000f))
                        scrolledForActions = true
                    }
                }
                SystemClock.sleep(450)
                ui {
                    for (label in listOf("取消", "确定")) {
                        val button = action(label)
                        val frame = android.graphics.Rect().also { button.root.getWindowVisibleDisplayFrame(it) }
                        val screen = IntArray(2).also { button.root.getLocationOnScreen(it) }
                        val window = IntArray(2).also { button.root.getLocationInWindow(it) }
                        val box = button.node.boundsInWindow
                        check(box.height >= button.node.size.height - 1 && box.height >= 40 * density) { "Clipped $label $id" }
                        check(box.bottom + screen[1] - window[1] <= frame.bottom + 1) { "$label under IME $id" }
                    }
                }
                runner.uiAutomation.takeScreenshot()?.let { bitmap -> File(directory, "$id.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                val beforeCancel = callbacks
                ui { check(action("取消").node.config[SemanticsActions.OnClick].action!!.invoke()) }
                SystemClock.sleep(600)
                check(saved == "保存值" && callbacks == beforeCancel) { "Cancel or focus cleanup wrote back $id" }
                ui { app.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.root.windowToken, 0) }
                await("Keyboard did not hide $id") { ViewCompat.getRootWindowInsets(activity!!.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) != true }
                results.put(JSONObject().put("id", id).put("imeBottomPx", imeBottom).put("readable", true).put("compositionAndSelection", if (dialogHost == "theme") "not-applicable-numeric" else "passed-input-connection").put("reachableActions", true).put("cancelNoLateWrite", true).put("scrolledForActions", scrolledForActions)
                    .put("renderedFontScale", scale).put("fieldHeightPx", latinHeight).put("latinVisibleHeightPx", latinVisibleHeight)
                    .put("mixedVisibleHeightPx", mixedVisibleHeight).put("scrolledForInput", scrolledForInput))
                File(directory, "result.json").writeText(JSONObject().put("cases", results).toString(2))
            }
        } catch (error: Throwable) {
            failure = error
            File(directory, "failure.txt").writeText(error.stackTraceToString())
            runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(directory, "failure.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            ui {
                File(directory, "failure-windows.txt").writeText(nodes().filter { it.node.config.contains(SemanticsActions.SetText) }.joinToString("\n") {
                    "field=${it.node.boundsInWindow} size=${it.node.size} position=${it.node.positionInWindow} root=${it.root.javaClass.name} focus=${it.root.findFocus()} ime=${ViewCompat.getRootWindowInsets(it.root)?.getInsets(WindowInsetsCompat.Type.ime())}"
                })
            }
        }
        finally {
            ui { show = false; activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            if (activity != null) await("Portrait cleanup missing") { activity!!.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
            app.unregisterActivityLifecycleCallbacks(lifecycle)
            ui { activity?.finish() }
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
        File(directory, "result.json").writeText(JSONObject().put("passed", failure == null).put("orientation", if (landscape) "landscape" else "portrait").put("cases", results).toString(2))
        runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("directory", directory.path)
            putString("stream", "HUKORI_MIUIX_IME failed=${if (failure == null) 0 else 1} cases=${results.length()}")
        })
    }
}
