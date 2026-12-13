package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.ipc.ServiceDiscovery
import com.hewei.hukori.model.GestureCapabilities
import com.hewei.hukori.model.GestureState
import com.hewei.hukori.model.RuntimeState
import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.Wire
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** Supplying scope arguments is not authorization. Host review must precede armed-discard. */
class GestureSystemInstrumentation : Instrumentation() {
    private lateinit var arguments: Bundle
    private lateinit var directory: File
    private val runId = UUID.randomUUID().toString()
    @Volatile private var applicationStartupSuppressed = false

    override fun onCreate(arguments: Bundle?) {
        this.arguments = Bundle(requireNotNull(arguments))
        directory = File(requireNotNull(targetContext.getExternalFilesDir(null)), "gesture-system-$runId")
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(directory, "uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
        check(directory.mkdirs())
        super.onCreate(arguments)
        start()
    }

    override fun callApplicationOnCreate(app: Application) {
        // This runner owns a dedicated target process and no Activity. Normal app startup
        // would create Repository, discover services, bind shell and register callbacks.
        // Keep the attached HukoriApplication type intact without initializing its repository.
        applicationStartupSuppressed = true
    }

    override fun onStart() {
        val report = JSONObject().put("runId", runId).put("passed", false)
            .put("systemOperationsAttempted", false).put("moduleIdentityProven", false)
        val calls = JSONArray()
        report.put("calls", calls)
        var failure: Throwable? = null
        var remote: IHukoriRuntime? = null
        var ownedSession: String? = null
        var stopAttempted = false
        var expectedGeneration = 0L
        var expectedProtocol = 0
        fun save() {
            val pending = File(directory, "report-${UUID.randomUUID()}.pending")
            FileOutputStream(pending).use { it.write(report.toString(2).toByteArray()); it.fd.sync() }
            Files.move(pending.toPath(), File(directory, "report.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        fun identity(): RuntimeState {
            val runtime = requireNotNull(remote)
            check(runtime.protocolVersion == expectedProtocol) { "Runtime protocol changed" }
            return Wire.json.decodeFromString<RuntimeState>(runtime.state).also {
                check(it.connected && it.api >= 102 && it.environment == "system_server" && !it.faulted)
                check(it.runtimeGeneration == expectedGeneration && it.reloadState == "RUNNING") { "Runtime generation changed" }
            }
        }
        fun control(label: String, request: String): GestureState {
            val row = JSONObject().put("operation", label).put("returned", false)
            calls.put(row); report.put("systemOperationsAttempted", true); save()
            val started = SystemClock.elapsedRealtimeNanos()
            val reply = requireNotNull(remote).gestureControl(request)
            row.put("returned", true).put("elapsedNs", SystemClock.elapsedRealtimeNanos() - started)
            // Raw bounded reply is retained before parsing; no retry on parse/Binder failure.
            check(reply.length <= 16_384) { "Oversized gesture reply" }
            row.put("reply", reply)
            return Wire.json.decodeFromString(reply)
        }
        fun stopOwned() {
            val session = requireNotNull(ownedSession)
            identity() // A different runtime may never receive the old owner's stop.
            stopAttempted = true
            val stopped = control("stop-discard", Wire.json.encodeToString(ScriptNode(provider = GestureCapabilities.STOP,
                configuration = mapOf("sessionId" to JsonPrimitive(session), "save" to JsonPrimitive(false)))))
            report.put("stopReply", JSONObject(Wire.json.encodeToString(stopped))); save()
            check(stopped.phase == "IDLE" && stopped.sessionId.isEmpty() && !stopped.recording && stopped.error.isEmpty()) {
                "Stop returned without confirmed idle state"
            }
            ownedSession = null
            report.put("idleAfterStop", true)
        }
        try {
            runOnMainSync { } // handleBindApplication must finish the suppressed startup first.
            check(applicationStartupSuppressed)
            val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
                else File("/proc/self/cmdline").readText().substringBefore('\u0000')
            check(processName == "com.hewei.hukori:gesture_verification") { "Unexpected target process" }
            check(arguments.getString("productProcessScope") == "restart-product-process-v1")
            report.put("processName", processName).put("pid", Process.myPid())
                .put("applicationStartupSuppressed", true)
            check(targetContext.packageName == "com.hewei.hukori")
            check(Build.MODEL == "GM1910" && Build.DEVICE == "guacamoleb")
            val mode = requireNotNull(arguments.getString("mode")).also { require(it in setOf("inspect", "armed-discard")) }
            val expectedApk = requireNotNull(arguments.getString("expectedApkSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
            val digest = MessageDigest.getInstance("SHA-256")
            File(targetContext.applicationInfo.sourceDir).inputStream().use { stream ->
                val buffer = ByteArray(32_768)
                while (true) { val length = stream.read(buffer); if (length < 0) break; digest.update(buffer, 0, length) }
            }
            val actualApk = digest.digest().joinToString("") { "%02x".format(it) }
            check(actualApk == expectedApk) { "Installed product APK differs from reviewed artifact" }
            report.put("mode", mode).put("apkSha256", actualApk).put("uid", Process.myUid()); save()
            // Provider CONNECT would initialize Repository in the real main process.
            // A denied/unpublished ServiceManager entry is an explicit inspection gap.
            val binder = ServiceDiscovery.find(ServiceDiscovery.RUNTIME)
                ?: error("Runtime unavailable through one-shot service discovery; no provider startup or retry")
            val runtime = IHukoriRuntime.Stub.asInterface(binder)
            remote = runtime
            val protocol = runtime.protocolVersion
            val state = Wire.json.decodeFromString<RuntimeState>(runtime.state)
            report.put("runtimeProtocol", protocol).put("runtime", JSONObject(Wire.json.encodeToString(state)))
            check(state.connected && state.environment == "system_server")
            if (mode == "armed-discard") {
                check(arguments.getString("gestureSystemScope") == "armed-discard-v1")
                val activation = requireNotNull(arguments.getString("activationEvidenceSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
                expectedGeneration = requireNotNull(arguments.getString("expectedRuntimeGeneration")).toLong().also { require(it > 0) }
                expectedProtocol = requireNotNull(arguments.getString("expectedRuntimeProtocol")).toInt().also { require(it >= GestureCapabilities.MIN_RUNTIME_VERSION) }
                report.put("activationEvidenceSha256", activation)
                identity()
                val before = control("state-before", "state")
                report.put("gestureBefore", JSONObject(Wire.json.encodeToString(before))); save()
                check(before.phase == "IDLE" && before.sessionId.isEmpty() && before.error.isEmpty()) { "Existing/failed gesture session; untouched" }
                val name = "hukori-gesture-check-$runId"
                report.put("ownedName", name); save()
                val armed = control("start-armed", Wire.json.encodeToString(ScriptNode(provider = GestureCapabilities.START,
                    configuration = mapOf("name" to JsonPrimitive(name), "displayId" to JsonPrimitive(0), "showTrace" to JsonPrimitive(false)))))
                // START is idempotent and may return another session after an idle/start race.
                if (armed.name == name && armed.displayId == 0 && armed.sessionId.isNotBlank()) ownedSession = armed.sessionId
                report.put("startReply", JSONObject(Wire.json.encodeToString(armed))).put("ownedSession", ownedSession); save()
                check(ownedSession != null && armed.phase == "ARMED" && !armed.recording && armed.error.isEmpty()) { "Unexpected start/owner; no blind stop" }
                stopOwned()
                identity()
            }
            report.put("passed", true)
        } catch (error: Throwable) {
            failure = error
            report.put("error", error.stackTraceToString())
        } finally {
            // Only a positively acknowledged UUID may be discarded, exactly once.
            if (ownedSession != null && !stopAttempted) runCatching { stopOwned() }.onFailure {
                failure?.addSuppressed(it) ?: run { failure = it }
                report.put("cleanupError", it.stackTraceToString())
            }
            report.put("cleanupKnown", ownedSession == null && calls.length() == 0 || report.optBoolean("idleAfterStop"))
            if (failure != null) report.put("passed", false)
            runCatching { save() }.onFailure { failure = it; runCatching { File(directory, "report-write-error.txt").writeText(it.stackTraceToString()) } }
            finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("directory", directory.absolutePath)
                putString("stream", "HUKORI_GESTURE_SYSTEM ${if (failure == null) "passed" else "failed"}; mode=${arguments.getString("mode")}")
            })
        }
    }
}
