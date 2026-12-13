package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import java.io.File

/** Explicitly addressed runner for an isolated UI package; never accepts the production package. */
class StateConditionUiInstrumentation : Instrumentation() {
    private var part = "matrix"
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        part = arguments?.getString("part") ?: "matrix"
        start()
    }
    override fun callApplicationOnCreate(app: Application) {
        check(app.packageName == StateConditionUiChecks.PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(app.getExternalFilesDir(null), "state-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        super.callApplicationOnCreate(app)
    }
    override fun newActivity(loader: ClassLoader, name: String, intent: Intent): Activity {
        val activity = super.newActivity(loader, name, intent)
        check(targetContext.packageName == StateConditionUiChecks.PACKAGE)
        activity.applyOverrideConfiguration(Configuration().apply {
            fontScale = intent.getFloatExtra("ownedStateFontScale", 1f)
        })
        return activity
    }
    override fun onStart() { StateConditionUiChecks.run(this, part) }
}
