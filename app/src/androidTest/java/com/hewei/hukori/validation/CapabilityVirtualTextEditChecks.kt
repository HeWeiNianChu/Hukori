package com.hewei.hukori.validation

import android.app.Application
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Choreographer
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.semantics
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.InputNodeReference
import com.hewei.hukori.model.Wire
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real Compose editor, real IMM connection and production endpoint; no fake InputConnection. */
internal object CapabilityVirtualTextEditChecks {
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    fun run(runner: Instrumentation, directory: File): JSONObject {
        check(runner.targetContext.packageName == CapabilityBatchOwnedChecks.PACKAGE)
        // Keep the same non-suppressing connection as the chooser checks. Changing
        // these flags disconnects/reconnects UiAutomation in Instrumentation.
        val automation = requireNotNull(runner.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES))
        val originalServiceFlags = requireNotNull(automation.serviceInfo).flags
        val windowChecks = JSONArray()
        val captures = JSONArray()
        val activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val checks = JSONArray()
        val skipped = JSONArray()
        val marker = "Hukori-virtual-${UUID.randomUUID()}"
        val first = TextFieldState("中文 😀 $marker")
        var transformFirst by mutableStateOf(false)
        var focusedAccessibilityLength = -1
        var interceptedUndoKeys = 0
        val second = TextFieldState("second-$marker")
        val secure = TextFieldState("secret-$marker")
        val secureFocus = FocusRequester()
        val firstFocus = FocusRequester()
        val secondFocus = FocusRequester()
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val ownedClipboard = mutableSetOf<String>()
        var clipboardPreflight = JSONObject().put("evaluated", false)
        var windowPreflight = JSONObject().put("evaluated", false)
        var clipboardStartedEmpty = false
        var adapter: AutoCloseable? = null
        var compose: ComposeView? = null
        var failure: Throwable? = null
        var cleanupFailed = false
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (t: Throwable) { error = t } }
            error?.let { throw it }
        }
        fun frames() {
            val done = CountDownLatch(1)
            ui {
                var left = 12
                val callback = object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        if (--left == 0) done.countDown() else Choreographer.getInstance().postFrameCallback(this)
                    }
                }
                Choreographer.getInstance().postFrameCallback(callback)
            }
            check(done.await(5, TimeUnit.SECONDS))
            runner.waitForIdleSync()
        }
        fun captureOwnedEditor(name: String) {
            val crop = Rect()
            var imeBottom = 0
            ui {
                val view = requireNotNull(compose)
                check(activity.hasWindowFocus() && view.hasWindowFocus() && view.isShown)
                val location = IntArray(2)
                view.getLocationOnScreen(location)
                crop.set(location[0], location[1], location[0] + view.width, location[1] + view.height)
                val visible = Rect().also(view::getWindowVisibleDisplayFrame)
                check(crop.intersect(visible)) { "Owned editor has no visible screenshot area" }
                val decor = activity.window.decorView
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(decor))
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                imeBottom = ime.bottom
                check(!insets.isVisible(WindowInsetsCompat.Type.ime()) || imeBottom > 0) {
                    "Floating or unmeasured IME: do not persist a screen capture"
                }
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
                decor.getLocationOnScreen(location)
                check(crop.intersect(Rect(location[0] + safe.left, location[1] + safe.top,
                    location[0] + decor.width - safe.right, location[1] + decor.height - safe.bottom))) {
                    "Owned editor is fully covered by system UI"
                }
            }
            val bitmap = requireNotNull(automation.takeScreenshot())
            try {
                ui { check(activity.hasWindowFocus() && requireNotNull(compose).hasWindowFocus()) }
                check(crop.intersect(0, 0, bitmap.width, bitmap.height))
                val owned = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
                try {
                    File(directory, name).outputStream().use { check(owned.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { if (owned !== bitmap) owned.recycle() }
                captures.put(JSONObject().put("file", name).put("left", crop.left).put("top", crop.top)
                    .put("width", crop.width()).put("height", crop.height()).put("imeBottom", imeBottom)
                    .put("screenWidth", bitmap.width).put("screenHeight", bitmap.height))
            } finally { bitmap.recycle() }
        }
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

        fun clipboardOwnedOrEmpty(): Boolean {
            if (!clipboardReadable()) return false
            val current = clipboard.primaryClip
            return current == null && !clipboard.hasPrimaryClip() || current?.let {
                it.itemCount == 1 && it.getItemAt(0).uri == null && it.getItemAt(0).intent == null &&
                    it.getItemAt(0).text?.toString() in ownedClipboard
            } == true
        }
        try {
            windowPreflight = CapabilityOwnedWindowChecks.requireUnlocked(runner, activity)
                .put("evaluated", true)
            automation.serviceInfo = requireNotNull(automation.serviceInfo).apply {
                flags = originalServiceFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            check(org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/view/", "Lcom/android/internal/view/")) { "Owned hidden API setup failed" }
            ui {
                compose = ComposeView(activity).also { view ->
                    view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                    view.setContent {
                        Column(Modifier.fillMaxSize().background(Color.White).padding(24.dp).onPreviewKeyEvent { event ->
                            if (event.key == Key.Z || event.key == Key.Y) {
                                interceptedUndoKeys++
                                true
                            } else false
                        }) {
                            BasicTextField(first, Modifier.fillMaxWidth().height(120.dp).focusRequester(firstFocus)
                                    .semantics { contentDataType = ContentDataType.None },
                                outputTransformation = if (transformFirst) OutputTransformation {
                                    if (length >= 2) replace(1, 1, " - ")
                                } else null,
                                textStyle = TextStyle(color = Color.Black, fontSize = 20.sp))
                            BasicTextField(second, Modifier.fillMaxWidth().height(120.dp).focusRequester(secondFocus)
                                    .semantics { contentDataType = ContentDataType.None },
                                textStyle = TextStyle(color = Color.Black, fontSize = 20.sp))
                            BasicSecureTextField(secure, Modifier.fillMaxWidth().height(120.dp).focusRequester(secureFocus)
                                    .semantics { contentDataType = ContentDataType.None },
                                textStyle = TextStyle(color = Color.Black, fontSize = 20.sp))
                            LaunchedEffect(Unit) { firstFocus.requestFocus() }
                        }
                    }
                    activity.setContentView(view)
                }
            }
            frames()
            val nodeId = AccessibilityNodeInfo::class.java.getDeclaredMethod("getSourceNodeId").apply { isAccessible = true }
            fun reference(label: String): InputNodeReference {
                var windowId = -1
                var displayId = -1
                var foreground = false
                ui {
                    val view = requireNotNull(compose)
                    foreground = activity.hasWindowFocus() && view.hasWindowFocus() &&
                        view.isAttachedToWindow && view.isShown
                    displayId = view.display.displayId
                    val info = view.createAccessibilityNodeInfo()
                    try { windowId = info.windowId } finally { @Suppress("DEPRECATION") info.recycle() }
                }
                val observation = JSONObject().put("stage", label).put("expectedWindowId", windowId)
                    .put("displayId", displayId).put("ownedWindowFocused", foreground)
                windowChecks.put(observation)
                automation.rootInActiveWindow?.let { active ->
                    try { observation.put("activeWindowId", active.windowId)
                        .put("activeRootPackage", active.packageName?.toString()) }
                    finally { @Suppress("DEPRECATION") active.recycle() }
                }
                val windows = automation.windows
                val observedWindows = JSONArray()
                observation.put("windows", observedWindows)
                val root: AccessibilityNodeInfo
                try {
                    check(windows.size <= 32) { "Window metadata exceeded the fixture budget" }
                    windows.forEach { window ->
                        observedWindows.put(JSONObject().put("id", window.id).put("type", window.type)
                            .put("active", window.isActive).put("focused", window.isFocused))
                    }
                    check(foreground && windowId >= 0) { "Owned editor lost foreground input focus: $observation" }
                    val window = windows.singleOrNull { it.id == windowId &&
                        it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
                    check(window != null) { "Owned input window is not uniquely focused: $observation" }
                    root = requireNotNull(window.root) { "Owned input window has no root: $observation" }
                } finally {
                    windows.forEach { @Suppress("DEPRECATION") it.recycle() }
                }
                try {
                    observation.put("rootPackage", root.packageName?.toString())
                    check(root.windowId == windowId && root.packageName?.toString() == activity.packageName) {
                        "Owned input window identity changed: $observation"
                    }
                    // Walk only this owned window once; retain the unique editable focus guard.
                    var count = 0
                    val matches = ArrayList<InputNodeReference>()
                    fun visit(node: AccessibilityNodeInfo) {
                        check(++count <= 256) { "Owned editor tree exceeded its budget" }
                        if (node.isEditable && node.isFocused && node.packageName?.toString() == activity.packageName) {
                            focusedAccessibilityLength = node.text?.length ?: -1
                            matches += InputNodeReference(Process.myUid()/100000, displayId, node.windowId, 1,
                                (nodeId.invoke(node) as Long).toString(), activity.packageName)
                        }
                        for (index in 0 until node.childCount) {
                            val child = node.getChild(index) ?: continue
                            try { visit(child) } finally { @Suppress("DEPRECATION") child.recycle() }
                        }
                    }
                    visit(root)
                    ui { check(activity.hasWindowFocus() && requireNotNull(compose).hasWindowFocus()) }
                    observation.put("focusedEditableMatches", matches.size)
                    return matches.single()
                } finally { @Suppress("DEPRECATION") root.recycle() }
            }
            val firstRef = reference("first-editor")
            val holderType = Class.forName("com.hewei.hukori.hook.HukoriServedConnection")
            val holder = holderType.getDeclaredConstructor(Any::class.java, Class::class.java, Class::class.java)
                .apply { isAccessible = true }.newInstance(activity.getSystemService(InputMethodManager::class.java),
                    View::class.java, InputConnection::class.java)
            val current = holderType.getDeclaredMethod("current").apply { isAccessible = true }
            var servedView: View? = null
            var actual: InputConnection? = null
            ui {
                val pair = current.invoke(holder) as Pair<*, *>
                servedView = pair.first as View
                actual = pair.second as InputConnection
                check(servedView !is TextView)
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
                val borrowed = requireNotNull(target.invoke(value, firstRef, false, null) as? Pair<*, *>)
                check(borrowed.first === servedView && borrowed.second === actual && actual != null) {
                    "Production endpoint rejected the real virtual editor or served connection"
                }
            }
            checks.put(JSONObject().put("id", "virtual-node-real-served-identity")
                .put("host", servedView!!.javaClass.name).put("connection", actual!!.javaClass.name))
            fun request(ref: InputNodeReference, command: String, fields: Map<String, JsonElement>) {
                val payload = JsonObject(mapOf("target" to Wire.json.encodeToJsonElement(ref), "command" to JsonPrimitive(command)) + fields)
                val response = Wire.json.parseToJsonElement(execute.invoke(value, payload.toString()) as String).jsonObject
                check(response["accepted"]?.jsonPrimitive?.boolean == true)
                frames()
            }
            fun edit(action: String) {
                if (action in setOf("COPY", "CUT", "PASTE", "SELECT_ALL_PASTE")) ui {
                    check(clipboardStartedEmpty && clipboardOwnedOrEmpty()) { "Owned clipboard access changed; stop without overwriting user data" }
                }
                request(firstRef, "edit", mapOf("editAction" to JsonPrimitive(action)))
            }
            val selectionProbe = "Alpha bravo charlie"
            ui { first.edit { replace(0, length, selectionProbe); selection = TextRange(8) } }
            frames()
            edit("START_SELECTION")
            ui { check(first.text.toString() == selectionProbe && first.selection == TextRange(6, 11)) }
            captureOwnedEditor("virtual-selection-start.png")
            edit("START_SELECTION")
            ui { check(first.selection == TextRange(6, 11)) }
            edit("STOP_SELECTION")
            ui { check(first.selection == TextRange(11)) }
            captureOwnedEditor("virtual-selection-stop.png")
            checks.put("virtual-start-selection-word-and-idempotent-request")
            edit("SELECT_ALL")
            ui { check(first.selection == TextRange(0, first.text.length)) }
            edit("STOP_SELECTION")
            ui { check(first.selection.collapsed && first.selection.end == first.text.length) }
            checks.put("virtual-select-all-and-stop-selection")
            val longText = "a".repeat(100_005)
            ui { first.edit { replace(0, length, longText); selection = TextRange(0) } }
            frames()
            check(reference("long-editor").nodeId == firstRef.nodeId)
            check(focusedAccessibilityLength in 1 until longText.length) {
                "The long-editor fixture did not expose truncated accessibility text"
            }
            val truncatedLength = focusedAccessibilityLength
            edit("SELECT_ALL")
            ui { check(first.selection == TextRange(0, longText.length)) }
            edit("STOP_SELECTION")
            ui { check(first.selection.collapsed && first.selection.end == longText.length) }
            request(firstRef, "text", mapOf("text" to JsonPrimitive("short-$marker"), "operation" to JsonPrimitive("REPLACE")))
            ui { check(first.text.toString() == "short-$marker") }
            checks.put(JSONObject().put("id", "virtual-full-selection-beyond-accessibility-text")
                .put("editorLength", longText.length).put("accessibilityLength", truncatedLength))
            ui { transformFirst = true; first.edit { replace(0, length, "abcdef"); selection = TextRange(1, 5) } }
            frames()
            check(reference("transformed-editor").nodeId == firstRef.nodeId)
            check(focusedAccessibilityLength == 9)
            edit("START_SELECTION")
            ui { check(first.selection == TextRange(1, 5)) }
            edit("STOP_SELECTION")
            ui { check(first.selection == TextRange(5)) }
            edit("SELECT_ALL")
            ui { check(first.selection == TextRange(0, 6)) }
            edit("STOP_SELECTION")
            ui { check(first.selection == TextRange(6)) }
            checks.put("virtual-transformed-selection-offsets")
            ui { transformFirst = false }
            frames()
            for (operation in listOf("REPLACE", "APPEND", "INSERT")) {
                val text = "$operation-$marker"
                var before = ""
                ui { before = first.text.toString() }
                request(firstRef, "text", mapOf("text" to JsonPrimitive(text), "operation" to JsonPrimitive(operation)))
                ui { check(first.text.toString() == if (operation == "REPLACE") text else before + text) }
                checks.put("virtual-text-$operation")
            }
            val historyBefore = "history-$marker"
            val historyAfter = "$historyBefore/typed"
            ui {
                first.edit { replace(0, length, historyBefore); selection = TextRange(length) }
                first.undoState.clearHistory()
            }
            frames()
            val emptyUndo = runCatching { edit("UNDO") }.exceptionOrNull()
            check(emptyUndo != null && generateSequence(emptyUndo) { it.cause }
                .any { it.message == "目标当前没有可撤销的编辑" })
            ui { check(first.text.toString() == historyBefore && interceptedUndoKeys == 0) }
            checks.put("virtual-empty-undo-rejected-without-replay")
            request(firstRef, "text", mapOf("text" to JsonPrimitive("/typed"), "operation" to JsonPrimitive("APPEND")))
            ui { check(first.text.toString() == historyAfter && first.undoState.canUndo) }
            edit("UNDO")
            ui { check(first.text.toString() == historyBefore && first.undoState.canRedo) }
            edit("REDO")
            ui { check(first.text.toString() == historyAfter && interceptedUndoKeys == 0) }
            checks.put("virtual-undo-redo-own-history-without-key-dispatch")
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
                var copied = ""
                ui { copied = first.text.toString(); ownedClipboard += copied }
                edit("SELECT_ALL")
                edit("COPY")
                ui { check(clipboardOwnedOrEmpty() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == copied) }
                // Compose's own COPY collapses selection. Re-select before a separate CUT.
                edit("SELECT_ALL")
                edit("CUT")
                ui { check(first.text.isEmpty() && clipboardOwnedOrEmpty()) }
                edit("PASTE")
                ui { check(first.text.toString() == copied) }
                val replacement = "replacement-$marker"
                ui {
                    check(clipboardOwnedOrEmpty()); ownedClipboard += replacement
                    clipboard.setPrimaryClip(ClipData.newPlainText("Hukori owned virtual fixture", replacement))
                }
                ui { first.edit { replace(0, length, longText); selection = TextRange(0) } }
                frames()
                edit("SELECT_ALL_PASTE")
                ui { check(first.text.toString() == replacement) }
                checks.put("virtual-copy-cut-paste-select-all-paste")
                checks.put("virtual-long-select-all-paste")
            } else skipped.put("Clipboard was not proven readable and empty; user contents preserved")
            val oldFirst = first.text.toString()
            val oldSecond = second.text.toString()
            ui { secondFocus.requestFocus() }
            frames()
            val secondRef = reference("second-editor")
            check(secondRef.nodeId != firstRef.nodeId)
            check(runCatching { request(firstRef, "text", mapOf("text" to JsonPrimitive("must-not-arrive"))) }.isFailure)
            ui { check(first.text.toString() == oldFirst && second.text.toString() == oldSecond) }
            request(secondRef, "text", mapOf("text" to JsonPrimitive("accepted-$marker"), "operation" to JsonPrimitive("REPLACE")))
            ui { check(second.text.toString() == "accepted-$marker" && first.text.toString() == oldFirst) }
            check(runCatching { request(firstRef, "edit", mapOf("editAction" to JsonPrimitive("UNDO"))) }.isFailure)
            ui { check(second.text.toString() == "accepted-$marker" && first.text.toString() == oldFirst) }
            request(secondRef, "edit", mapOf("editAction" to JsonPrimitive("UNDO")))
            ui { check(second.text.toString() == oldSecond && first.text.toString() == oldFirst && interceptedUndoKeys == 0) }
            checks.put("same-host-two-editors-stale-reference-rejected")
            checks.put("same-host-two-editors-undo-history-isolated")
            // Selection is independent of clipboard availability; keep its coverage even
            // when the user's clipboard prevents the extraction/paste cases below.
            ui { secureFocus.requestFocus() }
            frames()
            val secureRef = reference("secure-editor")
            var password = ""
            ui { password = secure.text.toString() }
            request(secureRef, "edit", mapOf("editAction" to JsonPrimitive("START_SELECTION")))
            ui { check(!secure.selection.collapsed && secure.text.toString() == password) }
            request(secureRef, "edit", mapOf("editAction" to JsonPrimitive("STOP_SELECTION")))
            ui { check(secure.selection.collapsed && secure.text.toString() == password) }
            checks.put("virtual-password-start-stop-selection-no-extraction")
            if (clipboardStartedEmpty) {
                ui { check(clipboardOwnedOrEmpty()) }
                for (action in listOf("COPY", "CUT")) {
                    val rejected = runCatching { request(secureRef, "edit", mapOf("editAction" to JsonPrimitive(action))) }.exceptionOrNull()
                    check(rejected != null && generateSequence(rejected) { it.cause }
                        .any { it.message == "密码输入框不支持复制或剪切" }) { "Password extraction did not hit the production guard" }
                    ui { check(secure.text.toString() == password && clipboardOwnedOrEmpty()) }
                }
                request(secureRef, "edit", mapOf("editAction" to JsonPrimitive("SELECT_ALL_PASTE")))
                ui { check(secure.text.toString() == "replacement-$marker") }
                checks.put("virtual-password-extraction-rejected-paste-allowed")
            }
            ui { holderType.getDeclaredMethod("clear").apply { isAccessible = true }.invoke(holder) }
        } catch (error: Throwable) { failure = error }
        finally {
            fun cleanup(block: () -> Unit) { try { block() } catch (error: Throwable) {
                cleanupFailed = true
                failure?.let { if (it !== error) it.addSuppressed(error) } ?: run { failure = error }
            } }
            cleanup {
                adapter?.let {
                    it.close()
                    check(it.javaClass.getDeclaredMethod("awaitClosed", Long::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(it, 5000L) == true) { "Virtual input endpoint did not retire" }
                }
            }
            cleanup { ui {
                if (clipboardStartedEmpty && clipboardReadable()) {
                    val clip = clipboard.primaryClip
                    if (clip?.itemCount == 1 && clip.getItemAt(0).uri == null && clip.getItemAt(0).intent == null &&
                        clip.getItemAt(0).text?.toString() in ownedClipboard) clipboard.clearPrimaryClip()
                }
            } }
            cleanup { ui { compose?.disposeComposition(); activity.finish() }; runner.waitForIdleSync() }
            cleanup {
                automation.serviceInfo = requireNotNull(automation.serviceInfo).apply { flags = originalServiceFlags }
            }
        }
        val result = JSONObject().put("passed", failure == null && skipped.length() == 0)
            .put("checks", checks).put("skipped", skipped).put("windowChecks", windowChecks).put("captures", captures)
            .put("autofillPolicy", "Synthetic fields use ContentDataType.None before first focus")
            .put("windowPreflight", windowPreflight)
            .put("clipboardPreflight", clipboardPreflight)
            .put("cleanupComplete", !cleanupFailed)
            .put("scope", "Owned Compose 1.12.1 state editor and real application endpoint; no system routing, WebView, other Compose contracts or comparative performance; toolbar rendering is separate from accepted selection state")
        failure?.let { result.put("failure", it.stackTraceToString()) }
        File(directory, "virtual-text-edit.json").writeText(result.toString(2))
        if (cleanupFailed) throw requireNotNull(failure)
        return result
    }
}
