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
object DeviceTriggerUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.device.editorcheck")
        val directory = File(runner.targetContext.getExternalFilesDir(null), "device-triggers-${System.currentTimeMillis()}").apply { mkdirs() }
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
            ui { activity!!.setContent { HukoriAppTheme { key(spec.provider) { PageList(spec.title(), {}) {
                item { Card { TriggerFields(spec) { spec = it } } }
            } } } } }
            for (definition in DeviceTriggers.definitions + StateTriggers.definitions.filter { it.trigger?.provider == StateTriggers.MOBILE_DATA }) {
                ui { spec = requireNotNull(definition.trigger) }
                await(definition.name)
                when (spec.provider) {
                    in DeviceTriggers.measurements -> {
                        click("变化方式"); click("下降至阈值或以下")
                        val value = if (spec.provider == DeviceTriggers.BATTERY_LEVEL) "20" else "-5.5"
                        val deadline = SystemClock.elapsedRealtime() + 8000
                        var inputs = fields(root())
                        while (inputs.size != 1 && SystemClock.elapsedRealtime() < deadline) {
                            SystemClock.sleep(80); inputs = fields(root())
                        }
                        val input = inputs.single()
                        check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }))
                        SystemClock.sleep(180)
                        ui { check(DeviceTriggers.threshold(spec) == if (spec.provider == DeviceTriggers.BATTERY_LEVEL) 20 else -55) }
                    }
                    DeviceTriggers.USB -> {
                        click("连接类型"); click("OTG 外设"); click("触发状态"); click("断开时")
                        ui { check(DeviceTriggers.text(spec, "kind") == "HOST"); check(DeviceTriggers.text(spec, "state") == "OFF") }
                    }
                    DeviceTriggers.CLIPBOARD -> {
                        click("触发方式"); click("每次成功写入")
                        ui { check(DeviceTriggers.text(spec, "mode") == "WRITE") }
                    }
                    DeviceTriggers.POWER, DeviceTriggers.IME -> {
                        click("触发状态"); click(DeviceTriggers.states(spec.provider).getValue("OFF"))
                        ui { check(DeviceTriggers.text(spec, "state") == "OFF") }
                    }
                    StateTriggers.MOBILE_DATA -> {
                        click("监听 SIM 卡"); click("指定卡槽"); click("SIM 卡槽"); click("SIM 2")
                        ui { check(StateTriggers.text(spec, "slot") == "1") }
                    }
                }
                ui {
                    CapabilityRules.validateTrigger(spec)
                    check(Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(TriggerSpec.serializer(), spec)) == spec)
                    com.hewei.hukori.ui.icons.IconRegistry.resolve(definition.icon)
                }
                capture(definition.trigger!!.provider.replace('.', '-')); passed++
            }
            File(directory, "result.txt").writeText("HUKORI_DEVICE_TRIGGER_UI passed=$passed failed=0\n")
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_DEVICE_TRIGGER_UI passed=$passed failed=0"); putString("directory", directory.absolutePath) })
        } catch (e: Throwable) {
            capture("failure"); File(directory, "failure.txt").writeText(android.util.Log.getStackTraceString(e))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_DEVICE_TRIGGER_UI passed=$passed failed=1\n${android.util.Log.getStackTraceString(e)}"); putString("directory", directory.absolutePath) })
        } finally { activity?.let { ui { it.finish() } } }
    }
}
