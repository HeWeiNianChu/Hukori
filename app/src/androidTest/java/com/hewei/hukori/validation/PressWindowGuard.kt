package com.hewei.hukori.validation

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Interactive-window occlusion only; this does not prove absence of every visual overlay. */
@Suppress("DEPRECATION")
internal class PressWindowGuard(
    private val runner: Instrumentation,
    private val evidence: File,
    private val caseId: String,
) : AutoCloseable {
    private val automation = runner.uiAutomation
    private val serviceInfo = checkNotNull(automation.serviceInfo)
    private val originalFlags = serviceInfo.flags
    private val originalEventTypes = serviceInfo.eventTypes
    private val closed = AtomicBoolean(false)
    private val eventLock = Any()
    private val generation = AtomicLong()
    private val changes = ArrayBlockingQueue<Unit>(1)
    private val eventDetails = ArrayBlockingQueue<JSONObject>(128)
    private val droppedDetails = AtomicLong()

    init {
        // This runner owns the listener slot; it has no concurrent accessibility observer.
        automation.setOnAccessibilityEventListener { event ->
            try {
                synchronized(eventLock) {
                    if (!closed.get() && event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                        val current = generation.incrementAndGet()
                        val detail = JSONObject().put("generation", current)
                            .put("eventTime", event.eventTime).put("windowId", event.windowId)
                        if (Build.VERSION.SDK_INT >= 28) detail.put("windowChanges", event.windowChanges)
                        if (!eventDetails.offer(detail)) droppedDetails.incrementAndGet()
                        changes.offer(Unit)
                    }
                }
            } finally {
                event.recycle()
            }
        }
        try {
            serviceInfo.flags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            serviceInfo.eventTypes = originalEventTypes or AccessibilityEvent.TYPE_WINDOWS_CHANGED
            automation.serviceInfo = serviceInfo
        } catch (error: Throwable) {
            try {
                close()
            } catch (cleanup: Throwable) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
    }

    /** Wait for a clear, quiet window epoch before sampling; never dismiss foreign UI. */
    fun awaitClear(root: View, target: Rect, timeoutMillis: Long = 15_000): Long {
        val quietMillis = 500L
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (true) {
            changes.clear()
            val before = generation.get()
            val snapshot = inspect(root, target)
            val unchanged = generation.get() == before
            record("before-sample", snapshot, before, unchanged)
            val remaining = deadline - SystemClock.uptimeMillis()
            check(remaining > 0) {
                "UI_ENVIRONMENT_INVALID: interactive windows did not settle for $caseId"
            }
            if (snapshot.clear && unchanged) {
                // Retrieving windows can precede delivery of the corresponding accessibility
                // events. Wait on that event stream before accepting the baseline epoch.
                check(remaining >= quietMillis) {
                    "UI_ENVIRONMENT_INVALID: no quiet window epoch before deadline for $caseId"
                }
                val changed = changes.poll(quietMillis, TimeUnit.MILLISECONDS)
                if (changed == null && generation.get() == before) {
                    check(SystemClock.uptimeMillis() <= deadline) {
                        "UI_ENVIRONMENT_INVALID: quiet window epoch exceeded deadline for $caseId"
                    }
                    record("baseline-settled", snapshot, before, true)
                    return before
                }
            } else {
                check(changes.poll(remaining, TimeUnit.MILLISECONDS) != null) {
                    "UI_ENVIRONMENT_INVALID: interactive-window occlusion did not clear for $caseId"
                }
            }
        }
    }

    fun requireStable(root: View, target: Rect, expectedGeneration: Long, phase: String) {
        val snapshot = inspect(root, target)
        val unchanged = generation.get() == expectedGeneration
        record(phase, snapshot, expectedGeneration, unchanged)
        check(snapshot.clear && unchanged) {
            "UI_ENVIRONMENT_INVALID: windows changed or obscured $caseId during $phase"
        }
    }

    private data class Snapshot(val clear: Boolean, val detail: JSONObject)

    private fun inspect(root: View, target: Rect): Snapshot {
        var ownedWindowId = -1
        runner.runOnMainSync {
            // View.getAccessibilityWindowId() is hidden. Use the public node API on our View.
            val node = root.createAccessibilityNodeInfo()
            try {
                ownedWindowId = node.windowId
            } finally {
                node.recycle()
            }
        }
        val windows = automation.windows
        val region = Region()
        try {
            val owned = windows.singleOrNull { it.id == ownedWindowId }
            val blockers = JSONArray()
            var ownedContainsTarget = false
            if (owned != null) {
                if (Build.VERSION.SDK_INT >= 30) {
                    owned.getRegionInScreen(region)
                } else {
                    val bounds = Rect()
                    owned.getBoundsInScreen(bounds)
                    region.set(bounds)
                }
                val outside = Region(target)
                outside.op(region, Region.Op.DIFFERENCE)
                ownedContainsTarget = outside.isEmpty
                for (window in windows) {
                    if (window.id == ownedWindowId || window.layer < owned.layer) continue
                    if (Build.VERSION.SDK_INT >= 30) {
                        window.getRegionInScreen(region)
                    } else {
                        val bounds = Rect()
                        window.getBoundsInScreen(bounds)
                        region.set(bounds)
                    }
                    val originalRegion = region.toString()
                    if (region.op(target, Region.Op.INTERSECT)) {
                        // Geometry only: no titles, notification text or foreign content trees.
                        blockers.put(JSONObject().put("id", window.id).put("type", window.type)
                            .put("layer", window.layer).put("touchableRegion", originalRegion))
                    }
                }
            }
            val clear = owned != null && ownedContainsTarget && blockers.length() == 0
            return Snapshot(clear, JSONObject().put("ownedWindowId", ownedWindowId)
                .put("ownedWindowPresent", owned != null).put("ownedLayer", owned?.layer)
                .put("ownedContainsTarget", ownedContainsTarget).put("target", target.toShortString())
                .put("regionMode", if (Build.VERSION.SDK_INT >= 30) "touchable-region" else "bounds-conservative")
                .put("blockers", blockers).put("clear", clear))
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    private fun record(phase: String, snapshot: Snapshot, expected: Long, unchanged: Boolean) {
        val events = ArrayList<JSONObject>()
        eventDetails.drainTo(events)
        evidence.appendText(snapshot.detail.put("case", caseId).put("phase", phase)
            .put("windowEvents", JSONArray(events)).put("droppedEventDetails", droppedDetails.get())
            .put("uptimeMillis", SystemClock.uptimeMillis()).put("expectedGeneration", expected)
            .put("generation", generation.get()).put("unchanged", unchanged).toString() + "\n")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            automation.setOnAccessibilityEventListener(null)
        } finally {
            // Wait for an already-entered callback before clearing its owned queues.
            synchronized(eventLock) {
                changes.clear()
                eventDetails.clear()
            }
            serviceInfo.flags = originalFlags
            serviceInfo.eventTypes = originalEventTypes
            automation.serviceInfo = serviceInfo
            evidence.appendText(JSONObject().put("case", caseId).put("phase", "closed")
                .put("listenerRemoved", true).put("serviceFlagsRestored", true).toString() + "\n")
        }
    }
}
