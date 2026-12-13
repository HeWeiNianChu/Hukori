package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.navigationevent.NavigationEventTransitionState
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import java.util.concurrent.atomic.AtomicReference

/** Exercises real system gestures and window recreation in a separate ordinary app UID. */
object PredictiveBackDeviceChecks {
    @JvmStatic fun run(instrumentation: Instrumentation) {
        var callbacks: Application.ActivityLifecycleCallbacks? = null
        val result = Bundle()
        try {
            val context = instrumentation.targetContext
            check(context.packageName == "com.hewei.hukori.predictivecheck") { "Requires the isolated predictive-review APK" }
            check(Build.VERSION.SDK_INT >= 34)
            check(Settings.Secure.getInt(context.contentResolver, "navigation_mode", -1) == 2) { "Requires existing gesture navigation" }
            val app = context.applicationContext as HukoriApplication
            val current = AtomicReference<MainActivity>()
            callbacks = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    if (activity is MainActivity) {
                        activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        current.set(activity)
                    }
                }
                override fun onActivityCreated(activity: Activity, state: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            }
            app.registerActivityLifecycleCallbacks(callbacks)
            instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            fun await(message: String, test: () -> Boolean) {
                val until = SystemClock.uptimeMillis() + 10_000
                while (SystemClock.uptimeMillis() < until) {
                    if (test()) return
                    SystemClock.sleep(50)
                }
                error(message)
            }
            fun root(): AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow
                ?.takeIf { it.packageName?.toString() == context.packageName }
            fun find(node: AccessibilityNodeInfo?, value: String): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.isVisibleToUser && (node.viewIdResourceName == value || node.text?.toString() == value || node.contentDescription?.toString() == value)) return node
                for (index in 0 until node.childCount) find(node.getChild(index), value)?.let { return it }
                return null
            }
            fun click(value: String) {
                await("Missing UI control: $value") { find(root(), value) != null }
                var node = find(root(), value)!!
                while (!node.isClickable) node = node.parent ?: error("Control is not clickable: $value")
                check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                SystemClock.sleep(250)
            }
            fun switch() {
                repeat(8) {
                    val found = find(root(), "theme_predictive_back")
                    if (found != null) { click("theme_predictive_back"); return }
                    val scroll = find(root(), "theme_settings") ?: error("Theme page lost")
                    check(scroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                    SystemClock.sleep(200)
                }
                error("Predictive switch not found")
            }
            await("Settings did not load") { app.repository.savedAppearance.value != null && current.get() != null }
            check(app.predictiveBack.mode.value.platformManaged) { "Hidden API bridge did not initialize" }
            check(app.repository.savedAppearance.value!!.predictiveBack) { "Isolated fixture must start enabled" }
            click("设置"); click("主题设置")
            val first = current.get()
            switch()
            await("Disable did not recreate") { current.get() !== first && !app.repository.savedAppearance.value!!.predictiveBack }
            await("Theme page lost on disable") { find(root(), "theme_settings") != null }
            check(!app.predictiveBack.mode.value.enabled)
            val second = current.get()
            switch()
            await("Enable did not recreate") { current.get() !== second && app.repository.savedAppearance.value!!.predictiveBack }
            await("Theme page lost on enable") { find(root(), "theme_settings") != null }
            check(app.predictiveBack.mode.value.enabled)
            val third = current.get()
            app.repository.setAppearance { it.copy(predictiveBack = true) }
            SystemClock.sleep(500)
            check(current.get() === third) { "Unchanged preference recreated the Activity" }
            result.putBoolean("toggle_preserves_page", true)

            fun gesture(cancel: Boolean) {
                val bounds = Rect(); root()!!.getBoundsInScreen(bounds)
                val down = SystemClock.uptimeMillis()
                val endX = bounds.width() * .35f
                fun send(action: Int, x: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, bounds.centerY().toFloat(), 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { check(instrumentation.uiAutomation.injectInputEvent(event, true)) }
                    finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 1f)
                try {
                    for (step in 1..12) { send(MotionEvent.ACTION_MOVE, endX * step / 12); SystemClock.sleep(16) }
                    SystemClock.sleep(100)
                    val state = AtomicReference<NavigationEventTransitionState>()
                    instrumentation.runOnMainSync { state.set(current.get().navigationEventDispatcher.transitionState.value) }
                    val progress = state.get()
                    check(progress is NavigationEventTransitionState.InProgress && progress.latestEvent.progress > 0f) { "System gesture progress missing: $progress" }
                } finally { send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, endX) }
            }
            gesture(cancel = true)
            await("Cancelled back lost the page") { find(root(), "theme_settings") != null }
            SystemClock.sleep(350)
            gesture(cancel = false)
            await("Completed back did not return to settings") { find(root(), "主题设置") != null && find(root(), "theme_settings") == null }
            result.putBoolean("real_gesture_progress_cancel_complete", true)
            result.putString("stream", "HUKORI_PREDICTIVE_BACK passed")
            instrumentation.finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("stream", "HUKORI_PREDICTIVE_BACK failed")
            result.putString("stack", android.util.Log.getStackTraceString(failure))
            instrumentation.finish(Activity.RESULT_CANCELED, result)
        } finally {
            callbacks?.let { (instrumentation.targetContext.applicationContext as Application).unregisterActivityLifecycleCallbacks(it) }
        }
    }
}
