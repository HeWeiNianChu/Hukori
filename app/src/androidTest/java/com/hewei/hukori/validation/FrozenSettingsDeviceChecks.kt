package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.data.Repository
import com.hewei.hukori.model.RuntimePreferences
import com.hewei.hukori.data.StoreConnectionState
import java.io.File
import org.json.JSONObject

/** Only this task's isolated application and preferences. Never touches framework configuration. */
object FrozenSettingsDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.frozencheck")
        val directory = File(runner.targetContext.getExternalFilesDir(null), "frozen-settings-${System.currentTimeMillis()}").apply { mkdirs() }
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val saved = repo.snapshot.value.runtime
        val appearance = repo.appearance.value
        var activity: Activity? = null
        var passed = false
        val result = JSONObject()
        fun tree(n: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = if (n == null) emptyList() else listOf(n) + (0 until n.childCount).flatMap { tree(n.getChild(it)) }
        fun find(label: String) = tree(runner.uiAutomation.rootInActiveWindow).firstOrNull { it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label) }
        fun await(label: String): AccessibilityNodeInfo {
            val end = SystemClock.elapsedRealtime() + 8000
            while (SystemClock.elapsedRealtime() < end) { find(label)?.let { return it }; SystemClock.sleep(80) }
            error("Missing UI: $label")
        }
        fun click(label: String) {
            val end = SystemClock.elapsedRealtime() + 8000
            while (SystemClock.elapsedRealtime() < end) {
                val matches = tree(runner.uiAutomation.rootInActiveWindow).filter { it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label) }
                for (match in matches) {
                    var node: AccessibilityNodeInfo? = match
                    while (node != null && !node.isClickable) node = node.parent
                    if (node != null && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        runner.waitForIdleSync();SystemClock.sleep(300);return
                    }
                }
                SystemClock.sleep(80)
            }
            error("No clickable UI: $label")
        }
        fun checked(): Boolean {
            var row = await("JavaScript 执行加速")
            while (tree(row).none { it.isCheckable }) row = requireNotNull(row.parent)
            return tree(row).first { it.isCheckable }.isChecked
        }
        fun awaitSaved(expected: Boolean) {
            val end = SystemClock.elapsedRealtime() + 5000
            while (SystemClock.elapsedRealtime() < end) {
                if (repo.snapshot.value.runtime.jsAccelerationEnabled == expected && checked() == expected) return
                SystemClock.sleep(80)
            }
            check(repo.snapshot.value.runtime.jsAccelerationEnabled == expected)
            check(checked() == expected)
        }
        fun capture(name: String) {
            SystemClock.sleep(300)
            val bitmap = requireNotNull(runner.uiAutomation.takeScreenshot())
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) };bitmap.recycle()
        }
        fun launch(fontScale: Float = 1f) {
            activity = runner.startActivitySync(runner.targetContext.packageManager.getLaunchIntentForPackage(runner.targetContext.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("ownedFrozenFontScale",fontScale))
            click("设置");click("脚本执行环境");await("JavaScript 执行加速")
        }
        try {
            repo.updateRuntime(RuntimePreferences())
            repo.setAppearance { it.copy(themeMode = "LIGHT") }
            launch();check(!checked());capture("01-default-off-light")
            val connection = repo.connection.value
            repo.connection.value = StoreConnectionState.READ_ONLY_CACHE
            click("JavaScript 执行加速");SystemClock.sleep(400);check(!checked() && !repo.snapshot.value.runtime.jsAccelerationEnabled)
            repo.connection.value = connection
            click("JavaScript 执行加速");awaitSaved(true)
            check(Repository(app, connectFramework = false).snapshot.value.runtime.jsAccelerationEnabled)
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);click("脚本执行环境");check(checked())
            runner.runOnMainSync { activity?.finish() };runner.waitForIdleSync();launch();check(checked())
            click("Javascript / Mvel")
            val end=SystemClock.elapsedRealtime()+5000
            while(repo.snapshot.value.runtime.scriptsEnabled && SystemClock.elapsedRealtime()<end)SystemClock.sleep(50)
            check(!repo.snapshot.value.runtime.scriptsEnabled && repo.snapshot.value.runtime.jsAccelerationEnabled)
            capture("02-disabled-preserves-choice")
            click("Javascript / Mvel");click("JavaScript 执行加速");awaitSaved(false)
            repo.setAppearance { it.copy(themeMode = "DARK", scalePercent = 110) }
            SystemClock.sleep(700)
            runner.runOnMainSync { activity?.finish() };runner.waitForIdleSync();launch(1.4f)
            check(kotlin.math.abs(requireNotNull(activity).resources.configuration.fontScale - 1.4f) < .01f)
            capture("03-dark-font-140-percent")
            passed=true
        } catch (error: Throwable) {
            result.put("error",android.util.Log.getStackTraceString(error));runCatching { capture("failure") }
        } finally {
            repo.updateRuntime(saved);repo.setAppearance { appearance }
            runner.runOnMainSync { activity?.finish() }
        }
        result.put("passed",passed).put("scope","Isolated frozencheck UI, storage reread and activity recreation; app scale 110%, activity-only font 140%, no system font change")
        File(directory,"result.json").writeText(result.toString(2))
        runner.finish(if(passed)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply { putString("directory",directory.path);putString("stream","HUKORI_FROZEN_SETTINGS passed=$passed") })
    }
}
