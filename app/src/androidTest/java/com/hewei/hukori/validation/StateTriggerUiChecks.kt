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

/** Isolated form-only fixture. Never saves/enables system rules or connects to the system backend. */
object StateTriggerUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.state.editorcheck")
        val directory = File(runner.targetContext.getExternalFilesDir(null), "state-triggers-${System.currentTimeMillis()}").apply { mkdirs() }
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
        try {
            activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui { activity!!.setContent { HukoriAppTheme { key(spec.provider) { PageList(StateTriggers.title(spec.provider), {}) {
                item { Card { StateTriggerFields(spec) { spec = it } } }
            } } } } }
            for (definition in StateTriggers.definitions) {
                ui { spec = requireNotNull(definition.trigger) }
                await(definition.name)
                if (spec.provider != StateTriggers.WIFI_SIGNAL) {
                    click("触发状态"); click(StateTriggers.targetLabels(spec.provider).getValue("OFF"))
                    ui { check(StateTriggers.text(spec, "state") == "OFF"); CapabilityRules.validateTrigger(spec) }
                }
                if (spec.provider in setOf(StateTriggers.WIFI_CONNECTION, StateTriggers.BLUETOOTH_CONNECTION)) {
                    val name = if (spec.provider == StateTriggers.WIFI_CONNECTION) "测试 Wi-Fi" else "测试耳机"
                    val inputs = fields(root()); check(inputs.size == 2) { "Expected two object filters" }
                    listOf(name, "AA:BB:CC:DD:EE:FF").forEachIndexed { index, value ->
                        check(inputs[index].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }))
                        SystemClock.sleep(180)
                    }
                    ui { check(StateTriggers.summary(spec).contains(name)); CapabilityRules.validateTrigger(spec) }
                }
                if (spec.provider == StateTriggers.MOBILE_DATA) {
                    click("监听 SIM 卡"); click("指定卡槽"); click("SIM 卡槽"); click("SIM 2")
                    ui { check(StateTriggers.text(spec, "sim") == "SLOT"); check(StateTriggers.text(spec, "slot") == "1") }
                }
                ui { check(Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(TriggerSpec.serializer(), spec)) == spec) }
                capture(definition.trigger!!.provider.replace('.', '-')); passed++
            }
            File(directory, "result.txt").writeText("HUKORI_STATE_TRIGGER_UI passed=$passed failed=0\n")
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_STATE_TRIGGER_UI passed=$passed failed=0"); putString("directory", directory.absolutePath) })
        } catch (e: Throwable) {
            capture("failure"); File(directory, "failure.txt").writeText(android.util.Log.getStackTraceString(e))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_STATE_TRIGGER_UI passed=$passed failed=1\n${android.util.Log.getStackTraceString(e)}"); putString("directory", directory.absolutePath) })
        } finally { activity?.let { ui { it.finish() } } }
    }
}
