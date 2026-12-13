package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import java.io.File

/** Explicitly isolated acceptance. Never connects to the production system runtime. */
class ControlWaitInstrumentation : Instrumentation() {
    private var part = "runtime"
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        part = arguments?.getString("part") ?: "runtime"
        start()
    }
    override fun callApplicationOnCreate(app: Application) {
        check(app.packageName == ControlWaitDeviceChecks.PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(app.getExternalFilesDir(null), "control-wait-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        super.callApplicationOnCreate(app)
    }
    override fun newActivity(loader: ClassLoader, name: String, intent: Intent): Activity =
        super.newActivity(loader, name, intent).also {
            it.applyOverrideConfiguration(Configuration().apply {
                fontScale = intent.getFloatExtra("ownedControlWaitFont", 1f)
            })
        }
    override fun onStart() {
        if (part == "runtime") ControlWaitDeviceChecks.run(this)
        else ControlWaitUiChecks.run(this, part)
    }
}
