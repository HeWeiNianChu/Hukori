package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Explicit system-scope acceptance only, after concrete user authorization.
 * Scope arguments prevent accidental dispatch; supplying them is NOT authorization.
 * Existing runtime only: no Hook installation, reload, persistent rule, or target termination.
 */
object ApplicationExecutionSystemChecks {
    private const val PRIMARY = "com.hewei.hukori.domains.target"
    private const val PEER = "$PRIMARY.peer"
    @JvmStatic fun startup(runner: Instrumentation) {
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.filesDir, "application-scope-uncaught-${Process.myPid()}.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }

    @JvmStatic fun run(runner: Instrumentation, arguments: Bundle) {
        val runId = UUID.randomUUID().toString()
        var directory: File? = null
        var reportFile: File? = null
        val report = JSONObject().put("runId", runId).put("status", "not-run").put("cases", JSONArray())
            .put("boundary", "System request acceptance and explicitly observed state; no module activation or polling")
        val events = ArrayBlockingQueue<Unit>(1)
        val listener = object : IHukoriExecutionListener.Stub() {
            override fun onExecutionsChanged() { events.offer(Unit) }
        }
        var runtime: IHukoriRuntime? = null
        var listenerRegistrationAttempted = false
        var listenerRemoved = false
        var pendingExecution: String? = null
        var uncertainSubmission = false
        var cleanupComplete = true
        var failure: Throwable? = null
        fun writeReport(file: File) {
            val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
            val pending = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.pending")
            // Explicit sync/move errors must propagate; never replace a good report with a partial write.
            // Failed pending files remain as evidence, with at most one primary and one fallback attempt.
            FileOutputStream(pending).use { stream -> stream.write(bytes); stream.fd.sync() }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            reportFile = file
        }
        fun save() { writeReport(File(requireNotNull(directory), "report.json")) }
        try {
            check(runner.targetContext.packageName == "com.hewei.hukori")
            directory = File(requireNotNull(runner.targetContext.getExternalFilesDir(null)), "application-system-$runId").also {
                check(it.mkdirs() && it.isDirectory) { "Cannot create a new evidence directory: $it" }
            }
            check(Build.MODEL == "GM1910" && Build.DEVICE == "guacamoleb")
            check(arguments.getString("applicationDomainSystemScope") == "owned-targets-v1") { "Explicit reviewed system scope required" }
            val phase = requireNotNull(arguments.getString("phase")).also { require(it in setOf("requests", "states")) }
            val expectedGeneration = requireNotNull(arguments.getString("expectedRuntimeGeneration")).toLong().also { require(it > 0) }
            val expectedProtocol = requireNotNull(arguments.getString("expectedRuntimeProtocol")).toInt()
            require(expectedProtocol >= ApplicationCapabilities.MIN_RUNTIME_VERSION)
            val expectedApk = requireNotNull(arguments.getString("expectedApkSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
            val activation = requireNotNull(arguments.getString("activationEvidenceSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
            val expected = if (phase == "states") JSONObject(requireNotNull(arguments.getString("expectedStates"))) else JSONObject()
            val stateKeys = setOf("primaryMain", "primaryWorker", "peerMain", "primaryRunning", "peerRunning", "primaryVisibleDefault", "primaryVisibleAll")
            if (phase == "states") {
                require(expected.keys().asSequence().toSet() == stateKeys)
                stateKeys.forEach { require(expected.get(it) is Boolean) }
                val evidence = requireNotNull(arguments.getString("stateEvidenceSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
                report.put("externalStateEvidenceSha256", evidence).put("expectedStates", expected)
            }
            val digest = MessageDigest.getInstance("SHA-256")
            File(runner.targetContext.applicationInfo.sourceDir).inputStream().use { stream ->
                val buffer = ByteArray(32768)
                while (true) { val size = stream.read(buffer); if (size < 0) break; digest.update(buffer, 0, size) }
            }
            val actualApk = digest.digest().joinToString("") { "%02x".format(it) }
            check(actualApk == expectedApk) { "Installed product APK differs from the reviewed artifact" }
            val primary = runner.targetContext.packageManager.getApplicationInfo(PRIMARY, 0)
            val peerInfo = runner.targetContext.packageManager.getApplicationInfo(PEER, 0)
            check(primary.uid == peerInfo.uid && primary.processName != peerInfo.processName)
            check(primary.uid / 100000 == Process.myUid() / 100000) { "Fixture belongs to another user" }
            val binder = ServiceDiscovery.find(ServiceDiscovery.RUNTIME)
                ?: runner.targetContext.contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"), Protocol.CONNECT, null, null)?.getBinder(Protocol.BINDER)
                ?: error("Runtime is not connected; no automatic activation or retry")
            val remote = IHukoriRuntime.Stub.asInterface(binder)
            runtime = remote
            fun identity(): RuntimeState {
                check(remote.protocolVersion == expectedProtocol) { "Runtime protocol changed" }
                return Wire.json.decodeFromString<RuntimeState>(remote.state).also {
                    check(it.connected && it.api >= 102 && it.environment == "system_server" && !it.faulted)
                    check(it.runtimeGeneration == expectedGeneration && it.reloadState == "RUNNING") { "Runtime generation is not the reviewed active generation" }
                }
            }
            report.put("phase", phase).put("expectedCaseCount", if (phase == "requests") 5 else 18)
                .put("apkSha256", actualApk).put("activationEvidenceSha256", activation)
                .put("runtimeBefore", JSONObject(Wire.json.encodeToString(identity()))).put("protocol", expectedProtocol)
                .put("status", "running")
            save()
            listenerRegistrationAttempted = true
            remote.registerExecutionListener(listener)
            fun terminal(id: String, seconds: Long): ExecutionRecord {
                val end = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(seconds)
                while (true) {
                    val records = Wire.json.decodeFromString<List<ExecutionRecord>>(remote.getExecutionRecords(arrayOf(id)))
                    records.singleOrNull { it.id == id }?.let { if (it.status != RunStatus.RUNNING) return it }
                    val remaining = end - SystemClock.elapsedRealtimeNanos()
                    check(remaining > 0 && events.poll(remaining, TimeUnit.NANOSECONDS) != null) { "No terminal execution event; do not resubmit" }
                    // A real execution notification, not a timer, permits the next bounded read.
                }
            }
            fun execute(name: String, node: ScriptNode, condition: Boolean, expectedStatus: RunStatus, verifier: String? = null): ExecutionRecord {
                identity()
                val marker = ScriptNode(language = Language.MVEL, source = verifier ?: "true", outputKey = "verified", timeoutMs = 5000)
                val rule = RuleDefinition(id = "hukori-application-scope-${UUID.randomUUID()}", name = name,
                    hook = null, triggers = emptyList(), automatic = false, enabled = false,
                    conditions = if (condition) listOf(node) else emptyList(), actions = if (condition) listOf(marker) else listOf(node, marker))
                events.clear()
                val began = SystemClock.elapsedRealtimeNanos()
                report.put("submissionAttempts", report.optInt("submissionAttempts", 0) + 1)
                    .put("submittingCase", name).put("uncertainSubmission", true)
                save()
                uncertainSubmission = true
                val id = remote.executeDraft(Wire.json.encodeToString(rule))
                check(id.isNotBlank()) { "Submission returned no execution identity; do not resubmit" }
                pendingExecution = id
                uncertainSubmission = false
                report.put("pendingExecution", id).put("uncertainSubmission", false); save()
                val record = terminal(id, 30)
                pendingExecution = null
                val row = JSONObject().put("case", name).put("provider", node.provider).put("expectedStatus", expectedStatus.name)
                    .put("elapsedNs", SystemClock.elapsedRealtimeNanos() - began).put("record", JSONObject(Wire.json.encodeToString(record)))
                report.getJSONArray("cases").put(row); save()
                check(record.ruleId == rule.id && record.environment == "system_server")
                check(record.status == expectedStatus) { "$name: ${record.status}: ${record.error}" }
                if (expectedStatus == RunStatus.SUCCESS) check(record.steps.single { it.nodeId == marker.id }.output["verified"] == "true") { "$name: wrong result contract" }
                identity()
                return record
            }
            fun node(provider: String, pkg: String, fields: Map<String, String> = emptyMap()) = ScriptNode(
                provider = provider, outputKey = "applicationReceipt", timeoutMs = 10000,
                configuration = (mapOf("packageName" to pkg) + fields).mapValues { JsonPrimitive(it.value) })
            if (phase == "requests") {
                val accepted = "applicationReceipt['status'] == 'ACCEPTED' && applicationReceipt['packageName'] == '$PRIMARY'"
                execute("start_primary_main", node(ApplicationCapabilities.START_PROCESS, PRIMARY), false, RunStatus.SUCCESS, accepted)
                execute("reuse_primary_main_or_pending", node(ApplicationCapabilities.START_PROCESS, PRIMARY), false, RunStatus.SUCCESS,
                    "$accepted && applicationReceipt['reused'] == true")
                execute("start_primary_worker", node(ApplicationCapabilities.START_PROCESS, PRIMARY, mapOf("processName" to ":worker")), false, RunStatus.SUCCESS,
                    "$accepted && applicationReceipt['processName'] == '$PRIMARY:worker'")
                execute("launch_primary_accepted", node(ApplicationCapabilities.LAUNCH, PRIMARY), false, RunStatus.SUCCESS, accepted)
                execute("peer_without_launcher_unavailable", node(ApplicationCapabilities.LAUNCH, PEER), false, RunStatus.UNAVAILABLE)
            } else {
                data class StateCase(val key: String, val provider: String, val pkg: String, val fields: Map<String, String> = emptyMap())
                val cases = listOf(
                    StateCase("primaryMain", ApplicationCapabilities.PROCESS_RUNNING, PRIMARY),
                    StateCase("primaryWorker", ApplicationCapabilities.PROCESS_RUNNING, PRIMARY, mapOf("processName" to ":worker")),
                    StateCase("peerMain", ApplicationCapabilities.PROCESS_RUNNING, PEER),
                    StateCase("primaryRunning", ApplicationCapabilities.RUNNING, PRIMARY),
                    StateCase("peerRunning", ApplicationCapabilities.RUNNING, PEER),
                    StateCase("primaryVisibleDefault", ApplicationCapabilities.FOREGROUND, PRIMARY, mapOf("display" to "DEFAULT")),
                    StateCase("primaryVisibleAll", ApplicationCapabilities.FOREGROUND, PRIMARY, mapOf("display" to "ALL")))
                cases.forEach { case ->
                    listOf("ON", "OFF").forEach { state ->
                        val matches = expected.getBoolean(case.key) == (state == "ON")
                        execute("${case.key}_$state", node(case.provider, case.pkg, case.fields + ("state" to state)), true,
                            if (matches) RunStatus.SUCCESS else RunStatus.NOT_MATCHED)
                    }
                }
                listOf("ANY", "ALL").forEach { combination ->
                    listOf("ON", "OFF").forEach { state ->
                        val values = listOf("primaryRunning", "peerRunning").map { expected.getBoolean(it) == (state == "ON") }
                        val matches = if (combination == "ANY") values.any { it } else values.all { it }
                        execute("shared_uid_${combination}_$state", node(ApplicationCapabilities.RUNNING, "$PRIMARY\n$PEER", mapOf("combination" to combination, "state" to state)), true,
                            if (matches) RunStatus.SUCCESS else RunStatus.NOT_MATCHED)
                    }
                }
            }
            check(report.getJSONArray("cases").length() == report.getInt("expectedCaseCount"))
            report.put("runtimeAfter", JSONObject(Wire.json.encodeToString(identity()))).put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("error", error.stackTraceToString())
        } finally {
            // A failed/unknown submission or unobserved terminal may still own system work.
            // Do not retry, terminate a target, unload a binding, or claim cleanup completed.
            if (uncertainSubmission || pendingExecution != null) cleanupComplete = false
            if (listenerRegistrationAttempted) try { runtime!!.unregisterExecutionListener(listener); listenerRemoved = true }
            catch (error: Throwable) { cleanupComplete = false; failure?.addSuppressed(error); if (failure == null) failure = error; report.put("listenerCleanupError", error.stackTraceToString()) }
            report.put("listenerRegistrationAttempted", listenerRegistrationAttempted).put("listenerRemoved", listenerRemoved).put("cleanupComplete", cleanupComplete)
                .put("pendingExecution", pendingExecution ?: JSONObject.NULL).put("uncertainSubmission", uncertainSubmission)
            if (failure != null) report.put("status", "failed")
            try { save() } catch (error: Throwable) {
                failure?.addSuppressed(error)
                if (failure == null) failure = error
                report.put("status", "failed").put("evidenceWriteError", error.stackTraceToString())
                // Storage failure is a failed test even if the internal fallback succeeds.
                // A separate file preserves any previously durable external report.
                try {
                    writeReport(File(runner.targetContext.filesDir, "application-system-$runId-failure.json"))
                } catch (fallback: Throwable) {
                    error.addSuppressed(fallback)
                    report.put("fallbackWriteError", fallback.stackTraceToString())
                    reportFile = null
                }
            }
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", "HUKORI_APPLICATION_SYSTEM ${report.getString("status")} ${reportFile?.absolutePath ?: "no-durable-report"}")
                putBoolean("cleanupComplete", cleanupComplete)
                putBoolean("evidenceSaved", reportFile != null)
                // When both storage locations fail, the host still receives an explicit failure.
                if (failure != null) putString("failure", failure!!.stackTraceToString().take(16384))
            })
        }
    }
}
