package com.hewei.hukori.validation

import android.os.Bundle
import android.os.SystemClock
import android.util.SparseArray
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.hewei.hukori.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Test-only, bounded observation. Never requests focus or changes text/selection/saved state. */
internal class ScreenToolsRotationTrace(
    private val fixture: ScreenToolsDeviceChecks.ConfigurationFixture,
    private val field: String,
    private val expectedText: String,
) {
    private val events = JSONArray()
    private var truncated = false

    fun observe(activity: MainActivity?, phase: String, saved: Bundle? = null) {
        if (events.length() >= 128) { truncated = true; return }
        // A lifecycle observer runs before MainActivity installs its post-splash theme.
        // Only peek: the decor getter creates the window using the current theme.
        val decor = activity?.window?.peekDecorView()
        val event = JSONObject().put("phase", phase).put("uptimeMs", SystemClock.uptimeMillis())
            .put("activityIdentity", activity?.let(System::identityHashCode))
            .put("currentFixtureActivity", activity === fixture.activity)
            .put("orientation", activity?.resources?.configuration?.orientation)
            .put("changingConfigurations", activity?.isChangingConfigurations)
            .put("finishing", activity?.isFinishing).put("destroyed", activity?.isDestroyed)
            .put("decorPresent", decor != null).put("windowFocused", decor?.hasWindowFocus())
        try {
            val input = fixture.field(field)
            val range = input.node.config.getOrNull(SemanticsProperties.TextSelectionRange)
            event.put("selectionStart", range?.start).put("selectionEnd", range?.end)
                .put("textMatches", input.node.config.getOrNull(SemanticsProperties.EditableText)?.text == expectedText)
                .put("focused", input.node.config.getOrNull(SemanticsProperties.Focused))
                .put("inputRootFocused", input.root.hasWindowFocus())
        } catch (error: Throwable) {
            event.put("inputObservationError", error.toString().take(512))
        }
        if (saved != null) {
            val matches = JSONArray()
            var remaining = 4096
            @Suppress("DEPRECATION")
            fun visit(value: Any?, path: String, depth: Int) {
                if (--remaining < 0 || depth > 16) return
                when (value) {
                    is Bundle -> value.keySet().sorted().take(128).forEach { visit(value.get(it), "$path/$it", depth + 1) }
                    is Map<*, *> -> value.entries.take(128).forEach { visit(it.value, "$path/${it.key}", depth + 1) }
                    is List<*> -> {
                        // InputEditHistory.Saver: past count, future count, current text/start/end.
                        // Only this fixture's synthetic value is inspected; no business drafts are dumped.
                        if (value.size >= 5 && value[0] is Int && value[1] is Int && value[2] == expectedText &&
                            value[3] is Int && value[4] is Int && matches.length() < 32) {
                            matches.put(JSONObject().put("path", path.takeLast(512))
                                .put("pastCount", value[0]).put("futureCount", value[1])
                                .put("selectionStart", value[3]).put("selectionEnd", value[4]))
                        }
                        value.take(128).forEachIndexed { index, item -> visit(item, "$path/$index", depth + 1) }
                    }
                    is Array<*> -> value.take(128).forEachIndexed { index, item -> visit(item, "$path/$index", depth + 1) }
                    is SparseArray<*> -> repeat(minOf(value.size(), 128)) { visit(value.valueAt(it), "$path/${value.keyAt(it)}", depth + 1) }
                }
            }
            try { visit(saved, "savedState", 0) }
            catch (error: Throwable) { event.put("savedObservationError", error.toString().take(512)) }
            event.put("matchingHistoryCandidates", matches).put("savedObservationBudgetExhausted", remaining < 0)
        }
        events.put(event)
    }

    fun phase(name: String) = fixture.ui { observe(fixture.activity, name) }

    fun write() {
        File(fixture.directory, fixture.case + "-rotation-trace.json").writeText(
            JSONObject().put("scope", "Test-only lifecycle/semantics/saved-state observation; no mutation")
                .put("case", fixture.case).put("field", field).put("truncated", truncated)
                .put("events", events).toString(2)
        )
    }
}
