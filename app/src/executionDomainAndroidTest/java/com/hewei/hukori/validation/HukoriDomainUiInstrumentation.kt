package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import java.io.File

/** Dedicated UI entry; the general runtime/benchmark runner remains available in the all suite. */
class HukoriDomainUiInstrumentation : Instrumentation() {
    private var admitted = false

    override fun onCreate(arguments: Bundle?) {
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(targetContext.cacheDir, "domain-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        admitted = targetContext.packageName == HukoriDomainDeviceChecks.PACKAGE &&
            arguments?.getString("executionDomainsCheck") == "true" &&
            arguments.getString("executionDomainsEditorOnly") == "true"
        super.onCreate(arguments)
        if (admitted) start() else refuse()
    }

    override fun callApplicationOnCreate(app: Application) {
        if (!admitted || app.packageName != HukoriDomainDeviceChecks.PACKAGE) {
            refuse()
            return
        }
        HukoriDomainDeviceChecks.startup(this)
        super.callApplicationOnCreate(app)
    }

    override fun newActivity(loader: ClassLoader, name: String, intent: Intent): Activity {
        check(admitted && targetContext.packageName == HukoriDomainDeviceChecks.PACKAGE)
        return super.newActivity(loader, name, intent).also { activity ->
            activity.applyOverrideConfiguration(Configuration().apply {
                fontScale = intent.getFloatExtra("ownedDomainsFontScale", 1f)
            })
        }
    }

    override fun onStart() {
        if (admitted) HukoriDomainDeviceChecks.run(this, true) else refuse()
    }

    private fun refuse() {
        finish(Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", "HUKORI_DOMAINS refused: explicit isolated editor UI scope required")
        })
    }
}
