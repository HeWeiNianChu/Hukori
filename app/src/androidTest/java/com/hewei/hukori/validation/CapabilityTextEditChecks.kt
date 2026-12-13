package com.hewei.hukori.validation

import android.app.Application
import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Choreographer
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.InputNodeReference
import com.hewei.hukori.model.Wire
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Production application endpoint, owned real TextView/served connection; no framework Hook. */
internal object CapabilityTextEditChecks {
    fun run(runner: Instrumentation, directory: java.io.File): JSONObject {
        check(runner.targetContext.packageName == CapabilityBatchOwnedChecks.PACKAGE)
        val activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val reports = JSONArray()
        val skipped = JSONArray()
        val marker = "Hukori-${UUID.randomUUID()}"
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val ownedClipboardTexts = HashSet<String>()
        var clipboardPreflight = JSONObject().put("evaluated", false)
        var windowPreflight = JSONObject().put("evaluated", false)
        var clipboardStartedEmpty = false
        var adapter: AutoCloseable? = null
        var failure: Throwable? = null
        var cleanupFailed = false
        fun clipboardReadable(recordPreflight: Boolean = false): Boolean {
            val keyguard = activity.getSystemService(android.app.KeyguardManager::class.java)
            val power = activity.getSystemService(android.os.PowerManager::class.java)
            val appOps = activity.getSystemService(android.app.AppOpsManager::class.java)
            val supported = android.os.Build.VERSION.SDK_INT >= 28
            val focused = activity.hasWindowFocus()
            val shown = activity.window.decorView.isShown
            val interactive = power.isInteractive
            val keyguardLocked = keyguard.isKeyguardLocked
            val deviceLocked = keyguard.isDeviceLocked
            val readOp = appOps.checkOpNoThrow("android:read_clipboard", Process.myUid(), activity.packageName)
            // Null/false from an unreadable clipboard is not proof of emptiness.
            val readable = supported && focused && shown && interactive && !keyguardLocked &&
                !deviceLocked && readOp == android.app.AppOpsManager.MODE_ALLOWED
            if (recordPreflight) {
                clipboardPreflight = JSONObject().put("evaluated", true).put("apiSupported", supported)
                    .put("windowFocused", focused).put("windowShown", shown).put("interactive", interactive)
                    .put("keyguardLocked", keyguardLocked).put("deviceLocked", deviceLocked)
                    .put("readAppOp", readOp).put("readable", readable)
            }
            return readable
        }

        fun clipboardStillOwnedOrEmpty(): Boolean {
            if (!clipboardReadable()) return false
            val current = clipboard.primaryClip
            return current == null && !clipboard.hasPrimaryClip() || current?.let {
                it.itemCount == 1 && it.getItemAt(0).uri == null && it.getItemAt(0).intent == null &&
                    it.getItemAt(0).text?.toString() in ownedClipboardTexts
            } == true
        }
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (t: Throwable) { error = t } }
            error?.let { throw it }
        }
        fun frames() {
            val done = CountDownLatch(1)
            ui {
                var remaining = 12
                val callback = object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        if (--remaining == 0) done.countDown() else Choreographer.getInstance().postFrameCallback(this)
                    }
                }
                Choreographer.getInstance().postFrameCallback(callback)
            }
            check(done.await(5, TimeUnit.SECONDS))
            runner.waitForIdleSync()
        }
        try {
            windowPreflight = CapabilityOwnedWindowChecks.requireUnlocked(runner, activity)
                .put("evaluated", true)
            val connected = CountDownLatch(1)
            lateinit var editor: EditText
            var actual: InputConnection? = null
            var selectionChange: (() -> Unit)? = null
            ui {
                editor = object : EditText(activity) {
                    // Synthetic fixture text must not start the user's autofill workflow.
                    override fun getAutofillType() = android.view.View.AUTOFILL_TYPE_NONE
                    override fun onSelectionChanged(start: Int, end: Int) {
                        super.onSelectionChanged(start, end)
                        selectionChange?.invoke()
                    }
                    override fun onCreateInputConnection(info: EditorInfo): InputConnection? =
                        super.onCreateInputConnection(info).also { actual = it; post { connected.countDown() } }
                    override fun onWindowFocusChanged(focused: Boolean) {
                        super.onWindowFocusChanged(focused)
                        if (focused) {
                            requestFocus()
                            context.getSystemService(InputMethodManager::class.java).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                }
                editor.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                editor.setText("Hukori 中文 😀 $marker")
                editor.setSelection(2)
                activity.setContentView(editor)
                editor.requestFocus()
                activity.getSystemService(InputMethodManager::class.java).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            check(connected.await(10, TimeUnit.SECONDS)) { "Owned TextView never obtained a served connection" }
            frames()
            org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/view/", "Landroid/widget/", "Lcom/android/internal/inputmethod/", "Lcom/android/internal/view/")
            lateinit var reference: InputNodeReference
            ui {
                check(editor.hasWindowFocus() && editor.isFocused && actual != null)
                val info = editor.createAccessibilityNodeInfo()
                try {
                    val id = info.javaClass.getDeclaredMethod("getSourceNodeId").apply { isAccessible = true }.invoke(info) as Long
                    reference = InputNodeReference(Process.myUid()/100000, editor.display.displayId, info.windowId, 1,
                        id.toString(), runner.targetContext.packageName)
                } finally { @Suppress("DEPRECATION") info.recycle() }
            }
            val type = Class.forName("com.hewei.hukori.hook.ApplicationInputConnection")
            val caller: () -> Unit = { check(Binder.getCallingUid() == Process.myUid()) }
            val value = type.getDeclaredConstructor(Application::class.java, Handler::class.java,
                kotlin.jvm.functions.Function0::class.java).apply { isAccessible = true }
                .newInstance(runner.targetContext.applicationContext, Handler(Looper.getMainLooper()), caller)
            adapter = value as AutoCloseable
            val execute = type.getDeclaredMethod("execute", String::class.java).apply { isAccessible = true }
            val target = type.getDeclaredMethod("target", InputNodeReference::class.java,
                Boolean::class.javaPrimitiveType, String::class.java).apply { isAccessible = true }
            ui {
                val borrowed = requireNotNull(target.invoke(value, reference, false, null) as? Pair<*, *>)
                check(borrowed.first === editor && borrowed.second === actual && actual != null) {
                    "Production endpoint did not borrow the actual served View and connection"
                }
            }
            fun request(command: String, config: Map<String, JsonElement>) {
                val payload = JsonObject(mapOf("target" to Wire.json.encodeToJsonElement(reference), "command" to JsonPrimitive(command)) + config)
                val result = Wire.json.parseToJsonElement(execute.invoke(value, payload.toString()) as String).jsonObject
                check(result["accepted"]?.jsonPrimitive?.boolean == true)
            }
            fun edit(operation: String, assertResult: () -> Unit) {
                if (operation in setOf("COPY", "CUT", "PASTE", "SELECT_ALL_PASTE")) ui {
                    check(clipboardStartedEmpty && clipboardStillOwnedOrEmpty()) {
                        "Owned clipboard test lost focus/read access or observed unrelated contents"
                    }
                }
                val start = System.nanoTime()
                request("edit", mapOf("editAction" to JsonPrimitive(operation)))
                ui(assertResult)
                reports.put(JSONObject().put("operation", operation).put("endpointToAssertionNanos", System.nanoTime()-start))
            }
            edit("SELECT_ALL") { check(editor.selectionStart == 0 && editor.selectionEnd == editor.length()) }
            ui { editor.setSelection(2) }
            edit("START_SELECTION") { check(editor.hasSelection()) }
            edit("STOP_SELECTION") { check(editor.selectionStart == editor.selectionEnd) }
            // Keep the original insertion assertion, but retain the owned editor's actual
            // content/selection/composition when it fails. No user clipboard is inspected.
            val insertion = JSONObject()
            fun editorState(): JSONObject {
                check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                return JSONObject().put("text", editor.text.toString())
                    .put("selectionStart", editor.selectionStart).put("selectionEnd", editor.selectionEnd)
                    .put("composingStart", android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text))
                    .put("composingEnd", android.view.inputmethod.BaseInputConnection.getComposingSpanEnd(editor.text))
                    .put("inputType", editor.inputType).put("focused", editor.isFocused)
                    .put("windowFocused", editor.hasWindowFocus()).put("connection", actual?.javaClass?.name)
            }
            var base = ""
            ui {
                base = editor.text.toString()
                check(requireNotNull(actual).setComposingRegion(1, 2))
                editor.setSelection(editor.length())
                insertion.put("before", editorState())
            }
            try {
                request("text", mapOf("text" to JsonPrimitive(" added"), "operation" to JsonPrimitive("INSERT"), "cursor" to JsonPrimitive("AFTER")))
                ui {
                    insertion.put("after", editorState()).put("expected", base + " added")
                    check(editor.text.toString() == base + " added") { "Owned insertion differs: $insertion" }
                }
            } finally {
                java.io.File(directory, "text-insertion.json").writeText(insertion.toString(2))
            }
            edit("UNDO") { check(editor.text.toString() == base) }
            edit("REDO") { check(editor.text.toString() == base + " added") }
            // Exercise the same production endpoint with an explicit composing range
            // outside the requested selection. This is owned text and a real connection.
            for (operation in listOf("INSERT", "APPEND", "REPLACE")) {
                val original = "Hukori 中文 😀"
                request("text", mapOf("text" to JsonPrimitive(original), "operation" to JsonPrimitive("REPLACE")))
                ui {
                    check(requireNotNull(actual).setComposingRegion(1, 2))
                    editor.setSelection(7, 9)
                }
                request("text", mapOf("text" to JsonPrimitive("owned"), "operation" to JsonPrimitive(operation)))
                ui {
                    val expected = when (operation) {
                        "INSERT" -> original.replaceRange(7, 9, "owned")
                        "APPEND" -> original + "owned"
                        else -> "owned"
                    }
                    check(editor.text.toString() == expected) { "Composing region overrode $operation: ${editorState()}" }
                    check(android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text) == -1)
                }
                reports.put(JSONObject().put("operation", "TEXT_$operation").put("composingRegionOutsideSelection", true))
            }

            // Never replace existing user clipboard data, including URI grants we cannot
            // safely reconstruct. Exercise clipboard operations only from an empty baseline.
            ui {
                val readable = clipboardReadable(recordPreflight = true)
                val hasClip = if (readable) clipboard.hasPrimaryClip() else null
                val primaryClipNull = if (readable && hasClip == false) clipboard.primaryClip == null else null
                clipboardStartedEmpty = readable && hasClip == false && primaryClipNull == true
                // Only booleans/permission state are persisted; never clipboard text, labels or URIs.
                clipboardPreflight.put("hasPrimaryClip", hasClip ?: JSONObject.NULL)
                    .put("primaryClipNull", primaryClipNull ?: JSONObject.NULL)
                    .put("emptyBaseline", clipboardStartedEmpty)
            }
            if (clipboardStartedEmpty) {
                var selected = ""
                ui { editor.selectAll(); selected = editor.text.toString(); ownedClipboardTexts += selected }
                edit("COPY") { check(clipboard.primaryClip!!.getItemAt(0).text.toString() == selected && editor.text.toString() == selected) }
                ui { editor.selectAll() }
                edit("CUT") { check(editor.text.isEmpty() && clipboard.primaryClip!!.getItemAt(0).text.toString() == selected) }
                edit("PASTE") { check(editor.text.toString() == selected) }
                val replacement = "$marker replacement 中文 😀"
                ownedClipboardTexts += replacement
                ui {
                    check(clipboardStillOwnedOrEmpty()) { "Clipboard is no longer owned by this test" }
                    clipboard.setPrimaryClip(ClipData.newPlainText(marker, replacement)); editor.setSelection(1, 2)
                }
                edit("SELECT_ALL_PASTE") { check(editor.text.toString() == replacement) }
                // Owned transformed input, never a user's password. The real served connection
                // must still accept paste; COPY/CUT must fail before dispatch or clipboard change.
                ui {
                    editor.transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                    editor.setText("owned-hidden-$marker")
                    editor.setSelection(editor.length())
                    val info = editor.createAccessibilityNodeInfo()
                    try { check(info.isPassword && info.isEditable) }
                    finally { @Suppress("DEPRECATION") info.recycle() }
                }
                val passwordBefore = "owned-hidden-$marker"
                edit("PASTE") { check(editor.text.toString() == passwordBefore + replacement) }
                reports.put(JSONObject().put("operation", "PASSWORD_PASTE").put("ownedFixture", true))
                edit("SELECT_ALL_PASTE") { check(editor.text.toString() == replacement) }
                reports.put(JSONObject().put("operation", "PASSWORD_SELECT_ALL_PASTE").put("ownedFixture", true))
                edit("UNDO") { check(editor.text.toString() == passwordBefore + replacement) }
                edit("REDO") { check(editor.text.toString() == replacement) }
                edit("SELECT_ALL") { check(editor.selectionStart == 0 && editor.selectionEnd == editor.length()) }
                for (operation in listOf("COPY", "CUT")) {
                    val failure = runCatching { request("edit", mapOf("editAction" to JsonPrimitive(operation))) }.exceptionOrNull()
                    check(failure != null) { "Password $operation must not reach menu dispatch" }
                    val cause = (failure as? java.lang.reflect.InvocationTargetException)?.targetException ?: failure
                    check(cause.message?.contains("密码输入框不支持复制或剪切") == true) { "Unexpected password refusal: $cause" }
                    ui {
                        check(editor.text.toString() == replacement)
                        check(clipboard.primaryClip!!.getItemAt(0).text.toString() == replacement)
                    }
                    reports.put(JSONObject().put("operation", "PASSWORD_${operation}_REJECTED").put("textAndClipboardPreserved", true))
                }
                edit("STOP_SELECTION") { check(editor.selectionStart == editor.selectionEnd) }
                ui { editor.transformationMethod = null }
            } else listOf("COPY", "CUT", "PASTE", "SELECT_ALL_PASTE", "PASSWORD_PASTE", "PASSWORD_SELECT_ALL_PASTE",
                "PASSWORD_COPY_REJECTED", "PASSWORD_CUT_REJECTED").forEach {
                skipped.put(JSONObject().put("operation", it).put("reason", "Clipboard not proven empty and readable in an unlocked focused Activity; existing contents retained and not recorded"))
            }
            val stale = JsonObject(mapOf("target" to Wire.json.encodeToJsonElement(reference.copy(nodeId="0")),
                "command" to JsonPrimitive("edit"), "editAction" to JsonPrimitive("SELECT_ALL")))
            check(runCatching { execute.invoke(value, stale.toString()) }.isFailure)
            reports.put(JSONObject().put("operation", "stale-target-rejected"))
            // Real TextView callbacks can move focus synchronously inside setSelection.
            // The production REPLACE request must stop before committing into the old editor.
            var beforeFocusDeparture = ""
            var focusDepartedInSelection = false
            ui {
                beforeFocusDeparture = editor.text.toString()
                editor.setSelection(editor.length())
                selectionChange = {
                    selectionChange = null
                    val decor = activity.window.decorView as android.view.ViewGroup
                    val policy = decor.descendantFocusability
                    decor.isFocusableInTouchMode = true
                    try {
                        // PhoneWindow normally delegates focus back to the current descendant.
                        decor.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        focusDepartedInSelection = decor.requestFocus() && !editor.isFocused
                    } finally { decor.descendantFocusability = policy }
                }
            }
            val focusFailure = runCatching {
                request("text", mapOf("text" to JsonPrimitive("must-not-commit-$marker"),
                    "operation" to JsonPrimitive("REPLACE")))
            }.exceptionOrNull()
            ui {
                selectionChange = null
                check(focusDepartedInSelection) { "Owned selection callback did not move focus" }
                check(editor.text.toString() == beforeFocusDeparture) { "Text was committed after selection moved focus" }
                editor.requestFocus()
            }
            check(focusFailure != null && generateSequence(focusFailure) { it.cause }.any {
                it.message == "选区已设置，文字提交前输入目标已改变；未提交文字"
            }) { "Selection reentrancy did not hit the production target guard: $focusFailure" }
            frames()
            reports.put(JSONObject().put("operation", "TEXT_REPLACE_SELECTION_FOCUS_DEPARTURE")
                .put("focusMovedInSelection", true).put("originalTextPreserved", true))
        } catch (error: Throwable) { failure = error }
        finally {
            fun cleanup(block: () -> Unit) { try { block() } catch (error: Throwable) {
                cleanupFailed = true
                val previous = failure
                if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
            } }
            cleanup {
                adapter?.let {
                    it.close()
                    check(it.javaClass.getDeclaredMethod("awaitClosed", Long::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(it, 5000L) == true) { "Input endpoint did not retire" }
                }
            }
            cleanup { ui {
                if (clipboardStartedEmpty && clipboardReadable()) {
                    val current = clipboard.primaryClip
                    if (current?.itemCount == 1 && current.getItemAt(0).uri == null && current.getItemAt(0).intent == null &&
                        current.getItemAt(0).text?.toString() in ownedClipboardTexts) clipboard.clearPrimaryClip()
                }
            } }
            cleanup { ui { activity.finish() } }
        }
        val report = JSONObject().put("checks", reports).put("skipped", skipped)
            .put("passed", failure == null && skipped.length() == 0)
            .put("windowPreflight", windowPreflight)
            .put("clipboardPreflight", clipboardPreflight)
            .put("cleanupComplete", !cleanupFailed)
            .put("status", if (failure != null) "failed" else if (skipped.length() != 0) "partial" else "passed")
            .put("scope", "Owned TextView and production application endpoint; system NodeSelector routing and non-TextView editors not covered")
        failure?.let { report.put("failure", it.stackTraceToString()) }
        java.io.File(directory, "text-edit.json").writeText(report.toString(2))
        // Continue independent checks only after endpoint retirement and owned UI cleanup.
        // An uncertain close/retirement remains a hard stop, with the original failure intact.
        if (cleanupFailed) throw requireNotNull(failure)
        return report
    }
}
