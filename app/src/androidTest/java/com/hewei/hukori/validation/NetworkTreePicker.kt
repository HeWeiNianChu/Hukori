package com.hewei.hukori.validation

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Drives actual DocumentsUI buttons for one freshly owned subtree; never substitutes a grant. */
internal object NetworkTreePicker {
    @JvmStatic fun choose(runner: Instrumentation, activity: Activity, initial: Uri, evidence: JSONObject): Uri {
        check(NetworkReleaseChecks.ownedPackage(activity.packageName))
        val documentId = DocumentsContract.getDocumentId(initial)
        val directory = documentId.removePrefix("primary:Documents/")
        check(initial.authority == "com.android.externalstorage.documents" &&
            documentId == "primary:Documents/$directory" &&
            directory.matches(Regex("hukori-network-provider-[a-f0-9-]{36}")))
        UUID.fromString(directory.removePrefix("hukori-network-provider-"))
        val picker = activity.packageManager.resolveActivity(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 0)
            ?.activityInfo ?: error("No DocumentsUI activity")
        check(picker.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
        val pickerPackage = picker.packageName
        val appLabel = activity.applicationInfo.loadLabel(activity.packageManager).toString()
        val automation = checkNotNull(runner.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES))
        val originalInfo = checkNotNull(automation.serviceInfo)
        val requestedInfo = checkNotNull(automation.serviceInfo)
        requestedInfo.flags = requestedInfo.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        val signal = java.lang.Object()
        var revision = 0L
        var stopped = false
        val result = CompletableFuture<Uri>()
        var launcher: ActivityResultLauncher<Uri?>? = null
        val trace = JSONArray()
        evidence.put("pickerAutomation", JSONObject().put("package", pickerPackage)
            .put("documentId", documentId).put("events", trace).put("preserveAccessibilityServices", true))
        fun notifyChange() = synchronized(signal) { if (!stopped) { revision++; signal.notifyAll() } }
        result.whenComplete { _, _ -> notifyChange() }
        var selected = false
        var confirmed = false
        val deadline = SystemClock.uptimeMillis() + 60_000
        try {
            automation.serviceInfo = requestedInfo
        automation.setOnAccessibilityEventListener { event ->
            if (event.packageName?.toString() == pickerPackage || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                notifyChange()
            }
        }
            runner.runOnMainSync {
                try {
                    launcher = (activity as ComponentActivity).activityResultRegistry.register(
                        "hukori-network-provider-${UUID.randomUUID()}", ActivityResultContracts.OpenDocumentTree()
                    ) { uri ->
                        if (uri == null) result.completeExceptionally(IllegalStateException("Owned picker cancelled"))
                        else result.complete(uri)
                    }
                    launcher!!.launch(initial)
                } catch (error: Throwable) { result.completeExceptionally(error) }
            }
            while (!result.isDone) {
                val observed = synchronized(signal) { revision }
                val root = automation.rootInActiveWindow
                if (root != null) {
                    try {
                        if (root.packageName?.toString() == pickerPackage) {
                            val nodes = ArrayList<AccessibilityNodeInfo>()
                            val pending = ArrayDeque<AccessibilityNodeInfo>()
                            pending.add(root)
                            try {
                                while (pending.isNotEmpty()) {
                                    val node = pending.removeFirst(); nodes.add(node)
                                    check(nodes.size <= 256) { "DocumentsUI node budget exceeded" }
                                    check(nodes.size + pending.size + node.childCount <= 256) { "DocumentsUI child budget exceeded" }
                                    repeat(node.childCount) { node.getChild(it)?.let(pending::addLast) }
                                }
                                val visible = nodes.filter { it.isVisibleToUser }
                                val texts = visible.mapNotNull { it.text?.toString() }
                                val buttons = visible.filter { it.viewIdResourceName == "android:id/button1" && it.isEnabled && it.isClickable }
                                if (trace.length() < 16) trace.put(JSONObject().put("elapsed", SystemClock.uptimeMillis())
                                    .put("selected", selected).put("confirmed", confirmed).put("texts", JSONArray(texts)))
                                if (!selected && texts.any { it == directory } && buttons.size == 1) {
                                    selected = true // One attempt only; an unknown click result is not retried.
                                    check(buttons.single().performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Directory select rejected" }
                                } else if (selected && !confirmed && texts.any { it.contains(directory) && it.contains(appLabel) } && buttons.size == 1) {
                                    confirmed = true
                                    check(buttons.single().performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Directory confirmation rejected" }
                                }
                            } finally {
                                pending.forEach { if (it !== root) it.recycle() }
                                nodes.forEach { if (it !== root) it.recycle() }
                            }
                        }
                    } finally { root.recycle() }
                }
                synchronized(signal) {
                    val remaining = deadline - SystemClock.uptimeMillis()
                    check(remaining > 0 || result.isDone) { "DocumentsUI deadline; selected=$selected confirmed=$confirmed" }
                    if (!result.isDone && revision == observed) signal.wait(remaining)
                }
            }
            val uri = result.get()
            check(selected && confirmed) { "Missing actual DocumentsUI confirmation" }
            check(uri.authority == initial.authority && DocumentsContract.getTreeDocumentId(uri) == documentId)
            return uri
        } finally {
            synchronized(signal) { stopped = true }
            try { automation.setOnAccessibilityEventListener(null) }
            finally {
                try { runner.runOnMainSync { launcher?.unregister(); launcher = null } }
                finally { automation.serviceInfo = originalInfo }
            }
        }
    }
}
