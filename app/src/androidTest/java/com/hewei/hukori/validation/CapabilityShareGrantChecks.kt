package com.hewei.hukori.validation

import android.app.Instrumentation
import android.accessibilityservice.AccessibilityService
import android.app.PendingIntent
import android.content.*
import android.net.Uri
import android.os.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Uses the production chooser and a separate test-APK UID, with task-owned bytes only. */
internal object CapabilityShareGrantChecks {
    private const val MIME = "application/x-hukori-capability-hewei-check"
    private const val LABEL = "Hukori HeWei 附件验收"
    fun run(runner: Instrumentation, directory: File): JSONArray {
        val context = runner.targetContext
        check(context.packageName == CapabilityBatchOwnedChecks.PACKAGE)
        val receiver = ComponentName(context.packageName + ".test", CapabilityShareReceiverActivity::class.java.name)
        check(runner.context.packageName == receiver.packageName)
        // AOSP IntentResolver displays ApplicationInfo.loadLabel for ordinary app targets.
        // Activity labels are not a reliable primary label in the chooser grid.
        check(runner.context.applicationInfo.loadLabel(runner.context.packageManager).toString() == LABEL) {
            "Owned receiver application label does not match the chooser selector"
        }
        val receiverUid = runner.context.applicationInfo.uid
        check(receiverUid != Process.myUid()) { "Grant receiver must run under another UID" }
        val endpoint = Uri.parse("content://${context.packageName}.share-content")
        val resolver = context.contentResolver
        val reports = JSONArray()
        val activity = runner.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun exchange(nonce: String, launch: () -> Unit): JSONObject {
            val result = CompletableFuture<JSONObject>()
            val listener = object : BroadcastReceiver() {
                override fun onReceive(source: Context, intent: Intent) {
                    if (intent.getStringExtra("nonce") == nonce) {
                        try { result.complete(JSONObject(requireNotNull(intent.getStringExtra("report")))) }
                        catch (error: Throwable) { result.completeExceptionally(error) }
                    }
                }
            }
            // This reply comes from the separately installed test APK's UID.
            androidx.core.content.ContextCompat.registerReceiver(context, listener,
                IntentFilter(CapabilityShareReceiverActivity.RESULT), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
            try {
                launch()
                return result.get(10, TimeUnit.SECONDS).also {
                    check(!it.has("failure")) { it.toString() }
                    check(it.getInt("uid") == receiverUid && it.getInt("pid") != Process.myPid())
                }
            } finally { context.unregisterReceiver(listener) }
        }
        fun probe(uris: List<Uri>): JSONObject {
            val nonce = UUID.randomUUID().toString()
            return exchange(nonce) {
                context.startActivity(Intent("com.hewei.hukori.validation.PROBE_SHARE").setComponent(receiver)
                    .putStringArrayListExtra("probeUris", ArrayList(uris.map(Uri::toString))).putExtra("probeNonce", nonce).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.also { report ->
                val items = report.getJSONArray("items")
                check(items.length() == uris.size)
                uris.forEachIndexed { index, uri ->
                    val item = items.getJSONObject(index)
                    check(item.getString("uri") == uri.toString() && !item.getBoolean("readGrant") &&
                        !item.getBoolean("writeGrant") && !item.getBoolean("readSucceeded")) { report.toString() }
                }
            }
        }
        fun selectReceiver(pending: PendingIntent, cancel: Boolean = false) {
            val automation = runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            fun isChooser(root: AccessibilityNodeInfo) =
                root.packageName?.toString() in setOf("android", "com.android.intentresolver")
            fun chooserEvent(event: AccessibilityEvent) = event.eventType in setOf(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED)
            val navigation = JSONArray()
            fun advance(label: String, action: () -> Unit) {
                val event = automation.executeAndWaitForEvent(action, { changed ->
                    chooserEvent(changed) && (label == "launch" ||
                        changed.packageName?.toString() in setOf("android", "com.android.intentresolver")) &&
                        automation.rootInActiveWindow?.let { root ->
                        try {
                            if (!isChooser(root)) false else {
                                val list = root.findAccessibilityNodeInfosByViewId("android:id/resolver_list")
                                try { list.any { it.isVisibleToUser && it.childCount > 0 } }
                                finally { list.forEach { it.recycle() } }
                            }
                        } finally { root.recycle() }
                    } == true
                }, 10000)
                event.recycle()
                automation.waitForIdle(200, 5000)
                navigation.put(label)
                File(directory, "share-chooser-navigation.json").writeText(navigation.toString(2))
            }
            advance("launch") { pending.send() }
            if (cancel) {
                val event = automation.executeAndWaitForEvent({
                    val root = requireNotNull(automation.rootInActiveWindow)
                    try { check(isChooser(root)) { "Owned chooser lost foreground before cancellation" } }
                    finally { root.recycle() }
                    check(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
                        "Chooser refused the owned cancellation action"
                    }
                }, { changed ->
                    chooserEvent(changed) && automation.rootInActiveWindow?.let { root ->
                        try { root.packageName?.toString() in setOf(context.packageName, receiver.packageName) }
                        finally { root.recycle() }
                    } == true
                }, 10000)
                event.recycle()
                navigation.put("cancel-owned-chooser")
                File(directory, "share-chooser-cancel-navigation.json").writeText(navigation.toString(2))
                return
            }
            // AOSP's collapsed drawer initially hides the alphabetic app list. Every
            // step below is a bounded real navigation action followed by its UI event;
            // no timed state-query retry, package launch shortcut or arbitrary target click.
            for (step in 0..24) {
                val root = requireNotNull(automation.rootInActiveWindow) { "No chooser accessibility root" }
                val acquired = ArrayList<AccessibilityNodeInfo>()
                try {
                    check(isChooser(root)) { "Owned chooser lost foreground" }
                    val found = root.findAccessibilityNodeInfosByText(LABEL).also(acquired::addAll)
                        .filter { it.text?.toString() == LABEL }
                    check(found.size <= 1) { "Owned receiver label is ambiguous" }
                    if (found.singleOrNull()?.isVisibleToUser == true) {
                        var item = found.single()
                        var depth = 0
                        while (!item.isClickable && depth++ < 12) {
                            item = requireNotNull(item.parent) { "Receiver has no clickable chooser entry" }.also(acquired::add)
                        }
                        check(item.isClickable && item.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            "Owned receiver selection failed"
                        }
                        return
                    }
                    check(step < 24) { "Owned chooser receiver not reached within 24 navigation actions" }
                    val drawer = root.findAccessibilityNodeInfosByViewId("android:id/contentPanel").also(acquired::addAll)
                        .singleOrNull { node -> node.isVisibleToUser && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_EXPAND } }
                    val target = found.singleOrNull()?.takeIf { node ->
                        node.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id }
                    }
                    val scroll = listOf("android:id/resolver_list", "com.android.intentresolver:id/chooser_scrollable_container")
                        .flatMap { root.findAccessibilityNodeInfosByViewId(it).also(acquired::addAll) }
                        .firstOrNull { node -> node.isVisibleToUser && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } }
                    val (node, action, label) = when {
                        drawer != null -> Triple(drawer, AccessibilityNodeInfo.ACTION_EXPAND, "expand")
                        target != null -> Triple(target, AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id, "show-owned-receiver")
                        scroll != null -> Triple(scroll, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, "scroll-app-list")
                        else -> error("Owned receiver is absent and chooser has no verified forward navigation")
                    }
                    advance(label) { check(node.performAction(action)) { "Chooser refused $label" } }
                } finally { acquired.forEach { it.recycle() }; root.recycle() }
            }
        }
        fun awaitOwnedExpiry(uris: List<Uri>): JSONObject {
            // Only this fixture's private records get a short deadline. The production
            // scheduler, revocation and file removal run unchanged; no device clock is set.
            val storage = File(context.cacheDir, "hukori-outgoing-shares")
            val names = uris.map { requireNotNull(it.lastPathSegment) + ".json" }.toSet()
            val remaining = ConcurrentHashMap.newKeySet<String>().apply { addAll(names) }
            val removed = CountDownLatch(names.size)
            @Suppress("DEPRECATION")
            val observer = object : FileObserver(storage.absolutePath, FileObserver.DELETE) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and FileObserver.DELETE != 0 && path != null && remaining.remove(path)) removed.countDown()
                }
            }
            observer.startWatching()
            val deadline = System.currentTimeMillis() + 5000
            try {
                uris.forEach { uri ->
                    check(uri.authority == endpoint.authority)
                    val key = requireNotNull(uri.lastPathSegment)
                    check(key.matches(Regex("[0-9a-f-]{36}")))
                    val metadata = File(storage, "$key.json")
                    val record = JSONObject(metadata.readText())
                    check(record.getBoolean("ready") && record.getLong("expires") > deadline)
                    val temporary = File(storage, "$key.owned-expiry")
                    try {
                        temporary.writeText(record.put("expires", deadline).toString())
                        check(temporary.renameTo(metadata)) { "Owned expiry fixture could not be published" }
                    } finally { if (temporary.exists()) check(temporary.delete()) }
                }
                // An ordinary authenticated reserve/release recomputes the next deadline.
                // It neither invokes collect directly nor replaces the production callback.
                val reserved = requireNotNull(resolver.call(endpoint, "reserve", null, Bundle().apply {
                    putString("name", "owned-expiry-scheduling.txt"); putString("mime", MIME)
                }))
                resolver.call(endpoint, "release", requireNotNull(reserved.getString("uri")), null)
                check(System.currentTimeMillis() < deadline && removed.count == names.size.toLong()) {
                    "Expiry setup missed its deadline; synchronous collection cannot count as timer acceptance"
                }
                check(removed.await(10, TimeUnit.SECONDS)) { "Production expiry did not remove every owned record" }
                check(System.currentTimeMillis() >= deadline)
                uris.forEach { uri ->
                    val key = requireNotNull(uri.lastPathSegment)
                    check(!File(storage, key).exists() && !File(storage, "$key.json").exists())
                }
                return JSONObject().put("controlledPrivateDeadline", true).put("deadlineMillis", deadline)
                    .put("productionExpiryCallback", true).put("removedRecords", names.size)
            } finally { observer.stopWatching() }
        }
        try {
            val readiness = CapabilityOwnedWindowChecks.requireUnlocked(runner, activity)
            File(directory, "share-window-readiness.json").writeText(readiness.toString(2))
            for (count in 1..2) {
                val nonce = UUID.randomUUID().toString()
                val uris = ArrayList<Uri>()
                var pending: PendingIntent? = null
                try {
                    repeat(count) { index ->
                        val reserved = requireNotNull(resolver.call(endpoint, "reserve", null, Bundle().apply {
                            putString("name", "grant-$index.txt"); putString("mime", MIME)
                        }))
                        val uri = Uri.parse(requireNotNull(reserved.getString("uri"))); uris += uri
                        ParcelFileDescriptor.AutoCloseOutputStream(requireNotNull(resolver.openFileDescriptor(uri, "w"))).use {
                            it.write("$nonce/$index".toByteArray(Charsets.UTF_8))
                        }
                        resolver.call(endpoint, "commit", uri.toString(), null)
                    }
                    val before = probe(listOf(uris.first()))
                    runner.runOnMainSync { activity.window.decorView.requestFocus() }
                    context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    runner.waitForIdleSync()
                    val prepared = requireNotNull(resolver.call(endpoint, "prepare", null, Bundle().apply {
                        putStringArrayList("uris", ArrayList(uris.map(Uri::toString))); putString("text", nonce)
                        putString("mime", MIME); putString("title", "选择验收接收端")
                    }))
                    @Suppress("DEPRECATION") val launch = requireNotNull(prepared.getParcelable<PendingIntent>("intent"))
                    pending = launch
                    if (count == 1) {
                        selectReceiver(launch, cancel = true)
                        val cancelled = probe(listOf(uris.first()))
                        // Chooser cancellation grants no access to the owned receiver and
                        // does not touch the original bytes. The lease is still explicitly owned.
                        resolver.openInputStream(uris.first())!!.use {
                            check(it.readBytes().toString(Charsets.UTF_8) == "$nonce/0")
                        }
                        reports.put(JSONObject().put("id", "real-chooser-cancellation-no-receiver-grant")
                            .put("receiver", cancelled).put("ownedBytesPreserved", true))
                        // ONE_SHOT is consumed by the cancelled chooser, so prepare a new
                        // production request for the independent recipient/grant assertion.
                        context.startActivity(Intent(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                        runner.waitForIdleSync()
                        val preparedAgain = requireNotNull(resolver.call(endpoint, "prepare", null, Bundle().apply {
                            putStringArrayList("uris", ArrayList(uris.map(Uri::toString))); putString("text", nonce)
                            putString("mime", MIME); putString("title", "选择验收接收端")
                        }))
                        @Suppress("DEPRECATION")
                        val separate = requireNotNull(preparedAgain.getParcelable<PendingIntent>("intent"))
                        pending = separate
                    }
                    val received = exchange(nonce) { selectReceiver(requireNotNull(pending)) }
                    val items = received.getJSONArray("items")
                    check(items.length() == count)
                    repeat(count) { index ->
                        val item = items.getJSONObject(index)
                        check(item.getString("uri") == uris[index].toString() && item.getBoolean("readGrant") && !item.getBoolean("writeGrant"))
                        check(item.getBoolean("readSucceeded") && item.getString("text") == "$nonce/$index")
                    }
                    val entry = JSONObject().put("id", "real-chooser-grant-$count-attachments")
                        .put("before", before).put("received", received)
                    reports.put(entry)
                    val expiry = if (count == 2) awaitOwnedExpiry(uris) else null
                    entry.put("expiry", expiry)
                    if (expiry == null) uris.forEach { resolver.call(endpoint, "release", it.toString(), null) }
                    // One invocation inspects every URI before the receiver finishes.
                    // Per-URI probes would finish the Activity after the first URI and
                    // let Android revoke subsequent grants as an unrelated side effect.
                    val revoked = probe(uris)
                    entry.put("after", revoked)
                    check(revoked.getString("instance") == received.getString("instance")) {
                        "Receiver lifetime changed before revocation check"
                    }
                } finally {
                    pending?.cancel()
                    uris.forEach { resolver.call(endpoint, "release", it.toString(), null) }
                }
            }
        } catch (error: Throwable) {
            val root = runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).rootInActiveWindow
            try {
                val diagnostic = JSONObject().put("failure", error.stackTraceToString())
                    .put("rootPackage", root?.packageName?.toString()).put("rootClass", root?.className?.toString())
                if (root?.packageName?.toString() in setOf("android", "com.android.intentresolver")) {
                    val nodes = JSONArray()
                    fun visit(node: AccessibilityNodeInfo, depth: Int) {
                        if (depth > 32 || nodes.length() >= 512) {
                            diagnostic.put("truncated", true)
                            return
                        }
                        nodes.put(JSONObject().put("depth", depth).put("childCount", node.childCount)
                            .put("visible", node.isVisibleToUser).put("clickable", node.isClickable)
                            .put("class", node.className?.toString()).put("text", node.text?.toString()?.take(512))
                            .put("description", node.contentDescription?.toString()?.take(512)).put("viewId", node.viewIdResourceName))
                        repeat(node.childCount) { index -> node.getChild(index)?.let { child ->
                            try { visit(child, depth + 1) } finally { child.recycle() }
                        } }
                    }
                    if (root != null) visit(root, 0)
                    diagnostic.put("chooserNodes", nodes)
                    // Capture only the chooser we launched, never a different foreground app.
                    val screenshot = runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()
                    if (screenshot != null) try {
                        File(directory, "share-chooser-failure.png").outputStream().use {
                            check(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                        }
                    } finally { screenshot.recycle() }
                }
                File(directory, "share-chooser-failure.json").writeText(diagnostic.toString(2))
            } catch (diagnosticFailure: Throwable) {
                if (diagnosticFailure !== error) error.addSuppressed(diagnosticFailure)
            } finally { root?.recycle() }
            throw error
        } finally {
            File(directory, "share-grants.json").writeText(reports.toString(2))
            runner.runOnMainSync { activity.finish() }
        }
        return reports
    }
}
