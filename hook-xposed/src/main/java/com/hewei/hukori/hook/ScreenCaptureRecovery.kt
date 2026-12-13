package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.RunToken

/** Borrowed identity, held only for the lifetime of the bounded capture/subscription cache. */
internal class ScreenObjectIdentity(private val value: Any) {
    override fun equals(other: Any?) = other is ScreenObjectIdentity && value === other.value
    override fun hashCode() = System.identityHashCode(value)
}

internal data class ScreenMagnification(val scale: Float, val offsetX: Float, val offsetY: Float)

/** A value captured with the window list, under the same system lock as accessibility events. */
internal data class ScreenWindowRevision(
    val window: ScreenWindow,
    val stamp: Long,
    val tokenIdentity: ScreenObjectIdentity? = null,
    val connectionIdentity: ScreenObjectIdentity? = null,
    val matrix: List<Float>? = null,
    val magnification: ScreenMagnification? = null,
    val displayStamp: Long = 0,
) {
    fun sameWindow(other: ScreenWindowRevision) = window == other.window &&
        tokenIdentity == other.tokenIdentity && connectionIdentity == other.connectionIdentity &&
        matrix == other.matrix && magnification == other.magnification

    // An unscoped display change cannot be narrowed by a later rooted event.
    fun canReuseSubtrees(previous: ScreenWindowRevision) = sameWindow(previous) && displayStamp == previous.displayStamp
}

internal data class ScreenCaptureCheckpoint(val generation: Long, val windows: List<ScreenWindowRevision>) {
    fun changesSince(before: ScreenCaptureCheckpoint): List<ScreenIssue> {
        val issues = ArrayList<ScreenIssue>()
        val current = windows.associateBy { it.window.id }
        if(windows.size != before.windows.size || windows.indices.any { !windows[it].sameWindow(before.windows[it]) }) {
            issues += ScreenIssue("WINDOWS_CHANGED", "采集期间窗口集合、位置或身份发生变化")
        }
        before.windows.forEach { old ->
            val next = current[old.window.id]
            if(next != null && next.stamp != old.stamp) {
                issues += ScreenIssue("WINDOW_CHANGED", "采集期间窗口内容发生变化", old.window.id)
            }
        }
        return issues
    }
}

internal data class ScreenCapturedWindow(
    val revision: ScreenWindowRevision,
    val nodes: List<ScreenNode>,
    val characters: Boolean,
    val bytes: Long,
    val projection: ScreenProjection = ScreenProjection.FULL,
    val exhausted: Boolean = true,
) {
    val stamp get() = revision.stamp
    val window get() = revision.window
    fun supports(query: ScreenQuery) = !query.toolTextMetadata && (!query.characterBounds || characters) &&
        (projection == ScreenProjection.FULL || projection == query.projection)
}

internal data class ScreenCapturePass(
    val snapshot: ScreenSnapshot,
    val before: ScreenCaptureCheckpoint,
    val after: ScreenCaptureCheckpoint,
)

/**
 * One synchronous read owns this cache. Only a newly observed invalidation permits another pass;
 * there is no timer, background work, or state carried into the next action. The platform pass
 * supplies its final checkpoint after all window/enhancement reads and owns native-node cleanup.
 */
internal object ScreenCaptureRecovery {
    fun capture(token: RunToken, deadline: Long, now: () -> Long = System::nanoTime,
        recovered: () -> Unit = {}, pass: (MutableMap<Int, ScreenCapturedWindow>) -> ScreenCapturePass): ScreenSnapshot {
        val retained = LinkedHashMap<Int, ScreenCapturedWindow>()
        var consumed: ScreenCaptureCheckpoint? = null
        try {
            while(true) {
                // The attempt has its own stack frame: discard its incomplete snapshot before
                // the next pass allocates replacement nodes, retaining only stable windows.
                val step = attempt(token, deadline, now, retained, consumed, pass)
                step.result?.let { return it }
                consumed = step.consumed
                recovered()
            }
        } finally { retained.clear() }
    }

    private data class Step(val result: ScreenSnapshot?, val consumed: ScreenCaptureCheckpoint)
    private fun attempt(token: RunToken, deadline: Long, now: () -> Long,
        retained: MutableMap<Int, ScreenCapturedWindow>, consumed: ScreenCaptureCheckpoint?,
        pass: (MutableMap<Int, ScreenCapturedWindow>) -> ScreenCapturePass): Step {
        token.check()
        val attempt = pass(retained)
        token.check()
        val result = attempt.snapshot
        if(result.complete || result.issues.isEmpty() || result.issues.any {
                it.code != "WINDOW_CHANGED" && it.code != "WINDOWS_CHANGED"
            } || now() >= deadline || attempt.after.windows == consumed?.windows ||
            attempt.after.changesSince(attempt.before).isEmpty()) return Step(result, attempt.after)
        retainCurrent(retained, attempt.after)
        return Step(null, attempt.after)
    }

    fun retainCurrent(retained: MutableMap<Int, ScreenCapturedWindow>, checkpoint: ScreenCaptureCheckpoint) {
        val revisions = checkpoint.windows.associateBy { it.window.id }
        retained.entries.removeAll { (id, value) -> value.revision != revisions[id] }
    }
}
