package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.view.WindowManager
import com.hewei.hukori.MainActivity
import android.content.res.Configuration
import android.os.Bundle
import java.io.File

/** Own package only. This runner never connects the production repository to the framework. */
class ScreenToolsInstrumentation : Instrumentation() {
    private var part = "configuration"
    // Only the owned fixture Activity: never alter global display/rotation settings.
    internal var ownedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    internal var ownedActivityCreated: ((MainActivity) -> Unit)? = null
    internal var ownedActivityEvent: ((MainActivity, String, Bundle?) -> Unit)? = null
    private fun observe(activity: Activity, phase: String, state: Bundle? = null) {
        if (activity is MainActivity) ownedActivityEvent?.invoke(activity, phase, state)
    }
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        part = arguments?.getString("part") ?: "configuration"
        start()
    }
    override fun callApplicationOnCreate(app: Application) {
        check(app.packageName == ScreenToolsDeviceChecks.PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(app.getExternalFilesDir(null), "screen-tools-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        super.callApplicationOnCreate(app)
    }
    override fun newActivity(loader: ClassLoader, name: String, intent: Intent): Activity {
        val activity = super.newActivity(loader, name, intent)
        check(targetContext.packageName == ScreenToolsDeviceChecks.PACKAGE)
        activity.applyOverrideConfiguration(Configuration().apply {
            fontScale = intent.getFloatExtra("screenToolsFontScale", 1f)
        })
        return activity
    }
    override fun callActivityOnCreate(activity: Activity, state: Bundle?) {
        observe(activity, "onCreate-before", state)
        super.callActivityOnCreate(activity, state)
        observe(activity, "onCreate-after")
        check(activity.packageName == ScreenToolsDeviceChecks.PACKAGE)
        if (activity is MainActivity) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (android.os.Build.VERSION.SDK_INT >= 27) activity.setTurnScreenOn(true)
            activity.requestedOrientation = ownedOrientation
            ownedActivityCreated?.invoke(activity)
            observe(activity, "fixture-render-returned")
        }
    }
    override fun callActivityOnResume(activity: Activity) {
        observe(activity, "onResume-before")
        super.callActivityOnResume(activity)
        observe(activity, "onResume-after")
    }
    override fun callActivityOnPause(activity: Activity) {
        observe(activity, "onPause-before")
        super.callActivityOnPause(activity)
        observe(activity, "onPause-after")
    }
    override fun callActivityOnSaveInstanceState(activity: Activity, state: Bundle) {
        observe(activity, "onSave-before")
        super.callActivityOnSaveInstanceState(activity, state)
        observe(activity, "onSave-after", state)
    }
    override fun callActivityOnStop(activity: Activity) {
        observe(activity, "onStop-before")
        super.callActivityOnStop(activity)
        observe(activity, "onStop-after")
    }
    override fun callActivityOnDestroy(activity: Activity) {
        observe(activity, "onDestroy-before")
        super.callActivityOnDestroy(activity)
        observe(activity, "onDestroy-after")
    }
    override fun onStart() {
        if (part == "worker") ScreenToolsWorkerChecks.run(this)
        else ScreenToolsDeviceChecks.run(this, part)
    }
}
