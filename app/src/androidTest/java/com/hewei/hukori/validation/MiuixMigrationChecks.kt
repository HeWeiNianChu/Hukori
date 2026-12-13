package com.hewei.hukori.validation

import android.app.Activity
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.FormOverlayDialog
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.design.glass.LocalBarBackdrop
import com.hewei.hukori.ui.design.glass.rememberHukoriBackdrop
import com.hewei.hukori.ui.icons.IconRegistry
import top.yukonga.miuix.kmp.basic.*
import com.hewei.hukori.artwork.legacy.MiuixIcons
import com.hewei.hukori.artwork.legacy.extended.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Pure UI fixture. No repository writes, capability execution or framework operations. */
object MiuixMigrationChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.miuixperfcurrenthewei.editorcheck", "com.hewei.hukori.miuixoverhaul.editorcheck", "com.hewei.hukori.miuixoverhaulhewei.editorcheck"))
        val directory = File(runner.targetContext.getExternalFilesDir(null), "miuix-095-${System.currentTimeMillis()}").apply { mkdirs() }
        runner.sendStatus(0, Bundle().apply { putString("directory", directory.absolutePath) })
        val results = JSONArray()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            // A lost controller can make finish() block while disconnecting UiAutomation.
            // Keep the emergency exit local to this owned test process.
            runCatching { File(directory, "uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        val automation = runner.uiAutomation
        var originalServiceFlags: Int? = null
        var automationDisconnected = false
        var cleanupCompleted = true
        fun recordCase(result: JSONObject) {
            results.put(result)
            File(directory, "completed-cases.jsonl").appendText(result.toString() + "\n")
        }
        var activity: MainActivity? = null
        var failure: Throwable? = null
        var appearance by mutableStateOf(AppearancePreferences())
        var fontScale by mutableFloatStateOf(1f)
        var text by mutableStateOf("")
        var passwordMode by mutableStateOf(false)
        var nativeUndoMode by mutableStateOf(false)
        val nativeUndoState = TextFieldState()
        var selected by mutableIntStateOf(0)
        var selections = 0
        var menuSelections = 0
        var topActions = 0
        var caseName = "startup"
        var show by mutableStateOf(false)
        var draft by mutableStateOf("")
        var saved = "保存值"
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (caught: Throwable) { error = caught } }
            error?.let { throw it }
        }
        fun settle() { runner.waitForIdleSync(); SystemClock.sleep(450); runner.waitForIdleSync() }
        fun nodes(): List<SemanticsNode> {
            fun owner(view: View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return owner(activity!!.window.decorView)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
                .filter { node -> generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics } }
        }
        fun tagged(tag: String) = requireNotNull(nodes().lastOrNull { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }) { "Missing $tag" }
        fun click(tag: String) {
            ui {
                val target = tagged(tag)
                val action = nodes().firstOrNull { node -> node.config.contains(SemanticsActions.OnClick) &&
                    generateSequence(node) { it.parent }.any { it.id == target.id } }
                    ?: generateSequence(target) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                check(action.config[SemanticsActions.OnClick].action!!.invoke())
            }; settle()
        }
        fun setText(tag: String, value: String) {
            ui {
                val parent = tagged(tag)
                val field = nodes().first { n -> n.config.contains(SemanticsActions.SetText) && generateSequence(n) { it.parent }.any { it.id == parent.id } }
                check(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
            }; settle()
        }
        fun capture(name: String) {
            val bitmap = requireNotNull(runner.uiAutomation.takeScreenshot())
            File(directory, "$caseName-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        // A focused Activity can still be covered by a non-focusable heads-up window.
        // Check the actual screen touch region before starting each real gesture.
        fun ownsTouchPoint(x: Float, y: Float): Boolean {
            val windows = automation.windows
            try {
                val displayId = activity!!.window.decorView.display.displayId
                val target = windows.filter { window ->
                    val sameDisplay = Build.VERSION.SDK_INT < 30 || window.displayId == displayId
                    val region = Region()
                    if (Build.VERSION.SDK_INT >= 30) window.getRegionInScreen(region)
                    else {
                        val bounds = Rect()
                        window.getBoundsInScreen(bounds)
                        region.set(bounds)
                    }
                    sameDisplay && region.contains(x.toInt(), y.toInt())
                }.maxByOrNull { it.layer }
                val root = target?.let {
                    if (Build.VERSION.SDK_INT >= 33) it.getRoot(0) else it.root
                }
                val packageName = try { root?.packageName?.toString() } finally { root?.recycle() }
                val owned = target?.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    packageName == runner.targetContext.packageName
                File(directory, "touch-window-checks.jsonl").appendText(JSONObject()
                    .put("case", caseName).put("x", x).put("y", y)
                    .put("windowId", target?.id).put("windowType", target?.type)
                    .put("package", packageName).put("owned", owned).toString() + "\n")
                return owned
            } finally { windows.forEach { it.recycle() } }
        }
        fun awaitTouchPoint(x: Float, y: Float) {
            if (ownsTouchPoint(x, y)) return
            val changed = java.util.concurrent.Semaphore(0)
            val began = SystemClock.uptimeMillis()
            val deadline = began + 10_000
            automation.setOnAccessibilityEventListener { event ->
                if (event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                    event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) changed.release()
            }
            try {
                // Register before rechecking to avoid losing the window removal event.
                // Only real window events wake this bounded wait; no status polling.
                while (true) {
                    changed.drainPermits()
                    if (ownsTouchPoint(x, y)) break
                    val remaining = deadline - SystemClock.uptimeMillis()
                    check(remaining > 0 && changed.tryAcquire(remaining, TimeUnit.MILLISECONDS)) {
                        "Touch remained obscured after window-event wait: $caseName point=($x,$y)"
                    }
                }
                File(directory, "touch-waits.jsonl").appendText(JSONObject().put("case", caseName)
                    .put("x", x).put("y", y).put("waitMillis", SystemClock.uptimeMillis() - began)
                    .put("resumedAfterOwnedWindowCheck", true).toString() + "\n")
            } finally { automation.setOnAccessibilityEventListener(null) }
        }
        var activeTouch: MotionEvent? = null
        fun injectTouch(event: MotionEvent) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                check(ownsTouchPoint(event.x, event.y)) {
                    "Touch blocked by external or unresolved window: $caseName point=(${event.x},${event.y})"
                }
            }
            // Retain the attempted gesture until UP/CANCEL succeeds, including a
            // delivery timeout whose event may already have reached the window.
            activeTouch?.recycle()
            activeTouch = MotionEvent.obtain(event)
            val accepted = automation.injectInputEvent(event, true)
            File(directory, "touch-injections.jsonl").appendText(JSONObject().put("case", caseName)
                .put("action", event.actionMasked).put("downTime", event.downTime).put("eventTime", event.eventTime)
                .put("x", event.x).put("y", event.y).put("accepted", accepted).toString() + "\n")
            check(accepted) { "Touch injection rejected: $caseName action=${event.actionMasked}" }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                activeTouch?.recycle()
                activeTouch = null
            }
        }
        fun textNode(text: String) = requireNotNull(nodes().lastOrNull { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { value -> value.text == text } }) { "Missing menu item $text" }
        fun clickText(text: String) {
            ui { check(generateSequence(textNode(text)) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }.config[SemanticsActions.OnClick].action!!.invoke()) }
            settle()
        }
        fun tab(label: String): SemanticsNode = requireNotNull(nodes().firstNotNullOfOrNull { node ->
            val named = node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains(label) ||
                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == label }
            if (!named) null else generateSequence(node) { it.parent }.firstOrNull {
                it.config.getOrNull(SemanticsProperties.Role) == Role.Tab && it.config.contains(SemanticsActions.OnClick)
            }
        }) { "Missing accessible tab $label in $caseName" }
        fun touchSecond(cancel: Boolean) {
            val node = tab("第二页")
            val point = node.boundsInWindow.center
            awaitTouchPoint(point.x, point.y)
            val down = SystemClock.uptimeMillis()
            fun inject(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                try { injectTouch(event) } finally { event.recycle() }
            }
            if (cancel) capture("nav-before")
            inject(MotionEvent.ACTION_DOWN); SystemClock.sleep(100)
            try { if (cancel) capture("nav-pressed") }
            finally { inject(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP) }
            settle()
            if (cancel) capture("nav-cancelled")
        }
        try {
            val serviceInfo = checkNotNull(automation.serviceInfo) { "UiAutomation service is disconnected" }
            originalServiceFlags = serviceInfo.flags
            automation.serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            check(IconRegistry.entries.any { it.id == "miuix-glass:WiFi" && it.family == "glass" })
            activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {
                activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (android.os.Build.VERSION.SDK_INT >= 27) {
                    activity!!.setShowWhenLocked(true)
                    activity!!.setTurnScreenOn(true)
                } else {
                    activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
                }
                activity!!.setContent {
                val platform = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(platform.density, fontScale)) {
                    HukoriAppTheme(parseThemeModeOrDefault(appearance.themeMode), appearance = appearance) {
                        val dark = MiuixTheme.colorScheme.background.luminance() < .5f
                        SideEffect {
                            activity?.takeUnless { it.isFinishing || it.isDestroyed }?.setSystemBarDarkMode(dark)
                        }
                        HukoriPopupScaffold {
                            val source = rememberHukoriBackdrop()
                            Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).navigationBarsPadding()) {
                                CompositionLocalProvider(LocalBarBackdrop provides source) {
                                    AdaptiveTopAppBar(title = "固定标题", fixedTitle = true,
                                        navigationIcon = { IconButton(onClick = {}) { Icon(MiuixIcons.Back, "返回") } },
                                        actions = { IconButton(onClick = { topActions++ }, modifier = Modifier.testTag("migration_top_action"), minWidth = 48.dp, minHeight = 48.dp) { Icon(MiuixIcons.Ok, "保存验证") } })
                                }
                                Column(Modifier.weight(1f).fillMaxWidth().then(source?.captureModifier ?: Modifier).padding(12.dp)) {
                                    Text("Miuix 迁移验证", style = MiuixTheme.textStyles.headline1)
                                    if (nativeUndoMode) HukoriTextField(nativeUndoState, onUserTextChange = { text = it },
                                        label = "原生撤销", modifier = Modifier.fillMaxWidth().testTag("migration_field"))
                                    else if (passwordMode) HukoriPasswordField(text, { text = it }, label = "密码",
                                        maxLength = 12, modifier = Modifier.fillMaxWidth().testTag("migration_field"))
                                    else HukoriTextField(text, { text = it }, label = "浮动标签", modifier = Modifier.fillMaxWidth().testTag("migration_field"))
                                    TextButton("打开草稿", { draft = saved; show = true }, modifier = Modifier.testTag("migration_open"))
                                    Icon(IconRegistry.resolve("miuix-glass:WiFi"), "Glass WiFi")
                                    HukoriIconDropdownMenu(entries = listOf(DropdownEntry(listOf(
                                        DropdownItem("不可选择", enabled = false, onClick = { menuSelections += 100 }),
                                        DropdownItem("选择一次", onClick = { menuSelections++ }),
                                    ))), modifier = Modifier.testTag("migration_menu")) {
                                        Icon(MiuixIcons.More, "菜单")
                                    }
                                }
                                HukoriBottomBar(listOf(HukoriNavigationItem("第一页", MiuixIcons.Play), HukoriNavigationItem("第二页", MiuixIcons.Settings),
                                    HukoriNavigationItem("第三页", MiuixIcons.Ok), HukoriNavigationItem("第四页", MiuixIcons.More)),
                                    selected, { selected = it; selections++ }, appearance.bottomBar, source,
                                    Modifier.fillMaxWidth().padding(12.dp))
                            }
                            FormOverlayDialog(show = show, title = "草稿边界", onDismissRequest = { show = false }) {
                                HukoriTextField(draft, { draft = it }, label = "草稿", modifier = Modifier.testTag("migration_draft"))
                                Row {
                                    TextButton("取消", { show = false }, modifier = Modifier.testTag("migration_cancel"))
                                    TextButton("确定", { saved = draft; show = false }, modifier = Modifier.testTag("migration_confirm"))
                                }
                            }
                        }
                    }
                }
            } }
            val ready=CountDownLatch(1)
            val view=activity!!.window.decorView
            val power=activity!!.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            var drawFailure:Throwable?=null
            val drawn=object:ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    try {
                        val action=nodes().lastOrNull {
                            it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "migration_top_action"
                        }
                        if(power.isInteractive && view.isShown && view.hasWindowFocus() && action!=null &&
                            action.boundsInWindow.width>0f && action.boundsInWindow.height>0f) {
                            ready.countDown()
                        }
                    } catch(error:Throwable) {
                        drawFailure=error
                        ready.countDown()
                    }
                }
            }
            val focused=ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if(hasFocus)view.invalidate()
            }
            try {
                ui {
                    view.viewTreeObserver.addOnDrawListener(drawn)
                    view.viewTreeObserver.addOnWindowFocusChangeListener(focused)
                    view.invalidate()
                }
                val received=ready.await(10,TimeUnit.SECONDS)
                drawFailure?.let {throw it}
                ui {
                    File(directory,"window-ready.json").writeText(JSONObject()
                        .put("receivedReadyEvent",received)
                        .put("interactive",power.isInteractive).put("shown",view.isShown)
                        .put("windowFocus",view.hasWindowFocus()).put("width",view.width).put("height",view.height)
                        .put("keepScreenOn",activity!!.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
                        .toString(2))
                    check(received && power.isInteractive && view.hasWindowFocus()) {
                        "Owned migration window did not draw an interactive focused header"
                    }
                }
            } finally {
                ui {if(view.viewTreeObserver.isAlive) {
                    view.viewTreeObserver.removeOnDrawListener(drawn)
                    view.viewTreeObserver.removeOnWindowFocusChangeListener(focused)
                }}
            }
            for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (scale in listOf(1f, 1.4f)) for (style in UiAppearance.entries) for (barStyle in BottomBarStyle.entries) {
                caseName = "$theme-$scale-$style-$barStyle"
                ui { appearance = AppearancePreferences(themeMode = theme, uiAppearance = style, bottomBar = BottomBarPreferences(style = barStyle)); fontScale = scale; text = "123Ag"; selected = 0; selections = 0; menuSelections = 0; topActions = 0 }
                settle()
                val expectedLightBars = theme !in setOf("DARK", "MONET_DARK")
                var lightStatusBar = false
                var lightNavigationBar = false
                ui {
                    val controller = checkNotNull(androidx.core.view.ViewCompat.getWindowInsetsController(activity!!.window.decorView))
                    lightStatusBar = controller.isAppearanceLightStatusBars
                    lightNavigationBar = controller.isAppearanceLightNavigationBars
                }
                check(lightStatusBar == expectedLightBars && lightNavigationBar == expectedLightBars) {
                    "Migration host system bars do not match $theme: status=$lightStatusBar navigation=$lightNavigationBar"
                }
                val topAction = tagged("migration_top_action").boundsInWindow
                val screen = IntArray(2)
                val window = IntArray(2)
                ui {
                    activity!!.window.decorView.getLocationOnScreen(screen)
                    activity!!.window.decorView.getLocationInWindow(window)
                }
                awaitTouchPoint(topAction.center.x + screen[0] - window[0], topAction.center.y + screen[1] - window[1])
                capture("header-before")
                check(topAction.width > 0f && topAction.height > 0f && topAction.left >= 0f && topAction.right <= activity!!.window.decorView.width) { "Fixed header action is not placed" }
                val topDown = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(topDown, SystemClock.uptimeMillis(), action, topAction.center.x + screen[0] - window[0], topAction.center.y + screen[1] - window[1], 0)
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    try { injectTouch(event) } finally { event.recycle() }
                    if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(100)
                }
                settle()
                check(topActions == 1) { "Fixed header action did not respond once: $caseName calls=$topActions bounds=$topAction screen=${screen.toList()} window=${window.toList()}" }
                val latin = tagged("migration_field").boundsInRoot.height
                setText("migration_field", "123国Ag")
                check(abs(tagged("migration_field").boundsInRoot.height - latin) <= 1f) { "Mixed font changed field height" }
                touchSecond(cancel = true)
                check(selected == 0 && selections == 0) { "Cancelled press selected a page" }
                touchSecond(cancel = false)
                check(selected == 1 && selections == 1) { "Page selection did not commit once" }
                capture("selected")
                if (barStyle == BottomBarStyle.IOS_LIQUID) {
                    val first = tab("第一页").boundsInWindow.center
                    val last = tab("第四页").boundsInWindow.center
                    for (cancel in listOf(true, false)) {
                        ui { selected = 0; selections = 0 }; settle()
                        awaitTouchPoint(first.x + screen[0] - window[0], first.y + screen[1] - window[1])
                        val down = SystemClock.uptimeMillis()
                        fun inject(action: Int, x: Float) {
                            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                                x + screen[0] - window[0], first.y + screen[1] - window[1], 0)
                            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                            try { injectTouch(event) } finally { event.recycle() }
                        }
                        inject(MotionEvent.ACTION_DOWN, first.x)
                        for (step in 1..10) { inject(MotionEvent.ACTION_MOVE, first.x + (last.x - first.x) * step / 10f); SystemClock.sleep(20) }
                        inject(if(cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, last.x)
                        settle()
                        check(selected == if(cancel) 0 else 3) { "iOS drag destination mismatch: cancel=$cancel selected=$selected" }
                        check(selections == if(cancel) 0 else 1) { "iOS drag committed more than once or on cancellation" }
                    }
                    ui { check(tab("第二页").config[SemanticsActions.OnClick].action!!.invoke()) }; settle()
                    check(selected == 1 && selections == 2) { "iOS accessible selection failed after drag" }
                    // Focus the actual tab and send Android key events through the
                    // window. Key-down/repeat must not select; key-up selects once.
                    for ((label, target, keyCode) in listOf(
                        Triple("第三页", 2, android.view.KeyEvent.KEYCODE_ENTER),
                        Triple("第一页", 0, android.view.KeyEvent.KEYCODE_SPACE),
                    )) {
                        ui { check(tab(label).config[SemanticsActions.RequestFocus].action!!.invoke()) }
                        settle()
                        ui { check(tab(label).config.getOrElse(SemanticsProperties.Focused) { false }) }
                        val previousIndex = selected
                        val previousSelections = selections
                        val keyDown = SystemClock.uptimeMillis()
                        fun key(action: Int, repeat: Int = 0) {
                            runner.sendKeySync(android.view.KeyEvent(keyDown, SystemClock.uptimeMillis(), action,
                                keyCode, repeat, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                                android.view.InputDevice.SOURCE_KEYBOARD))
                        }
                        key(android.view.KeyEvent.ACTION_DOWN)
                        key(android.view.KeyEvent.ACTION_DOWN, repeat = 1)
                        settle()
                        check(selected == previousIndex && selections == previousSelections) { "iOS key-down/repeat selected a page" }
                        key(android.view.KeyEvent.ACTION_UP)
                        settle()
                        check(selected == target && selections == previousSelections + 1) { "iOS key-up did not select once: $keyCode" }
                        recordCase(JSONObject().put("kind","ios-keyboard-selection").put("theme",theme)
                            .put("fontScale",scale).put("appearance",style.name).put("keyCode",keyCode).put("passed",true))
                    }
                    // Keep the following label-mode assertions on their existing selection.
                    ui { selected = 1 }; settle()
                    recordCase(JSONObject().put("kind","ios-drag-cancel-release-accessibility").put("theme",theme)
                        .put("fontScale",scale).put("appearance",style.name).put("passed",true))
                }
                // Labels may disappear visually, but every tab must remain named and actionable.
                for (labels in BottomBarLabels.entries) {
                    ui { appearance = appearance.copy(bottomBar = appearance.bottomBar.copy(labels = labels)) }
                    settle()
                    check(tab("第一页").config[SemanticsProperties.Selected] == false)
                    check(tab("第二页").config[SemanticsProperties.Selected] == true)
                }
                ui { appearance = appearance.copy(bottomBar = appearance.bottomBar.copy(labels = BottomBarLabels.ALL)) }
                for (width in BottomBarWidth.entries) {
                    ui { appearance = appearance.copy(bottomBar = appearance.bottomBar.copy(width = width, widthPercent = 40)) }
                    settle()
                    val density = activity!!.resources.displayMetrics.density
                    val radius = 24f * density - 1f
                    val touchEvidence = JSONArray()
                    // Official GlassNavigationBar handles pointers on the whole capsule.
                    // Its inner semantics exclude 6dp above/below the label; those visual
                    // bounds are not the hit area. Verify a real 48dp square for every tab.
                    for ((dx, dy) in listOf(-radius to -radius, radius to -radius,
                        -radius to radius, radius to radius)) {
                        // Cycle destinations for every corner so a missed tap cannot
                        // pass merely because that tab was already selected.
                        for ((index, label) in listOf("第一页", "第二页", "第三页", "第四页").withIndex()) {
                            val center = tab(label).boundsInWindow.center
                            val bar = tagged("bottom_navigation").boundsInWindow
                            check(center.x - radius >= bar.left && center.x + radius <= bar.right &&
                                center.y - radius >= bar.top && center.y + radius <= bar.bottom) {
                                "Bottom tab has no 48dp region inside its bar: $caseName / $width / $label / $bar"
                            }
                            check(selected != index) { "Edge fixture must select a different destination" }
                            val beforeCalls = selections
                            val x = center.x + dx + screen[0] - window[0]
                            val y = center.y + dy + screen[1] - window[1]
                            awaitTouchPoint(x, y)
                            val down = SystemClock.uptimeMillis()
                            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                                try { injectTouch(event) }
                                finally { event.recycle() }
                                if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(32)
                            }
                            runner.waitForIdleSync()
                            check(selected == index && selections == beforeCalls + 1) {
                                "48dp edge touch did not select exactly once: $caseName / $width / $label / ($x,$y) selected=$selected calls=$selections before=$beforeCalls"
                            }
                            touchEvidence.put(JSONObject().put("tab", index).put("x", x).put("y", y)
                                .put("selected", selected).put("callbackDelta", selections - beforeCalls))
                        }
                    }
                    recordCase(JSONObject().put("kind", "bottom-bar-48dp-real-touches").put("theme", theme)
                        .put("fontScale", scale).put("appearance", style.name).put("bottomBar", barStyle.name)
                        .put("width", width.name).put("density", density).put("touches", touchEvidence))

                }
                ui { selected = 1; appearance = appearance.copy(bottomBar = appearance.bottomBar.copy(width = BottomBarWidth.IOS)) }
                settle()
                click("migration_menu")
                check(generateSequence(textNode("不可选择")) { it.parent }.any { it.config.contains(SemanticsProperties.Disabled) }) { "Disabled menu choice lost its state" }
                capture("menu")
                clickText("选择一次"); check(menuSelections == 1) { "Menu action did not commit once" }
                click("migration_open"); setText("migration_draft", "未保存国Ag"); capture("draft")
                ui { appearance = appearance.copy(uiAppearance = if (style == UiAppearance.GLASS) UiAppearance.ORDINARY else UiAppearance.GLASS) }; settle()
                check(draft == "未保存国Ag") { "Appearance switch reset an open draft" }
                click("migration_cancel"); check(saved == "保存值")
                click("migration_open"); check(draft == "保存值"); click("migration_cancel")
                ui { appearance = appearance.copy(uiAppearance = UiAppearance.GLASS, glassEffectsEnabled = false) }; settle()
                check(selected == 1 && text == "123国Ag") { "Effect toggle reset state" }
                recordCase(JSONObject().put("theme", theme).put("fontScale", scale).put("appearance", style.name).put("bottomBar", barStyle.name).put("allLabelModesAccessible", true).put("widthTouchTargets", true)
                    .put("mixedFontHeight", true).put("cancelledPress", true).put("singleSelection", true).put("draftPreserved", true).put("effectOffState", true).put("disabledMenu", true).put("singleMenuSelection", true).put("fixedHeaderAction", true)
                    .put("lightStatusBar", lightStatusBar).put("lightNavigationBar", lightNavigationBar))
            }
            caseName = "native-undo"
            ui { nativeUndoMode = true; text = "" }
            settle()
            setText("migration_field", "native国Ag")
            check(text == "native国Ag") { "Native input did not publish its text" }
            ui { check(nativeUndoState.undoState.canUndo); nativeUndoState.undoState.undo() }
            settle()
            check(text == nativeUndoState.text.toString() && text != "native国Ag") { "Native undo was not published to the model" }
            ui { check(nativeUndoState.undoState.canRedo); nativeUndoState.undoState.redo() }
            settle()
            check(text == "native国Ag") { "Native redo was not published to the model" }
            ui { nativeUndoMode = false }
            recordCase(JSONObject().put("id", "native-undo").put("undoModel", true).put("redoModel", true))
            caseName = "password-input"
            ui { passwordMode = true; text = "" }
            settle()
            setText("migration_field", "pass国Ag")
            ui {
                val field = nodes().first { it.config.contains(SemanticsProperties.Password) }
                check(field.config[SemanticsActions.SetSelection].action!!.invoke(0, text.length, false))
            }
            settle()
            ui {
                val field = nodes().first { it.config.contains(SemanticsProperties.Password) }
                check(!field.config[SemanticsProperties.TextSelectionRange].collapsed) { "Password copy/cut check needs a real selection" }
                check(!field.config.contains(SemanticsActions.CopyText)) { "Password exposes copy" }
                check(!field.config.contains(SemanticsActions.CutText)) { "Password exposes cut" }
                val displayed = field.config.getOrElse(SemanticsProperties.EditableText) { AnnotatedString("") }.text
                check(displayed.isNotEmpty() && displayed != text) { "Password is not masked" }
                check(text == "pass国Ag")
            }
            setText("migration_field", "1234567890123")
            check(text == "pass国Ag") { "Password length rejection changed the model" }
            setText("migration_field", "123456789012")
            check(text == "123456789012") { "Password rejected valid maximum length" }
            capture("masked")
            recordCase(JSONObject().put("id", "password-input").put("masked", true)
                .put("copyAndCutAbsent", true).put("maxLength", true))
        } catch (error: Throwable) {
            failure = error
            File(directory, "failure.txt").writeText(error.stackTraceToString())
            runCatching { capture("failure") }
            runCatching { ui {
                File(directory, "failure-semantics.txt").writeText(nodes().joinToString("\n") {
                    "${it.id} ${it.boundsInWindow} ${it.config}"
                })
            } }
        }
        finally {
            fun cleanup(block: () -> Unit) {
                runCatching(block).onFailure { error ->
                    cleanupCompleted = false
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                    File(directory, "cleanup-failure.txt").appendText(error.stackTraceToString() + "\n")
                }
            }
            cleanup {
                val pendingTouch = activeTouch
                activeTouch = null
                if (pendingTouch != null) {
                    try {
                        pendingTouch.action = MotionEvent.ACTION_CANCEL
                        val accepted = automation.injectInputEvent(pendingTouch, true)
                        File(directory, "touch-cleanup.json").writeText(JSONObject().put("cancelAccepted", accepted)
                            .put("downTime", pendingTouch.downTime).toString(2))
                        check(accepted) { "Interrupted touch cancellation was rejected" }
                    } finally { pendingTouch.recycle() }
                }
            }
            cleanup { activity?.let { ui { it.finish() } } }
            cleanup { automation.setOnAccessibilityEventListener(null) }
            cleanup {
                automationDisconnected = true
                val serviceInfo = automation.serviceInfo
                automationDisconnected = serviceInfo == null
                checkNotNull(serviceInfo) { "UiAutomation disconnected before flag restoration" }
                originalServiceFlags?.let { flags ->
                    serviceInfo.flags = flags
                    automation.serviceInfo = serviceInfo
                }
            }
        }
        File(directory, "result.json").writeText(JSONObject().put("passed", failure == null).put("cases", results)
            .put("cleanupCompleted", cleanupCompleted).put("automationDisconnected", automationDisconnected)
            .put("scope", "pure UI / isolated package; no capability execution")
            .put("notCovered", JSONArray(listOf("IME compression", "wide rail", "API26 fallback on a newer device", "frame/performance comparison"))).toString(2))
        // The complete local receipt is preserved even when the controller cannot receive it.
        if (automationDisconnected) Runtime.getRuntime().halt(2)
        try {
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("directory", directory.path); putString("stream", "HUKORI_MIUIX failed=${if (failure == null) 0 else 1} cases=${results.length()}")
            })
        } catch (error: Throwable) {
            File(directory, "finish-failure.txt").writeText(error.stackTraceToString())
            Runtime.getRuntime().halt(2)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
