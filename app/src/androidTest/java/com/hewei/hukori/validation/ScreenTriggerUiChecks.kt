package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.Card
import java.io.File

/** Isolated form + owned local-store roundtrips. Never enables system rules or connects to the backend. */
object ScreenTriggerUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.screen.editorcheck")
        val directory = File(runner.targetContext.getExternalFilesDir(null), "screen-triggers-${System.currentTimeMillis()}").apply { mkdirs() }
        var activity: MainActivity? = null
        var spec by mutableStateOf(TriggerSpec(StateTriggers.WIFI))
        var passed = 0
        fun ui(block: () -> Unit) { var failure: Throwable? = null; runner.runOnMainSync { try { block() } catch (e: Throwable) { failure = e } }; failure?.let { throw it } }
        fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && (node.text?.toString() == text || node.contentDescription?.toString() == text)) return node
            repeat(node.childCount) { find(node.getChild(it), text)?.let { return it } }; return null
        }
        fun root(): AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 34) runner.uiAutomation.clearCache(); return runner.uiAutomation.rootInActiveWindow }
        fun await(text: String): AccessibilityNodeInfo {
            val deadline = SystemClock.elapsedRealtime() + 10000
            while (SystemClock.elapsedRealtime() < deadline) { find(root(), text)?.let { return it }; SystemClock.sleep(80) }
            error("Missing UI: $text")
        }
        fun click(text: String) { var node = await(text); while (!node.isClickable) node = requireNotNull(node.parent); check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)); SystemClock.sleep(220) }
        fun capture(name: String) { runner.uiAutomation.takeScreenshot()?.let { bitmap -> File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() } }
        fun fields(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = if (node == null) emptyList() else
            (if (node.isVisibleToUser && node.isEditable) listOf(node) else emptyList()) + (0 until node.childCount).flatMap { fields(node.getChild(it)) }
        val repo = (runner.targetContext.applicationContext as com.hewei.hukori.HukoriApplication).repository
        Thread.setDefaultUncaughtExceptionHandler { _, error -> File(directory, "uncaught.txt").writeText(error.stackTraceToString()); kotlin.system.exitProcess(2) }
        try {
            val connectionDeadline = SystemClock.elapsedRealtime() + 10000
            while (!repo.publish()) { check(SystemClock.elapsedRealtime() < connectionDeadline); SystemClock.sleep(50) }
            val searches = mapOf("屏幕旋转" to ScreenTriggers.ORIENTATION, "亮屏时间" to ScreenTriggers.DURATION,
                "启动时首次屏幕解锁" to ScreenTriggers.UNLOCK, "有线耳机" to ScreenTriggers.HEADSET)
            searches.forEach { (word, provider) -> check(repo.capabilityQuery(CapabilityQuery(kind = CapabilityKind.TRIGGER, text = word)).items.any { it.provider == provider }) }
            activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui { activity!!.setContent { HukoriAppTheme { key(spec.provider) { PageList(spec.title(), {}) {
                item { Card { TriggerFields(spec) { spec = it } } }
            } } } } }
            for (definition in ScreenTriggers.definitions) {
                ui { spec = requireNotNull(definition.trigger) }
                await(definition.name)
                when (spec.provider) {
                    ScreenTriggers.ORIENTATION -> { click("目标方向"); click("270°"); ui { check(ScreenTriggers.text(spec, "orientation") == "270") } }
                    ScreenTriggers.STATE -> { click("触发状态"); click("息屏时"); ui { check(ScreenTriggers.text(spec, "state") == "OFF") } }
                    ScreenTriggers.DURATION -> {
                        click("计时方式"); click("本次开机累计亮屏"); click("时间单位"); click("小时")
                        val until = SystemClock.elapsedRealtime() + 8000
                        var inputs = fields(root())
                        while (inputs.size != 1 && SystemClock.elapsedRealtime() < until) { SystemClock.sleep(80); inputs = fields(root()) }
                        check(inputs.single().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "2") }))
                        SystemClock.sleep(180)
                        ui { check(ScreenTriggers.durationMillis(spec) == 7_200_000L) }
                    }
                    ScreenTriggers.UNLOCK -> { click("触发方式"); click("本次开机首次解锁"); ui { check(ScreenTriggers.text(spec, "mode") == "FIRST_BOOT") } }
                    ScreenTriggers.HEADSET -> {
                        click("耳机类型"); click("USB 耳机"); click("触发状态"); click("断开时")
                        ui { check(ScreenTriggers.text(spec, "kind") == "USB"); check(ScreenTriggers.text(spec, "state") == "OFF") }
                    }
                }
                ui {
                    CapabilityRules.validateTrigger(spec)
                    check(Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(TriggerSpec.serializer(), spec)) == spec)
                    com.hewei.hukori.ui.icons.IconRegistry.resolve(definition.icon)
                }
                val expected = spec
                val rule = RuleDefinition(id = "screen-ui-${definition.trigger!!.provider}", hook = null, automatic = true, enabled = false,
                    triggers = listOf(TriggerInstance(spec = expected)), actions = listOf(ScriptNode(source = "1")))
                repo.save(rule)
                val restored = repo.getRule(rule.id)
                check(restored.triggerInstances().single().spec == expected)
                val shared = CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(listOf(restored))))
                check(shared.rules.single().triggerInstances().single().spec == expected)
                ui { spec = TriggerSpec(StateTriggers.WIFI) }
                runner.waitForIdleSync()
                ui { spec = restored.triggerInstances().single().spec }
                await(definition.name)
                capture(definition.trigger!!.provider.replace('.', '-')); passed++
            }
            File(directory, "result.txt").writeText("HUKORI_SCREEN_TRIGGER_UI passed=$passed failed=0\n")
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_SCREEN_TRIGGER_UI passed=$passed failed=0"); putString("directory", directory.absolutePath) })
        } catch (e: Throwable) {
            capture("failure"); File(directory, "failure.txt").writeText(android.util.Log.getStackTraceString(e))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_SCREEN_TRIGGER_UI passed=$passed failed=1\n${android.util.Log.getStackTraceString(e)}"); putString("directory", directory.absolutePath) })
        } finally { activity?.let { ui { it.finish() } } }
    }
}
