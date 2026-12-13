package com.hewei.hukori.screentools.utils

import android.os.Build
import android.view.View
import com.hewei.hukori.screentools.lifecycle.HukoriCleanup
import com.hewei.hukori.screentools.ui.HukoriToolWindows
import java.util.function.Consumer

/** GestureEVO's 72px window blur, scoped to one panel and actual blur availability. */
internal class HukoriPanelBlur(
    private val windows: HukoriToolWindows,
    private val content: View,
    private val appearanceChanged: () -> Unit,
) : AutoCloseable {
    private var registered = false
    private var attempted = false
    private var closed = false
    private var radius = 0
    var available = false
        private set
    private val listener = Consumer<Boolean> { enabled ->
        if (!closed && available != enabled) {
            available = enabled
            windows.blurBehind(content, if (enabled) radius else 0)
            appearanceChanged()
        }
    }

    /** The initial value arrives from the real callback; unsupported systems stay solid. */
    fun prepare() {
        windows.checkUi(); check(!closed)
        if (attempted || Build.VERSION.SDK_INT < 31) return
        attempted = true; registered = true
        try { windows.manager.addCrossWindowBlurEnabledListener(windows.callbackExecutor, listener) }
        catch (error: Throwable) {
            try { windows.manager.removeCrossWindowBlurEnabledListener(listener); registered = false }
            catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup); throw error }
            android.util.Log.w("HukoriScreenTools", "Window blur unavailable; using solid cards", error)
        }
    }
    fun progress(value: Float) {
        windows.checkUi(); check(!closed); require(value.isFinite())
        if (value > 0) prepare()
        radius = (72 * value.coerceIn(0f, 1f)).toInt()
        windows.blurBehind(content, if (available) radius else 0)
    }
    override fun close() {
        windows.checkUi(); closed = true
        val cleanup = HukoriCleanup()
        cleanup.attempt { windows.blurBehind(content, 0) }
        if (registered && Build.VERSION.SDK_INT >= 31) cleanup.attempt {
            windows.manager.removeCrossWindowBlurEnabledListener(listener); registered = false
        }
        cleanup.finish()
    }
}
