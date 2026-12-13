package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.ui.editor.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import org.json.JSONArray

/** Only isolated editorcheck app fixtures. No framework reloads, hooks or user scripts. */
object EditorUiChecks {
    @JvmStatic fun run(runner: Instrumentation, exitOnly: Boolean = false) {
        val directory = File(runner.targetContext.getExternalFilesDir(null), "editor-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = mutableListOf<String>()
        var activity: Activity? = null
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val preferences = EditorPreferencesStore.get(app)
        val fakeRuntime = FakeRuntime(repo)
        val savedPrefs = preferences.preferences.value
        val savedLayout = preferences.layout.value
        val savedAppearance = repo.appearance.value
        val rule = RuleDefinition(id = "owned-editor-ui", name = "编辑器界面验证", hook = null,
            actions = listOf(ScriptNode(id = "owned-editor-ui-node-${System.currentTimeMillis()}", source = "var sample = 1 + 2;\nsample;")))
        // Report assertions on the instrumentation thread instead of crashing the app's main loop.
        fun ui(block: () -> Unit) {
            var failure: Throwable? = null
            runner.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
            failure?.let { throw it }
        }
        fun pause() { SystemClock.sleep(250) }
        fun find(node: AccessibilityNodeInfo?, value: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && (node.text?.toString() == value || node.contentDescription?.toString() == value || node.viewIdResourceName == value)) return node
            repeat(node.childCount) { find(node.getChild(it), value)?.let { found -> return found } }
            return null
        }
        fun root(): AccessibilityNodeInfo? {
            // Query the current frame: cached descendants can retain a previous dynamic icon label.
            if (android.os.Build.VERSION.SDK_INT >= 34) runner.uiAutomation.clearCache()
            else runner.uiAutomation.serviceInfo = runner.uiAutomation.serviceInfo
            return runner.uiAutomation.rootInActiveWindow?.takeIf { it.packageName?.toString() == app.packageName }
        }
        fun await(value: String): AccessibilityNodeInfo {
            val until = SystemClock.elapsedRealtime() + 12000
            while (SystemClock.elapsedRealtime() < until) { find(root(), value)?.let { return it }; SystemClock.sleep(100) }
            error("Missing UI: $value")
        }
        fun scrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isScrollable && node.isVisibleToUser) return node
            repeat(node.childCount) { scrollable(node.getChild(it))?.let { found -> return found } }
            return null
        }
        fun scrollTo(value: String, up: Boolean = false) {
            repeat(16) {
                val screen = android.graphics.Rect().also { root()!!.getBoundsInScreen(it) }
                val target = find(root(), value)?.let { node -> android.graphics.Rect().also(node::getBoundsInScreen) }
                val top = screen.top + screen.height() * .18f
                val bottom = screen.top + screen.height() * .95f
                if (target != null && target.centerY().toFloat() in top..bottom) {
                    SystemClock.sleep(180)
                    val settled = find(root(), value)?.let { node -> android.graphics.Rect().also(node::getBoundsInScreen) }
                    if (settled == target) return
                    return@repeat
                }
                // Small settled swipes avoid a paging animation carrying a slider behind the fixed top bar.
                val backward = (target != null && target.centerY() < top) || (target == null && up)
                val startY = screen.top + screen.height() * if (backward) .35f else .7f
                val endY = startY + screen.height() * if (backward) .22f else -.22f
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, y: Float) {
                    val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, screen.width() * .75f, y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                    try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                send(android.view.MotionEvent.ACTION_DOWN, startY)
                repeat(12) { step -> send(android.view.MotionEvent.ACTION_MOVE, startY + (endY - startY) * (step + 1) / 12f); SystemClock.sleep(16) }
                SystemClock.sleep(180)
                send(android.view.MotionEvent.ACTION_UP, endY)
                SystemClock.sleep(450)
            }
            error("Cannot scroll to $value")
        }
        fun click(value: String) {
            var node = await(value)
            while (!node.isClickable) node = requireNotNull(node.parent) { "Not clickable: $value" }
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)); pause()
            if (value in setOf("确定", "确认", "shortcut_character_save", "shortcut_character_delete", "editor_goto_confirm")) await("返回")
        }
        fun back() { check(root() != null) { "Owned UI lost foreground before back" }; runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); pause() }
        fun capture(name: String) {
            SystemClock.sleep(400)
            if (root() == null) return
            runner.uiAutomation.takeScreenshot()?.let { bitmap -> File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
        }
        fun setText(value: String, tag: String? = null) {
            fun field(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.isEditable && node.isVisibleToUser && node.className?.toString()?.contains("EditText") == true) return node
                repeat(node.childCount) { field(node.getChild(it))?.let { found -> return found } }; return null
            }
            val target = requireNotNull(field(if (tag == null) root() else await(tag)))
            check(target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) })); pause()
            check(target.refresh() && target.text?.toString() == value) { "Input did not retain text: $tag" }
        }
        fun bounds(value: String) = android.graphics.Rect().also { await(value).getBoundsInScreen(it) }
        fun longDrag(start: android.graphics.Rect, end: android.graphics.Rect) {
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, x: Float, y: Float) {
                val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            send(android.view.MotionEvent.ACTION_DOWN, start.centerX().toFloat(), start.centerY().toFloat())
            SystemClock.sleep(650)
            repeat(16) { i ->
                val t = (i + 1) / 16f
                send(android.view.MotionEvent.ACTION_MOVE, start.centerX() + (end.centerX() - start.centerX()) * t, start.centerY() + (end.centerY() - start.centerY()) * t)
                SystemClock.sleep(20)
            }
            send(android.view.MotionEvent.ACTION_UP, end.centerX().toFloat(), end.centerY().toFloat()); pause()
        }
        fun dragSlider(tag: String, fraction: Float, cancel: Boolean = false, beforeRelease: () -> Unit) {
            val rect = bounds(tag)
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, x: Float) {
                val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, rect.centerY().toFloat(), 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            val start = rect.left + rect.width() * .5f
            val end = rect.left + rect.width() * fraction
            send(android.view.MotionEvent.ACTION_DOWN, start)
            try {
                repeat(12) { i -> send(android.view.MotionEvent.ACTION_MOVE, start + (end - start) * (i + 1) / 12f); SystemClock.sleep(16) }
                SystemClock.sleep(100)
                beforeRelease()
            } finally { send(if (cancel) android.view.MotionEvent.ACTION_CANCEL else android.view.MotionEvent.ACTION_UP, end) }
            pause()
        }
        fun touch(value: String, swipe: Boolean = false, duringPress: (() -> Unit)? = null) {
            val rect = bounds(value); val down = SystemClock.uptimeMillis()
            fun send(action: Int, x: Float) {
                val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, rect.centerY().toFloat(), 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            send(android.view.MotionEvent.ACTION_DOWN, rect.centerX().toFloat())
            try {
                SystemClock.sleep(40); duringPress?.invoke()
                if (swipe) repeat(10) { send(android.view.MotionEvent.ACTION_MOVE, rect.centerX() + (it + 1) * 14f); SystemClock.sleep(12) }
            } finally { send(android.view.MotionEvent.ACTION_UP, rect.centerX().toFloat() + if (swipe) 140f else 0f) }
            pause()
        }
        fun rotate(orientation: Int) {
            val monitor = runner.addMonitor(MainActivity::class.java.name, null, false)
            try {
                ui { activity!!.requestedOrientation = orientation }
                activity = requireNotNull(runner.waitForMonitorWithTimeout(monitor, 10000)) { "Activity was not recreated for rotation" }
                ui { activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                SystemClock.sleep(700)
            } finally { runner.removeMonitor(monitor) }
        }
        fun editor(): io.github.rosemoe.sora.widget.CodeEditor {
            fun visit(view: android.view.View): io.github.rosemoe.sora.widget.CodeEditor? {
                if (!view.isShown) return null
                if (view is io.github.rosemoe.sora.widget.CodeEditor) return view
                // NavDisplay retains the preceding route for predictive back. Inspect the top page first.
                if (view is android.view.ViewGroup) for (i in view.childCount - 1 downTo 0) { visit(view.getChildAt(i))?.let { found -> return found } }
                return null
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return requireNotNull(visit(activity!!.window.decorView))
            var found: io.github.rosemoe.sora.widget.CodeEditor? = null
            ui { found = visit(activity!!.window.decorView) }
            return requireNotNull(found)
        }
        fun resultBounds() = android.graphics.Rect().also { rect -> ui { editor().getGlobalVisibleRect(rect) } }
        fun gesture(cancel: Boolean, screenshot: String) {
            val screen = android.graphics.Rect().also { root()!!.getBoundsInScreen(it) }
            val platformPredictive = android.os.Build.VERSION.SDK_INT >= 34
            val startX = if (platformPredictive) 1f else screen.width() * .08f
            val y = screen.height() * if (platformPredictive) .7f else .075f
            val down = SystemClock.uptimeMillis(); val endX = screen.width() * if (platformPredictive || cancel) .35f else .95f
            fun send(action: Int, x: Float) {
                val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            send(android.view.MotionEvent.ACTION_DOWN, startX)
            try {
                repeat(12) { i -> send(android.view.MotionEvent.ACTION_MOVE, startX + (endX - startX) * (i + 1) / 12); SystemClock.sleep(16) }
                val state = java.util.concurrent.atomic.AtomicReference<androidx.navigationevent.NavigationEventTransitionState>()
                ui { state.set((activity as MainActivity).navigationEventDispatcher.transitionState.value) }
                if (platformPredictive) check(state.get() is androidx.navigationevent.NavigationEventTransitionState.InProgress) { "Predictive progress missing: ${state.get()}" }
                capture(screenshot)
            } finally {
                if (cancel && !platformPredictive) {
                    repeat(12) { i -> send(android.view.MotionEvent.ACTION_MOVE, endX + (startX - endX) * (i + 1) / 12); SystemClock.sleep(16) }
                    send(android.view.MotionEvent.ACTION_UP, startX)
                } else send(if (cancel) android.view.MotionEvent.ACTION_CANCEL else android.view.MotionEvent.ACTION_UP, endX)
            }
            SystemClock.sleep(600)
        }
        try {
            check(app.packageName.startsWith("com.hewei.hukori.") && app.packageName.endsWith(".editorcheck"))
            repo.save(rule)
            val autoRule = rule.copy(id = "owned-editor-auto-search", name = "自动搜索验证", enabled = false,
                hook = HookSpec(packageName = app.packageName, processName = app.packageName, className = "owned.fixture", methodName = "noop"))
            repo.save(autoRule)
            repo.writeDraftNow(rule.id, Wire.json.encodeToString(rule))
            kotlinx.coroutines.runBlocking { repo.edits.open(rule.id, rule, true).declineRecovery() }
            repo.runtime.value = fakeRuntime
            repo.setAppearance { savedAppearance.copy(scalePercent = 100, themeMode = "LIGHT", bottomBar = BottomBarPreferences()) }
            val initialDeadline = SystemClock.elapsedRealtime() + 5000
            while (repo.savedAppearance.value?.scalePercent != 100 && SystemClock.elapsedRealtime() < initialDeadline) SystemClock.sleep(50)
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui { activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            if (activity.resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_PORTRAIT) {
                rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            }
            ui { preferences.updateLayout(ShortcutLayout()) }
            if (!exitOnly) {
            click("home_search_anchor"); await("home_search_query"); SystemClock.sleep(400)
            check(find(root(), rule.name) == null) { "Blank home search exposed all commands" }
            setText("编辑器界面", "home_search_query"); await(rule.name); capture("25-home-search")
            setText("", "home_search_query"); pause(); check(find(root(), rule.name) == null)
            click("home_search_cancel"); await(rule.name)
            click("自动指令"); await(autoRule.name); click("home_search_anchor"); await("home_search_query")
            check(find(root(), autoRule.name) == null)
            setText("自动搜索", "home_search_query"); await(autoRule.name)
            setText("不存在的指令", "home_search_query"); SystemClock.sleep(500)
            check(find(root(), autoRule.name) == null)
            click("home_search_cancel"); click("一键指令")
            results.add("home_search_blank_input_and_cancel")
            click("设置"); click("编辑器设置"); capture("01-editor-settings")
            click("editor_font_size_setting"); setText("19", "editor_font_size_input"); click("确定")
            check(preferences.preferences.value.textSize == 19)
            results.add("global_font_manual_input")
            val disk = app.getSharedPreferences("hukori-editor", android.content.Context.MODE_PRIVATE)
            val previewBefore = bounds("editor_typography_preview").height()
            dragSlider("editor_font_size", .95f) {
                check(preferences.preferences.value.textSize > 19)
                check(disk.getInt("size", 0) == 19) { "Preview wrote to disk before release" }
                check(bounds("editor_typography_preview").height() > previewBefore) { "Font preview did not update during drag" }
                capture("21-live-font-drag")
            }
            check(disk.getInt("size", 0) == preferences.preferences.value.textSize)
            dragSlider("editor_tab_width", .94f) { check(preferences.preferences.value.tabWidth == 8) }
            click("恢复文字与缩进默认设置")
            val resetFrames = JSONArray()
            var confirm = await("确认"); while (!confirm.isClickable) confirm = requireNotNull(confirm.parent)
            check(confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val resetStart = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - resetStart < 420) {
                val tree = root()
                check(find(tree, "恢复默认设置") == null) { "Reset title changed during dismissal" }
                resetFrames.put(JSONObject().put("ms", SystemClock.elapsedRealtime() - resetStart).put("originalTitleVisible", find(tree, "恢复文字与缩进默认设置") != null))
                SystemClock.sleep(16)
            }
            File(directory, "reset-animation-frames.json").writeText(resetFrames.toString(2))
            await("返回")
            check(preferences.preferences.value.textSize == 15 && preferences.preferences.value.tabWidth == 4)
            results.add("live_typography_preview_commit_and_reset")
            scrollTo("布局与顺序"); click("布局与顺序"); capture("02-shortcut-settings")
            scrollTo("editor_action_rows")
            dragSlider("editor_action_rows", .95f) {
                check(preferences.layout.value.actionRows == 3)
                check(bounds("shortcut_actions_preview").height() > 90 * app.resources.displayMetrics.density)
                capture("22-live-row-drag")
            }
            results.add("live_discrete_rows_preview")
            scrollTo("添加字符"); click("添加字符"); setText("=>", "shortcut_character_input"); click("shortcut_character_save")
            scrollTo("shortcut_characters_preview"); await("编辑字符 =>"); click("编辑字符 =>"); setText("&&", "shortcut_character_input"); click("shortcut_character_save")
            check("&&" in preferences.layout.value.characters && "=>" !in preferences.layout.value.characters)
            scrollTo("shortcut_characters_preview"); click("编辑字符 &&"); click("shortcut_character_delete")
            check("&&" !in preferences.layout.value.characters)
            scrollTo("添加字符"); click("添加字符"); setText("=>", "shortcut_character_input"); click("shortcut_character_save")
            scrollTo("恢复默认布局", up = true); click("恢复默认布局"); click("确认")
            check("=>" in preferences.layout.value.characters)
            check(disk.getString("characterOrder", "")!!.split('\u001f') == preferences.layout.value.characters)
            results.add("custom_character_add_edit_delete_save_reset")
            back(); click("布局与顺序")
            ui { preferences.updateLayout(preferences.layout.value.copy(actionRows = 2, characters = listOf("}", "=") + DefaultEditorSymbols.filterNot { it in listOf("}", "=") })) }
            scrollTo("shortcut_actions_preview")
            capture("03-multiple-rows")
            val order = preferences.layout.value.actions
            longDrag(bounds("撤销"), bounds("查找"))
            check(preferences.layout.value.actions != order) { "Long-press drag did not reorder" }
            results.add("shared_layout_preview_and_long_drag")
            scrollTo("shortcut_characters_preview")
            // Adding a character deliberately reveals the horizontal grid's tail. Reordering
            // its model preserves that scroll anchor, so scroll the grid itself back to '='.
            repeat(10) {
                if (find(root(), "编辑字符 =") == null) {
                    check(await("shortcut_characters_preview").performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                    pause()
                }
            }
            val characterOrder = preferences.layout.value.characters
            longDrag(bounds("编辑字符 ="), bounds("编辑字符 {"))
            check(preferences.layout.value.characters != characterOrder) { "Character drag did not reorder" }
            check(find(root(), "编辑字符") == null) { "Dragging opened the character editor" }
            results.add("character_long_press_reorder_without_edit_dialog")
            scrollTo("shortcut_show_actions", up = true)
            click("shortcut_show_actions"); check(!preferences.layout.value.showActions)
            click("shortcut_show_actions"); check(preferences.layout.value.showActions)
            scrollTo("shortcut_actions_preview"); click("查找"); check("SEARCH" in preferences.layout.value.hiddenActions)
            click("查找"); check("SEARCH" !in preferences.layout.value.hiddenActions)
            results.add("shortcut_settings_hide_and_restore")
            ui { preferences.updateLayout(ShortcutLayout()) }
            back(); await("编辑器设置"); back(); click("一键指令"); click(rule.name); click("node_row_${rule.actions.single().id}")
            await("保存节点"); await("editor_thread"); capture("04-editor")
            check(bounds("editor_run").width() == bounds("editor_run").height()) { "Run button is not square" }
            results.add("square_editor_run_button")
            ui { check(editor().text.toString() == rule.actions.single().source) { "Fixture opened a stale or different node" } }
            check(!await("撤销").isEnabled && !await("重做").isEnabled) { "Empty history must disable undo and redo" }
            check(find(root(), "编辑与运行设置") == null)
            val beforeSwipe = editor().text.toString()
            touch("输入 (", swipe = true)
            check(editor().text.toString() == beforeSwipe) { "Scrolling inserted a character" }
            val rect = bounds("输入 =")
            val baseline = runner.uiAutomation.takeScreenshot()!!
            val colorBefore = baseline.getPixel(rect.centerX(), rect.top + rect.height() / 5); baseline.recycle()
            touch("输入 =", duringPress = {
                val pressed = runner.uiAutomation.takeScreenshot()!!
                check(pressed.getPixel(rect.centerX(), rect.top + rect.height() / 5) != colorBefore) { "Short press has no feedback" }; pressed.recycle()
            })
            // Screenshot capture can outlast the long-press timeout; verify a real quick tap separately.
            if (editor().text.toString() != beforeSwipe) click("撤销")
            touch("输入 =")
            check(editor().text.toString() != beforeSwipe) { "Quick tap did not insert" }
            click("撤销")
            results.add("short_press_feedback_swipe_cancellation_disabled_history")
            val panel = bounds("editor_shortcut_panel")
            val screenShot = runner.uiAutomation.takeScreenshot()!!
            check(screenShot.getPixel(8, screenShot.height - 8) == screenShot.getPixel(8, panel.top + 12)) { "Gesture background differs from toolbar" }
            screenShot.recycle()
            ui { editor().requestFocus(); editor().showSoftInput() }
            SystemClock.sleep(700)
            capture("24-editor-ime")
            var ime = 0
            ui { ime = androidx.core.view.ViewCompat.getRootWindowInsets(activity!!.window.decorView)!!.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom }
            check(ime > 0)
            val keyboardPanel = bounds("editor_shortcut_panel")
            check(keyboardPanel.bottom <= activity!!.window.decorView.height - ime + 3) { "Toolbar under keyboard" }
            back(); await("保存节点")
            results.add("immersive_toolbar_and_keyboard_insets")
            repeat(3) { click("查找"); await("editor_search_query"); pause(); click("editor_shortcut_SEARCH") }
            click("查找"); capture("05-search-empty")
            check(find(root(), "editor_search_cancel") == null) { "Search expanded the cancel button before focus" }
            click("editor_search_query"); await("editor_search_cancel")
            setText("sample", "editor_search_query"); SystemClock.sleep(500); capture("06-search-matches")
            click("展开替换"); await("editor_replace_query"); SystemClock.sleep(400)
            val searchBox = bounds("editor_search_query"); val replaceBox = bounds("editor_replace_query")
            check(kotlin.math.abs(searchBox.left - replaceBox.left) <= 1 && kotlin.math.abs(searchBox.right - replaceBox.right) <= 1) { "Search $searchBox and replacement $replaceBox are not aligned" }
            check(replaceBox.top > searchBox.bottom && replaceBox.top - searchBox.bottom < 10 * app.resources.displayMetrics.density)
            check(bounds("替换").left < bounds("全部").left && bounds("全部").left < bounds("上一处").left)
            setText("changed", "editor_replace_query"); capture("27-replace-aligned")
            click("全部"); ui { check(editor().text.toString().contains("changed") && !editor().text.toString().contains("sample")); editor().undo() }
            setText("", "editor_search_query"); await("editor_replace_query")
            var disabledReplace: AccessibilityNodeInfo? = await("替换")
            var reportsDisabled = false
            repeat(4) { disabledReplace?.let { reportsDisabled = reportsDisabled || !it.isEnabled; disabledReplace = it.parent } }
            check(reportsDisabled) { "Replacement action did not report a disabled ancestor after clearing the query" }
            setText("sample", "editor_search_query"); click("展开替换")
            results.add("aligned_replace_fields_actions_and_undo")
            click("普通"); click("正则"); setText("[", "editor_search_query"); SystemClock.sleep(500); capture("07-search-invalid")
            click("editor_search_cancel"); results.add("search_empty_query_mode_and_invalid_regex")
            click("跳转"); await("editor_goto_wheel"); setText("2:3", "editor_goto_input")
            capture("26-goto-dialog"); click("editor_goto_confirm")
            ui { check(editor().cursor.leftLine == 1 && editor().cursor.leftColumn == 2) }
            click("跳转"); setText("9999", "editor_goto_input"); check(!await("editor_goto_confirm").isEnabled); click("取消")
            click("跳转"); setText("1", "editor_goto_input"); pause()
            val wheel = bounds("editor_goto_wheel")
            val wheelStart = android.graphics.Rect(wheel.centerX() - 1, wheel.centerY() - 1, wheel.centerX() + 1, wheel.centerY() + 1)
            val wheelEnd = android.graphics.Rect(wheelStart).apply { offset(0, -wheel.height() / 3) }
            longDrag(wheelStart, wheelEnd); SystemClock.sleep(600); click("editor_goto_confirm")
            ui { check(editor().cursor.leftLine == 1) { "Rolling to line 2 did not synchronize the input" } }
            val beforeLargeGoto = editor().text.toString()
            ui { editor().text.replace(0, editor().text.length, (1..2000).joinToString("\n") { "// $it" }) }
            pause(); click("跳转"); setText("1800:2", "editor_goto_input"); click("editor_goto_confirm")
            ui { check(editor().cursor.leftLine == 1799 && editor().cursor.leftColumn == 1); editor().text.replace(0, editor().text.length, beforeLargeGoto) }
            results.add("goto_dialog_input_wheel_large_document_and_bounds")
            ui { preferences.updateLayout(preferences.layout.value.copy(showCharacters = false, hiddenActions = setOf("GOTO"))) }
            pause(); check(find(root(), "输入 =") == null && find(root(), "跳转") == null)
            ui { preferences.updateLayout(preferences.layout.value.copy(showActions = false)) }; pause()
            check(find(root(), "editor_shortcut_SEARCH") == null)
            ui { preferences.updateLayout(ShortcutLayout()) }; pause()
            check(bounds("editor_shortcut_SEARCH").left < bounds("editor_shortcut_GOTO").left)
            results.add("hidden_toolbar_reclaims_space_and_restores_order")
            val content = editor().text
            ui { content.insert(content.lineCount - 1, content.getColumnCount(content.lineCount - 1), "\n// retained draft"); editor().setSelection(1, 4) }
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            await("保存节点")
            ui { check(editor().text === content && editor().canUndo() && editor().cursor.leftLine == 1 && editor().cursor.leftColumn == 4); check(editor().height > 100) }
            capture("17-landscape-editor")
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            await("保存节点")
            ui { check(editor().text === content && editor().canUndo() && editor().cursor.leftColumn == 4) }
            results.add("main_editor_rotation_preserves_draft_selection_and_undo")
            fakeRuntime.hold = true
            click("运行"); await("取消运行"); SystemClock.sleep(500)
            check(find(root(), "运行结果") == null) { "Run navigated before completion" }
            click("editor_run"); await("运行"); SystemClock.sleep(500)
            check(find(root(), "运行结果") == null) { "Cancelled execution opened result" }
            click("运行"); await("取消运行")
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            check(find(root(), "运行结果") == null)
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            fakeRuntime.finishPending(RunStatus.SUCCESS)
            await("运行结果"); await("全部复制"); SystemClock.sleep(1200); capture("08-execution-result")
            check(find(root(), "已完成") == null && find(root(), "owned-thread") == null)
            check(bounds("execution_result_copy").centerY() == bounds("execution_result_selection").centerY())
            check(bounds("execution_result_copy").centerX() < bounds("execution_result_selection").centerX())
            fakeRuntime.hold = false
            results.add("run_waits_for_terminal_cancel_stays_rotation_delivers_once")
            click("全部复制")
            var copied = ""
            ui { copied = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!.getItemAt(0).text.toString() }
            check(copied == FakeRuntime.output) { "Clipboard differs from full result: ${copied.length}" }
            results.add("full_result_over_384_characters_and_clipboard")
            check(find(root(), "jsRet") == null) { "Internal variable name is visible" }
            val geometry = resultBounds()
            ui {
                check(!editor().isEditable && !editor().onCheckIsTextEditor())
                check(!editor().performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "must not replace")
                }))
            }
            click("选择复制"); await("完成选择")
            check(resultBounds() == geometry) { "Selection changed document geometry" }
            ui {
                check(!editor().isEditable && editor().onCreateInputConnection(android.view.inputmethod.EditorInfo()) == null)
                check(editor().text.toString() == FakeRuntime.output)
                editor().setSelection(0, 2); editor().copyText()
                copied = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!.getItemAt(0).text.toString()
            }
            check(copied == "  第一行\r\n")
            capture("09-result-selection"); results.add("stable_readonly_selection_and_exact_line_copy")
            ui { editor().setSelectionRegion(0, 0, 3, 4, false); editor().copyText() }
            ui { copied = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!.getItemAt(0).text.toString() }
            check(copied.startsWith("  第一行\r\n\r\n\t中文与 emoji 😀\n"))
            await("123.456 µs")
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            await("运行结果"); await("完成选择"); await("123.456 µs"); capture("18-landscape-result")
            check(resultBounds().height() > 100)
            ui { check(editor().cursor.leftLine == 0 && editor().cursor.rightLine == 3 && editor().cursor.rightColumn == 4) }
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            await("运行结果"); await("完成选择"); capture("19-restored-result")
            ui { check(editor().text.toString() == FakeRuntime.output && editor().cursor.rightLine == 3) }
            results.add("result_rotation_preserves_selection_document_and_timing")
            ui { editor().setSelection(0, 2) }
            val textBounds = resultBounds()
            var point = android.graphics.Rect()
            ui {
                val xy = IntArray(2); editor().getLocationOnScreen(xy)
                val at = floatArrayOf(editor().getCharOffsetY(0, 3), editor().getCharOffsetX(0, 3))
                point = android.graphics.Rect(xy[0] + at[1].toInt(), xy[1] + at[0].toInt() - editor().rowHeight / 2,
                    xy[0] + at[1].toInt() + 2, xy[1] + at[0].toInt() - editor().rowHeight / 2 + 2)
            }
            longDrag(point, android.graphics.Rect(point.left + 100, point.top + 160, point.right + 100, point.bottom + 160))
            ui {
                check(editor().cursor.isSelected) { "Long press did not select text" }
                editor().copyText()
                copied = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!.getItemAt(0).text.toString()
            }
            check(copied.isNotEmpty()); capture("12-native-drag-selection")
            var popupActions = emptyList<String>()
            fun textActions(node: AccessibilityNodeInfo?) {
                if (node == null) return
                node.text?.toString()?.let { popupActions = popupActions + it }
                repeat(node.childCount) { textActions(node.getChild(it)) }
            }
            textActions(root())
            check(popupActions.none { it in listOf("剪切", "粘贴", "Cut", "Paste") })
            results.add("native_long_press_selection_and_copy")
            back(); await("选择复制"); await("运行结果")
            results.add("back_exits_selection_before_leaving_result")
            ui { editor().setSelection(60, 0) }
            SystemClock.sleep(600)
            var readingScroll = 0
            ui { readingScroll = editor().offsetY; check(readingScroll > 100) }
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            await("选择复制")
            ui { check(editor().text.toString() == FakeRuntime.output && editor().offsetY == readingScroll) { "Reading rotation: text=${editor().text.length}/${FakeRuntime.output.length}, y=${editor().offsetY}/$readingScroll, max=${editor().scrollMaxY}" } }
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            await("选择复制")
            ui { check(editor().text.toString() == FakeRuntime.output && editor().offsetY == readingScroll) }
            results.add("reading_rotation_retains_full_document_and_scroll")
            gesture(true, "13-result-back-preview"); await("运行结果")
            gesture(false, "14-result-back-complete"); await("保存节点"); capture("10-return-editor")
            results.add("result_returns_to_editor")
            pause(); check(find(root(), "运行结果") == null) { "A consumed result reopened" }
            for (status in listOf(RunStatus.FAILED, RunStatus.TIMED_OUT)) {
                fakeRuntime.hold = true
                click("editor_run"); await("取消运行")
                fakeRuntime.finishPending(status)
                await("运行结果"); back(); await("保存节点")
            }
            fakeRuntime.hold = false
            fakeRuntime.failSubmission = true
            click("editor_run"); await("运行结果"); await("提交失败验证")
            back(); await("保存节点"); fakeRuntime.failSubmission = false
            results.add("failed_timed_out_and_rejected_runs_open_results")
            gesture(true, "15-editor-back-preview"); await("保存节点")
            gesture(false, "16-editor-back-complete"); await("放弃修改？"); click("node_discard_confirm"); await("编辑一键指令")
            results.add(if (android.os.Build.VERSION.SDK_INT >= 34) "predictive_result_and_editor_cancel_complete" else "app_swipe_result_and_editor_cancel_complete")
            } else click(rule.name)
            click("node_row_${rule.actions.single().id}"); await("保存节点")
            val savedBefore = editor().text.toString()
            check(savedBefore == rule.actions.single().source) { "Reopening reused the discarded editor document" }
            ui { editor().text.insert(0, 0, "// uncommitted\n") }
            back(); await("放弃修改？"); click("继续编辑"); await("保存节点")
            ui { check(editor().text.toString().startsWith("// uncommitted")) }
            back(); await("放弃修改？"); click("node_discard_confirm"); await("编辑一键指令")
            click("node_row_${rule.actions.single().id}"); await("保存节点")
            ui { check(editor().text.toString() == savedBefore); editor().text.insert(0, 0, "// applied to parent\n") }
            click("保存节点"); await("编辑一键指令")
            check(repo.getRule(rule.id).actions.single().source == rule.actions.single().source)
            val staged = requireNotNull(repo.edits.find(rule.id))
            check(staged.modified && staged.working.value.actions.single().source.startsWith("// applied to parent")) {
                "Code save did not stage the edited document: ${staged.working.value.actions.single().source}"
            }
            back(); await("保存更改？"); click("放弃"); await(rule.name)
            click(rule.name); click("node_row_${rule.actions.single().id}"); await("保存节点")
            ui { check(editor().text.toString() == rule.actions.single().source) }
            back(); await("编辑一键指令")
            results.add("code_continue_discard_apply_then_command_discard")
            click("node_row_${rule.actions.single().id}"); await("保存节点")
            ui { editor().text.insert(0, 0, "// explicitly published\n") }
            click("保存节点"); await("编辑一键指令")
            check(!repo.getRule(rule.id).actions.single().source.startsWith("// explicitly published"))
            click("保存"); await(rule.name)
            check(repo.getRule(rule.id).actions.single().source.startsWith("// explicitly published"))
            click(rule.name); click("node_row_${rule.actions.single().id}"); await("保存节点")
            ui { check(editor().text.toString().startsWith("// explicitly published")) }
            back(); await("编辑一键指令")
            results.add("explicit_command_save_survives_reopen")
            if (!exitOnly) {
            back(); click("设置"); click("主题设置")
            scrollTo("theme_scale_slider")
            val scaleBefore = repo.appearance.value.scalePercent
            val savedScaleBefore = repo.savedAppearance.value?.scalePercent
            dragSlider("theme_scale_slider", .12f) {
                check(repo.appearance.value.scalePercent < scaleBefore) { "Global scale did not preview while dragging: ${repo.appearance.value.scalePercent}/$scaleBefore" }
                check(repo.savedAppearance.value?.scalePercent == savedScaleBefore) { "Global scale persisted during drag" }
                capture("23-live-global-scale")
            }
            results.add("global_scale_live_preview_retains_drag")
            scrollTo("glass_blur_radius")
            val blurBefore = repo.savedAppearance.value!!.bottomBar.glass.blurRadiusDp ?: 20
            dragSlider("glass_blur_radius", .05f, cancel = true) {
                check((repo.appearance.value.bottomBar.glass.blurRadiusDp ?: 20) < blurBefore)
                val preview = repo.appearance.value
                repo.setLayout(true, repo.directLayout.value)
                SystemClock.sleep(300)
                check(repo.appearance.value == preview) { "Metadata refresh overwrote a live preview" }
                check((repo.savedAppearance.value!!.bottomBar.glass.blurRadiusDp ?: 20) == blurBefore)
                capture("25-live-bottom-blur")
            }
            val deadline = SystemClock.elapsedRealtime() + 5000
            while (repo.savedAppearance.value?.bottomBar?.glass?.blurRadiusDp != repo.appearance.value.bottomBar.glass.blurRadiusDp && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
            check(repo.savedAppearance.value!!.bottomBar.glass.blurRadiusDp == repo.appearance.value.bottomBar.glass.blurRadiusDp)
            scrollTo("底栏预览"); capture("26-bottom-preview")
            results.add("bottom_bar_live_preview_cancel_commit_and_metadata_race")
            back(); click("编辑器设置")
            ui { repo.appearance.value = savedAppearance.copy(themeMode = "DARK") }; pause(); capture("11-dark-settings")
            results.add("dark_theme")
            ui { repo.appearance.value = repo.appearance.value.copy(scalePercent = 110); preferences.update(preferences.preferences.value.copy(textSize = 28)) }
            pause(); await("编辑器设置"); capture("20-large-display-settings")
            results.add("large_app_scale_and_font_preview")
            }
            File(directory, "result.json").writeText(JSONObject().put("passed", results).put("failed", 0).toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_EDITOR_UI ${results.size} passed\n$directory") })
        } catch (error: Throwable) {
            runCatching {
                fun dump(node: AccessibilityNodeInfo?, depth: Int = 0): String {
                    if (node == null) return ""
                    return " ".repeat(depth) + "${node.className} ${node.text} ${node.contentDescription} ${node.viewIdResourceName} visible=${node.isVisibleToUser} enabled=${node.isEnabled} clickable=${node.isClickable} bounds=${android.graphics.Rect().also(node::getBoundsInScreen)}\n" +
                        (0 until node.childCount).joinToString("") { dump(node.getChild(it), depth + 1) }
                }
                File(directory, "failure-tree.txt").writeText(dump(root()))
                File(directory, "failure-edit-session.txt").writeText(repo.edits.find(rule.id)?.let { "modified=${it.modified}, closed=${it.closed}\n${it.working.value}" }.orEmpty())
                File(directory, "failure-running.txt").writeText("${repo.executions.running.value}\n${repo.executions.records.value}\n${repo.executions.submissions.value}\n${fakeRuntime.records}")
            }
            runCatching { capture("failure") }
            File(directory, "result.json").writeText(JSONObject().put("passed", results).put("error", android.util.Log.getStackTraceString(error)).toString(2))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stack", android.util.Log.getStackTraceString(error)); putString("artifacts", directory.toString()) })
        } finally {
            ui { preferences.update(savedPrefs); preferences.updateLayout(savedLayout); repo.setAppearance { savedAppearance }; activity?.finish() }
            repo.runtime.value = null
        }
    }

    internal open class FakeRuntime(private val repo: com.hewei.hukori.data.Repository) : IHukoriRuntime.Stub() {
        override fun gestureControl(request:String):String = error("Gesture recording is not provided by this fixture")
        override fun submitExternal(payload:String,receipt:com.hewei.hukori.ipc.IHukoriExternalReceipt):Unit = error("External ingress is outside this fixture")
        override fun getActiveExternalOccurrences():String = error("External ingress is outside this fixture")
        override fun attachPanelHost(host: com.hewei.hukori.ipc.IHukoriPanelHost) {}
        override fun detachPanelHost(host: com.hewei.hukori.ipc.IHukoriPanelHost) {}
        var savedWifi: List<SavedWifiNetwork> = emptyList()
        override fun getSavedWifiNetworks() = Wire.json.encodeToString(kotlinx.serialization.builtins.ListSerializer(SavedWifiNetwork.serializer()), savedWifi)
        override fun getNotificationHideRules() = "{\"rules\":[],\"ready\":true}"
        override fun restoreNotificationHideRules(hideId: String, all: Boolean) = "{\"status\":\"SUBMITTED\"}"

        override fun attachSystemBarHost(host:com.hewei.hukori.ipc.IHukoriSystemBarHost) {}
        override fun detachSystemBarHost(host:com.hewei.hukori.ipc.IHukoriSystemBarHost) {}
        override fun attachNotificationHost(host:com.hewei.hukori.ipc.IHukoriNotificationHost) {}
        override fun detachNotificationHost(host:com.hewei.hukori.ipc.IHukoriNotificationHost) {}
        override fun notificationAppReady() {}
        override fun notificationCallback(key:String,token:String,action:String,reply:String)="fixture"

        override fun attachDialogHost(host:com.hewei.hukori.ipc.IHukoriDialogHost) {}
        override fun detachDialogHost(host:com.hewei.hukori.ipc.IHukoriDialogHost) {}
        override fun startInputPick(request:String,callback:com.hewei.hukori.ipc.IHukoriPickResult):String=error("Picker is not provided by this fixture")
        override fun cancelInputPick(requestId:String){}
        override fun attachNetworkPeer(host:com.hewei.hukori.ipc.IHukoriNetworkHost) = Unit
        override fun detachNetworkPeer(host:com.hewei.hukori.ipc.IHukoriNetworkHost) = Unit
        override fun getNetworkPeer():com.hewei.hukori.ipc.IHukoriNetworkHost? = null
        override fun networkBackendChanged() = Unit
        override fun attachScreenshotHost(host:com.hewei.hukori.ipc.IHukoriScreenshotHost,application:Boolean) {}
        override fun detachScreenshotHost(host:com.hewei.hukori.ipc.IHukoriScreenshotHost,application:Boolean) {}
        override fun getScreenshotHostState(application:Boolean)=com.hewei.hukori.model.Wire.json.encodeToString(com.hewei.hukori.model.ScreenshotHostState())
        override fun selectScreenshotArea(configuration:String,callback:com.hewei.hukori.ipc.IHukoriScreenshotResult):String=error("fixture")
        override fun cancelScreenshotSelection(requestId:String) {}
        override fun openScreenshotArtifact(requestId:String):android.os.ParcelFileDescriptor=error("fixture")
        @Volatile var dialogState: DialogHostState? = null
        override fun getRuntimeWindowState(query:String)=Wire.json.encodeToString(RuntimeWindowState(
            query=Wire.json.decodeFromString<RuntimeWindowQuery>(query), levels=dialogState?.levels.orEmpty(),
            surfaceCaptureAvailable=dialogState?.captureAvailable==true, error=dialogState?.error.orEmpty()))
        override fun getDialogHostState() = dialogState?.let { Wire.json.encodeToString(it) } ?: "{}"
        companion object { val output = "  第一行\r\n\r\n\t中文与 emoji 😀\n" + (1..120).joinToString("\n") { "line $it = value" } + "\n" }
        val records = ConcurrentHashMap<String, ExecutionRecord>()
        val definitions = java.util.concurrent.CopyOnWriteArrayList<RuleDefinition>()
        @Volatile var detailDelayMs = 0L
        @Volatile var detailGate: java.util.concurrent.CountDownLatch? = null
        @Volatile private var listener: IHukoriExecutionListener? = null
        @Volatile var protocol = 6
        @Volatile var deviceState = DeviceCapabilityState()
        @Volatile var stateOverride: RuntimeState? = null
        val hasExecutionListener: Boolean get() = listener != null
        fun publishState(value: RuntimeState) {
            val target = checkNotNull(listener) { "No execution listener registered for the state callback" }
            stateOverride = value
            target.onExecutionsChanged()
        }
        var onExecute: ((RuleDefinition) -> Unit)? = null
        @Volatile var hold = false
        @Volatile var failSubmission = false
        fun finishPending(status: RunStatus) {
            records.replaceAll { _, record -> if (record.status == RunStatus.RUNNING)
                record.copy(status = status, steps = record.steps.map { it.copy(status = status) }) else record }
            listener?.onExecutionsChanged()
        }
        override fun queryShortcuts(packageName:String,userId:Int,pinnedOnly:Boolean):String = "{\"items\":[]}"
        override fun startCapabilityCapture(request:String,callback:com.hewei.hukori.ipc.IHukoriPickResult):String = error("本替身不执行真实采集")
        override fun cancelCapabilityCapture(requestId:String) {}
        override fun getTileDefaultNetwork(userId:Int):android.net.Network? = null
        override fun getTileSensorBlocked(userId:Int,sensorId:Int):Boolean = false
        override fun getTileColorActivated(userId:Int,reduceBrightColors:Boolean):Boolean = false
        override fun getTileMobileData(userId:Int):IntArray = intArrayOf(-1,-1)
        override fun getTileActiveSubscription(userId:Int):Int = -1
        override fun openApplicationDirectory(observer: IHukoriDirectoryObserver): IHukoriApplicationDirectory =
            throw UnsupportedOperationException("This legacy runtime has no system application directory")
        override fun getProtocolVersion() = protocol
        override fun getState() = Wire.json.encodeToString(stateOverride ?: RuntimeState(connected = true, running = records.values.filter { it.status == RunStatus.RUNNING }.map { it.id }))
        override fun getRecords() = Wire.json.encodeToString(records.values.toList())
        override fun getExecutionRecords(ids: Array<out String>) = Wire.json.encodeToString(ids.mapNotNull(records::get))
        override fun getDeviceCapabilityState() = Wire.json.encodeToString(deviceState)
        override fun getExecutionOutput(id: String, offset: Int): String {
            check(detailGate?.await(15, java.util.concurrent.TimeUnit.SECONDS) != false) { "Detail test gate timed out" }
            if (detailDelayMs > 0) Thread.sleep(detailDelayMs)
            return Wire.json.encodeToString(outputPage(Wire.json.encodeToString(ExecutionDetail(listOf(ResultSection("jsRet", output)))), offset))
        }
        override fun executeStoredDraft(id: String): String = execute(RuleCodec.decode(com.hewei.hukori.store.proto.StoreProto.Rule.parseFrom(repo.client!!.entry("execution-draft", id)!!.value)))
        override fun executeDraft(definition: String) = execute(Wire.json.decodeFromString<RuleDefinition>(definition))
        private fun execute(rule: RuleDefinition): String {
            check(!failSubmission) { "提交失败验证" }
            definitions.add(rule); onExecute?.invoke(rule)
            val node = rule.actions.first { it.enabled }
            val record = ExecutionRecord(ruleId = rule.id, ruleName = rule.name, environment = "owned fixture", actualProcess = "owned-test", uid = android.os.Process.myUid(), status = RunStatus.SUCCESS,
                detailAvailable = true, steps = listOf(StepRecord(node.id, node.language, false, RunStatus.SUCCESS, 5, output = mapOf("jsRet" to output.take(384)), executionThread = "owned-thread", executionDurationNs = 123_456, actualProcess = "owned-test", actualUid = android.os.Process.myUid())))
            records[record.id] = if (hold) record.copy(status = RunStatus.RUNNING) else record; return record.id
        }
        override fun cancel(id: String) { records.computeIfPresent(id) { _, record -> record.copy(status = RunStatus.CANCELLED) } }
        override fun run(ruleId: String) = error("unused")
        override fun updateRules(snapshot: String) {}
        override fun submit(event: String) {}
        override fun getSnapshot() = Wire.json.encodeToString(RuleSnapshot())
        override fun attachShell(shell: IHukoriShell) {}
        override fun systemUiHeartbeat() {}
        override fun attachInjectedShell(shell: IHukoriShell) {}
        override fun detachInjectedShell(shell: IHukoriShell) {}
        override fun registerExecutionListener(listener: IHukoriExecutionListener) { this.listener = listener }
        override fun unregisterExecutionListener(listener: IHukoriExecutionListener) { if(this.listener === listener)this.listener = null }
        override fun registerLifecycleListener(listener: IHukoriRuntimeLifecycle) {}
        override fun unregisterLifecycleListener(listener: IHukoriRuntimeLifecycle) {}
        override fun registerHookListener(listener: IHukoriStoreListener) {}
        override fun unregisterHookListener(listener: IHukoriStoreListener) {}
        override fun getHookPage(request: ByteArray) = ByteArray(0)
        override fun submitBatch(events: ByteArray) {}
        override fun connectHookPeer(lifetime: android.os.IBinder): IHukoriHookPeer = error("unused")
    }
}
