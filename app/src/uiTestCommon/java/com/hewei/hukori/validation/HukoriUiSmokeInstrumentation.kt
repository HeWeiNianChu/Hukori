package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Choreographer
import android.view.WindowManager
import com.hewei.hukori.MainActivity
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A dedicated owned-UI entry. It cannot dispatch runtime or system test modes. */
class HukoriUiSmokeInstrumentation : Instrumentation() {
    private var arguments = Bundle()
    private fun ownedPackage(value: String) = value.matches(Regex("com\\.hewei\\.hukori\\.[a-z][a-z0-9]*\\.editorcheck"))

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle()
        start()
    }

    override fun callApplicationOnCreate(app: Application) {
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(app.getExternalFilesDir(null), "ui-preflight-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        check(ownedPackage(app.packageName)) { "Smoke requires an isolated editor package" }
        super.callApplicationOnCreate(app)
    }

    override fun callActivityOnCreate(activity: Activity, state: Bundle?) {
        // Window lifetime only: no device timeout, lock setting, or persistent wake lock.
        if (activity is MainActivity && ownedPackage(activity.packageName)) {
            val guard = activity.getSystemService(KeyguardManager::class.java)
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= 27) {
                activity.setTurnScreenOn(true)
                activity.setShowWhenLocked(!guard.isKeyguardSecure)
            } else {
                @Suppress("DEPRECATION")
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    if (!guard.isKeyguardSecure) WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED else 0)
            }
        }
        super.callActivityOnCreate(activity, state)
    }

    override fun onStart() {
        val result = JSONObject().put("passed", false).put("cleanupComplete", false)
        var activity: Activity? = null
        var frame: Choreographer.FrameCallback? = null
        try {
            val target = targetContext.packageName
            check(ownedPackage(target) && arguments.getString("expectedPackage") == target)
            check(arguments.getString("hukoriUiMode") == "ui-preflight") { "Explicit UI smoke mode is required" }
            val nonce = requireNotNull(arguments.getString("nonce"))
            check(nonce.matches(Regex("[0-9a-f]{32}")))
            val process = File("/proc/self/cmdline").readText().substringBefore('\u0000')
            check(process == target) { "Smoke must run in the owned main UI process" }
            val guard = targetContext.getSystemService(KeyguardManager::class.java)
            check(!guard.isKeyguardLocked || !guard.isKeyguardSecure) {
                "Secure keyguard is showing; user unlock required"
            }
            result.put("nonce", nonce).put("package", target).put("process", process)
                .put("activity", MainActivity::class.java.name)
            activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitForIdleSync()
            val observed = CountDownLatch(1)
            var frameError: Throwable? = null
            val owned = requireNotNull(activity)
            if (guard.isKeyguardLocked) {
                check(!guard.isKeyguardSecure) { "Secure keyguard appeared; user unlock required" }
                val dismissed = CountDownLatch(1)
                var dismissError: String? = null
                runOnMainSync {
                    guard.requestDismissKeyguard(owned, object : KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissSucceeded() { dismissed.countDown() }
                        override fun onDismissError() { dismissError = "Keyguard dismissal failed"; dismissed.countDown() }
                        override fun onDismissCancelled() { dismissError = "Keyguard dismissal cancelled"; dismissed.countDown() }
                    })
                }
                check(dismissed.await(10, TimeUnit.SECONDS)) { "No keyguard completion before deadline" }
                check(dismissError == null) { requireNotNull(dismissError) }
                waitForIdleSync()
            }
            check(targetContext.getSystemService(PowerManager::class.java).isInteractive) { "Owned window did not wake the display" }
            check(!guard.isKeyguardLocked) { "Keyguard is still showing" }
            runOnMainSync {
                frame = Choreographer.FrameCallback {
                    try {
                        val view = owned.window.decorView
                        val visible = view.getGlobalVisibleRect(Rect()) && view.isShown && view.width > 0 && view.height > 0
                        result.put("visible", visible).put("windowFocus", view.hasWindowFocus())
                            .put("width", view.width).put("height", view.height)
                        check(visible && view.hasWindowFocus()) { "Owned Activity is not visible/focused" }
                    } catch (error: Throwable) { frameError = error }
                    finally { observed.countDown() }
                }
                Choreographer.getInstance().postFrameCallback(frame!!)
            }
            check(observed.await(10, TimeUnit.SECONDS)) { "No owned UI frame before deadline" }
            frameError?.let { throw it }
            result.put("passed", true)
        } catch (error: Throwable) {
            result.put("error", error.stackTraceToString())
        } finally {
            try {
                runOnMainSync {
                    frame?.let { Choreographer.getInstance().removeFrameCallback(it) }
                    frame = null
                    activity?.finish()
                    activity = null
                }
                waitForIdleSync()
                result.put("cleanupComplete", true)
            } catch (error: Throwable) {
                result.put("passed", false).put("cleanupError", error.stackTraceToString())
            }
        }
        finish(if (result.optBoolean("passed")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("hukoriUiPreflight", result.toString()) })
    }
}
