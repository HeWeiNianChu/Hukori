package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Explicit owned-process measurements. No Repository, platform actions or module connection. */
class ApplicationSetBenchmarkInstrumentation : Instrumentation() {
    private val applicationReady = CountDownLatch(1)
    private var requested = false
    private var expectedApk = ""

    override fun onCreate(arguments: Bundle?) {
        ApplicationDirectoryFailures.install(this)
        requested = targetContext.packageName == OWNED_PACKAGE &&
            arguments?.getString("applicationSetBenchmarkScope") == "owned-pure-v1"
        expectedApk = arguments?.getString("expectedApkSha256").orEmpty()
        if (!requested || !expectedApk.matches(Regex("[0-9a-f]{64}"))) {
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", "HUKORI_APPLICATION_SET_BENCHMARK refused: explicit owned scope and artifact required\n")
            })
            return
        }
        super.onCreate(arguments)
        start()
    }

    override fun callApplicationOnCreate(application: Application) {
        // Refusing this runner must not fall through to Repository/framework startup.
        if (!requested || application.packageName != OWNED_PACKAGE) return
        // These model/catalog/read-view calls need no Repository or framework IPC.
        // Keep this override local to the explicitly selected benchmark runner.
        ApplicationDirectoryFailures.install(this)
        applicationReady.countDown()
    }

    override fun onException(target: Any?, error: Throwable): Boolean {
        ApplicationDirectoryFailures.fatal(this, error)
        return true
    }

    override fun onStart() {
        var report = JSONObject().put("status", "not-run")
        var output: File? = null
        var failure: Throwable? = null
        try {
            check(requested && targetContext.packageName == OWNED_PACKAGE)
            check(applicationReady.await(10, TimeUnit.SECONDS)) { "Owned application startup did not complete" }
            check(Build.MODEL == "Pixel 4" && Build.DEVICE == "flame" && Build.VERSION.SDK_INT == 33)
            check(targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) { "Release fixture required" }
            val actualApk = ApplicationDirectoryFailures.sha256(File(targetContext.applicationInfo.sourceDir))
            check(actualApk == expectedApk) { "Installed fixture differs from the fixed artifact" }
            val directory = File(checkNotNull(targetContext.getExternalFilesDir(null)), "application-set-benchmark-${UUID.randomUUID()}")
            check(directory.mkdirs())
            output = File(directory, "report.json")
            // The fixture owns the complete optimized call graph. Ordinary targets do not
            // contain this class; no extra production entry points need to be kept for tests.
            val benchmark = Class.forName("com.hewei.hukori.validation.ApplicationSetBenchmark", true, targetContext.classLoader)
            report = JSONObject(benchmark.getMethod("measure").invoke(null) as String)
            report.put("package", OWNED_PACKAGE).put("apkSha256", actualApk)
                .put("device", Build.DEVICE).put("sdk", Build.VERSION.SDK_INT)
                .put("applicationOnCreateSkipped", true)
                .put("resources", "One instrumentation worker; no repository, listener, coroutine, timer, native handle or device mutation created by the measurements")
            check(report.getString("status") == "measured" && report.getBoolean("correctnessPassed")) {
                "Benchmark reported a failure; raw cases retained"
            }
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("correctnessPassed", false)
                .put("runnerError", ApplicationDirectoryFailures.trace(error))
        }
        try {
            if (output == null) {
                val directory = File(targetContext.filesDir, "application-set-benchmark-${UUID.randomUUID()}")
                check(directory.mkdirs())
                output = File(directory, "report.json")
            }
            ApplicationDirectoryFailures.write(checkNotNull(output), report.toString(2))
        } catch (exportError: Throwable) {
            failure?.let { ApplicationDirectoryFailures.suppress(it, exportError) }
            ApplicationDirectoryFailures.fatal(this, failure ?: exportError)
        }
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", "HUKORI_APPLICATION_SET_BENCHMARK ${if (failure == null) "measured" else "failed"} file=$output\n")
            failure?.let { putString("failure", ApplicationDirectoryFailures.trace(it)) }
        })
    }

    private companion object {
        const val OWNED_PACKAGE = "com.hewei.hukori.applicationsetshewei.editorcheck"
    }
}
