package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Physical single taps/gestures. Mock execution values are UI fixtures, never performance samples. */
object ContinuousInteractionChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        val app = runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName == "com.hewei.hukori.immersiveui.editorcheck")
        val repo = app.repository
        val directory = File(app.getExternalFilesDir(null), "continuous-${System.currentTimeMillis()}").apply { mkdirs() }
        val checks = JSONArray(); val timings = JSONArray(); val taps = JSONArray()
        val appearance = repo.appearance.value
        var activity: Activity? = null
        val fake = EditorUiChecks.FakeRuntime(repo)
        fun ui(block: () -> Unit) {
            var failure: Throwable? = null
            runner.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
            failure?.let { throw it }
        }
        fun root(): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 34) runner.uiAutomation.clearCache()
            else runner.uiAutomation.serviceInfo = runner.uiAutomation.serviceInfo
            return runner.uiAutomation.rootInActiveWindow?.takeIf { it.packageName?.toString() == app.packageName }
        }
        fun find(node: AccessibilityNodeInfo?, name: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && (node.text?.toString() == name || node.contentDescription?.toString() == name || node.viewIdResourceName == name)) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.width() > 4 && bounds.height() > 4) return node
            }
            repeat(node.childCount) { find(node.getChild(it), name)?.let { return it } }
            return null
        }
        fun waitFor(message: String, timeout: Long = 8000, test: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + timeout
            while (!test()) { check(SystemClock.uptimeMillis() < until) { message }; SystemClock.sleep(8) }
        }
        fun await(name: String): AccessibilityNodeInfo {
            var value: AccessibilityNodeInfo? = null
            waitFor("Missing $name") { value = find(root(), name); value != null }
            return value!!
        }
        fun tap(name: String) {
            var bounds = Rect()
            waitFor("Control not fully visible: $name") {
                val node = find(root(), name)
                if (node != null) node.getBoundsInScreen(bounds)
                node != null && (name != "editor_run" || bounds.width() >= (40 * app.resources.displayMetrics.density).toInt())
            }
            check(root() != null) { "Owned UI lost foreground before tap" }
            taps.put(JSONObject().put("name", name).put("bounds", bounds.toShortString()).put("atNs", SystemClock.elapsedRealtimeNanos()))
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
        }
        fun back() { check(root() != null) { "Owned UI lost foreground before back" }; runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) }
        fun capture(name: String) {
            if (root() == null) return
            runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
        fun gesture(cancel: Boolean, result: Boolean = false) {
            val bounds = Rect().also { await(if (result) "运行结果" else if (find(root(), "editor_run") != null) "editor_run" else "command_title"); root()!!.getBoundsInScreen(it) }
            // API 33 exposes only system-back completion. Start inside the app toolbar there
            // so Miuix can drive progress and the run button is visible before the tap.
            val startX = if (android.os.Build.VERSION.SDK_INT < 34) bounds.width() * .08f else 1f
            val gestureY = if (android.os.Build.VERSION.SDK_INT < 34) bounds.height() * .075f else bounds.height() * .58f
            val down = SystemClock.uptimeMillis(); val end = bounds.width() * (if (cancel) .48f else .95f)
            fun event(action: Int, x: Float) {
                val input = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, gestureY, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { check(runner.uiAutomation.injectInputEvent(input, true)) } finally { input.recycle() }
            }
            event(MotionEvent.ACTION_DOWN, startX)
            repeat(12) { event(MotionEvent.ACTION_MOVE, startX + (end - startX) * (it + 1) / 12); SystemClock.sleep(12) }
            if (!result) capture(if (cancel) "gesture-cancel-progress" else "gesture-commit-progress")
            if (cancel && android.os.Build.VERSION.SDK_INT < 34) {
                repeat(12) { event(MotionEvent.ACTION_MOVE, end + (startX - end) * (it + 1) / 12); SystemClock.sleep(12) }
                event(MotionEvent.ACTION_UP, startX)
            } else event(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, end)
        }
        val rule = newCommandDefinition(true).copy(id = "owned-continuous-command", name = "连续交互验证", description = "",
            actions = listOf(ScriptNode(id = "owned-continuous-node", source = "'owned UI fixture';")))
        try {
            repo.save(rule)
            runBlocking { repo.edits.open(rule.id, rule, true).also { it.declineRecovery(); it.discard() } }
            repo.runtime.value = fake
            repo.setLayout(true, ListPreferences(columns = 1))
            repo.setAppearance { it.copy(themeMode = "LIGHT", scalePercent = 100, swipeBack = true, predictiveBack = true, blurEnabled = true) }
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await(rule.name); capture("01-home")
            val bar = Rect().also(await("bottom_navigation")::getBoundsInScreen)
            tap("添加指令"); await("从文件导入"); capture("02-add-open")
            val openBar = Rect().also(await("bottom_navigation")::getBoundsInScreen)
            check(bar == openBar) { "Opening add menu moved the bottom bar: $bar -> $openBar" }
            tap("关闭新增菜单"); await("添加指令")
            checks.put("menu_preserves_bottom_bar_geometry")
            tap(rule.name); await("command_title"); tap("node_row_${rule.actions.single().id}"); await("editor_run")
            ui { activity!!.window.insetsController?.hide(android.view.WindowInsets.Type.ime()) }
            waitFor("IME still visible") { var visible = false; ui { visible = activity!!.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true }; !visible }
            fake.hold = true; fake.detailDelayMs = 450
            val detailGate = java.util.concurrent.CountDownLatch(1); fake.detailGate = detailGate
            tap("editor_run"); waitFor("First run was not submitted") { fake.definitions.size == 1 }
            check(find(root(), "运行结果") == null) { "Result opened before terminal execution" }
            val terminalAt = SystemClock.elapsedRealtimeNanos()
            fake.finishPending(RunStatus.SUCCESS)
            await("运行结果")
            val enteredAt = SystemClock.elapsedRealtimeNanos()
            check(detailGate.count == 1L) { "Detail gate released early" }
            timings.put(JSONObject().put("terminalToRouteNs", enteredAt - terminalAt).put("detailHeldUntilRoute", true))
            detailGate.countDown(); fake.detailGate = null
            waitFor("Complete result never reported its first draw") { repo.executions.submissions.value.values.any { (it.executionId?.let(fake.records::containsKey) == true) && it.resultVisibleDurationNs != null } }
            val first = repo.executions.submissions.value.values.first { (it.executionId?.let(fake.records::containsKey) == true) && it.resultVisibleDurationNs != null }
            check(first.resultVisibleDurationNs!! >= 450_000_000L)
            capture("03-result")
            checks.put("terminal_navigation_precedes_detail_and_visible_total_includes_draw")
            fake.hold = false; fake.detailDelayMs = 0
            for (pause in listOf(0L, 16L, 50L, 100L)) repeat(5) { round ->
                val count = fake.definitions.size
                gesture(false, result = true)
                if (pause > 0) SystemClock.sleep(pause)
                val tapAt = SystemClock.elapsedRealtimeNanos()
                tap("editor_run")
                waitFor("Single run tap lost after result back: delay=$pause round=$round") { fake.definitions.size == count + 1 }
                val latestExecution = fake.records.values.maxBy { it.startedAt }.id
                waitFor("New result did not draw: $latestExecution") {
                    repo.executions.submissions.value.values.any { it.executionId == latestExecution && it.resultVisibleDurationNs != null }
                }
                await("运行结果")
                timings.put(JSONObject().put("delayMs", pause).put("round", round).put("tapToResultNs", SystemClock.elapsedRealtimeNanos() - tapAt))
            }
            checks.put("twenty_single_tap_reruns_without_settle_waits")
            gesture(false, result = true); await("editor_run")
            gesture(true); await("editor_run")
            gesture(false); await("command_title")
            gesture(false); await(rule.name)
            checks.put("consecutive_predictive_cancel_and_two_level_back")
            capture("04-home-after-continuous-back")
            for (theme in listOf("LIGHT", "DARK")) for (style in BottomBarStyle.entries) {
                repo.setAppearance { it.copy(themeMode = theme, bottomBar = it.bottomBar.copy(style = style)) }
                waitFor("Appearance persistence") { repo.savedAppearance.value?.themeMode == theme && repo.savedAppearance.value?.bottomBar?.style == style }
                await("添加指令"); SystemClock.sleep(600) // Visual evidence only; rapid interaction cases above never settle-wait.
                ui {
                    @Suppress("DEPRECATION")
                    check(activity!!.window.statusBarColor == android.graphics.Color.TRANSPARENT &&
                        activity!!.window.navigationBarColor == android.graphics.Color.TRANSPARENT) { "Opaque system bar" }
                    if (android.os.Build.VERSION.SDK_INT >= 29) check(!activity!!.window.isNavigationBarContrastEnforced)
                }
                val closedBar = Rect().also(await("bottom_navigation")::getBoundsInScreen)
                capture("home-$theme-$style")
                tap("添加指令"); await("从文件导入"); SystemClock.sleep(600)
                check(Rect().also(await("bottom_navigation")::getBoundsInScreen) == closedBar)
                capture("menu-$theme-$style")
                tap("关闭新增菜单"); SystemClock.sleep(600)
            }
            checks.put("all_home_bar_styles_light_and_dark_with_blur_and_transparent_windows")
            for (theme in listOf("LIGHT", "DARK")) {
                repo.setAppearance { it.copy(themeMode = theme) }
                await(rule.name); SystemClock.sleep(500)
                tap(rule.name); await("command_title"); SystemClock.sleep(400)
                tap("外观与进阶选项"); await("颜色"); SystemClock.sleep(400)
                tap("颜色"); await("卡片颜色"); SystemClock.sleep(500)
                ui {
                    fun dialogWindow(view: android.view.View): android.view.Window? {
                        if (view is androidx.compose.ui.window.DialogWindowProvider) return view.window
                        if (view is android.view.ViewGroup) repeat(view.childCount) { index ->
                            dialogWindow(view.getChildAt(index))?.let { return it }
                        }
                        return null
                    }
                    val popup = android.view.inspector.WindowInspector.getGlobalWindowViews()
                        .mapNotNull(::dialogWindow).firstOrNull() ?: error("Window sheet not found")
                    @Suppress("DEPRECATION")
                    check(popup.navigationBarColor == android.graphics.Color.TRANSPARENT && popup.statusBarColor == android.graphics.Color.TRANSPARENT)
                    check(!popup.isNavigationBarContrastEnforced)
                }
                capture("popup-$theme")
                tap("完成"); await("颜色"); back(); await("command_title"); back(); await(rule.name)
            }
            checks.put("independent_window_sheets_transparent_light_and_dark")
            File(directory, "result.json").writeText(JSONObject().put("passed", checks).put("timings", timings).put("taps", taps).put("mockExecution", true).toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("artifacts", directory.toString()); putString("passed", checks.toString()) })
        } catch (error: Throwable) {
            runCatching { capture("failure") }
            File(directory, "failure-state.txt").writeText("definitions=${fake.definitions.size}\n${repo.executions.running.value}\n${repo.executions.submissions.value}\n${repo.executions.records.value}")
            File(directory, "result.json").writeText(JSONObject().put("passed", checks).put("timings", timings).put("taps", taps).put("error", android.util.Log.getStackTraceString(error)).toString(2))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("artifacts", directory.toString()); putString("stack", android.util.Log.getStackTraceString(error)) })
        } finally {
            fake.detailGate?.countDown()
            ui { activity?.finish(); repo.setAppearance { appearance } }
            repo.runtime.value = null
        }
    }
}
