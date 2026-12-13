package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import com.hewei.hukori.data.ApplicationDirectory
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.ipc.IHukoriApplicationDirectory
import com.hewei.hukori.ipc.IHukoriDirectoryObserver
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.ipc.ServiceDiscovery
import com.hewei.hukori.model.Wire
import com.hewei.hukori.runtime.InstalledApplicationCatalog
import com.hewei.hukori.store.SearchIndex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.Collections
import java.util.regex.Pattern
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Authenticated public reads only. No rule, system action, module activation or Hook modification. */
object ApplicationDirectorySystemChecks {
    @JvmStatic fun run(runner: Instrumentation, arguments: Bundle) {
        val report = JSONObject().put("status", "not-run").put("source", "authenticated-system-directory")
            .put("boundary", "Public directory reads and client cache; no system effects")
        val cases = JSONArray()
        val calls = JSONArray()
        report.put("cases", cases)
        var output: File? = null
        var directory: ApplicationDirectory? = null
        var connection: ApplicationDirectory.Connection? = null
        val endpoint = AtomicReference<IHukoriApplicationDirectory>()
        var eventReceiver: BroadcastReceiver? = null
        var eventSignal: CompletableDeferred<Long>? = null
        var failure: Throwable? = null
        val endpointClosed = AtomicBoolean()
        var connectionReleased = false
        var cleanupComplete = true
        val reads = AtomicInteger()
        val invalidations = AtomicInteger()
        fun ready(flow: StateFlow<InstalledApplicationCatalog.Snapshot>, modules: Boolean = false) = runBlocking {
            val snapshot = withTimeout(30_000) { flow.first { (it.ready && (!modules || it.modulesReady)) || it.failure != null } }
            snapshot.failure?.let { throw it }
            snapshot
        }
        try {
            val context = runner.targetContext
            check(context.packageName == "com.hewei.hukori")
            check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) { "Formal Release required" }
            check(Build.MODEL == "Pixel 4" && Build.DEVICE == "flame") { "This acceptance is bound to Pixel 4" }
            check(arguments.getString("applicationDirectoryScope") == "readonly-v1")
            val expectedApk = requireNotNull(arguments.getString("expectedApkSha256"))
            val mode = arguments.getString("applicationDirectoryMode")
            require(mode == "inspect" || mode == "verify" || mode == "events")
            require(Pattern.matches("[0-9a-f]{64}", expectedApk))
            val activation = arguments.getString("activationEvidenceSha256")
            val expectedGeneration = arguments.getString("expectedRuntimeGeneration")?.toLong()
            val expectedProtocol = arguments.getString("expectedRuntimeProtocol")?.toInt()
            if (mode != "inspect") {
                require(activation != null && Pattern.matches("[0-9a-f]{64}", activation))
                require(expectedGeneration != null && expectedGeneration > 0)
                require(expectedProtocol != null && expectedProtocol >= Protocol.APPLICATION_DIRECTORY_VERSION)
            } else {
                require(activation == null && expectedGeneration == null && expectedProtocol == null)
            }
            report.put("mode", mode).put("moduleApkIdentityVerified", false)
            val evidence = File(checkNotNull(context.getExternalFilesDir(null)), "application-directory-${UUID.randomUUID()}")
            check(evidence.mkdirs())
            output = File(evidence, "report.json")
            val actualApk = ApplicationDirectoryFailures.sha256(File(context.applicationInfo.sourceDir))
            check(actualApk == expectedApk) { "Installed manager differs from the fixed artifact" }
            val binder = ServiceDiscovery.find(ServiceDiscovery.RUNTIME)
                ?: context.contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"), Protocol.CONNECT, null, null)?.getBinder(Protocol.BINDER)
                ?: error("Runtime unavailable; no automatic activation or retry")
            val remote = IHukoriRuntime.Stub.asInterface(binder)
            if (mode == "inspect") {
                report.put("apkSha256", actualApk).put("protocol", remote.protocolVersion)
                    .put("runtimeBefore", JSONObject(remote.state)).put("status", "inspected")
                    .put("boundary", "Public runtime identity only; loaded APK identity and directory acceptance remain unverified")
                return
            }
            fun identity(): JSONObject {
                check(remote.protocolVersion == expectedProtocol)
                return JSONObject(remote.state).also {
                    check(it.getBoolean("connected") && it.getInt("api") >= 102 &&
                        it.getString("environment") == "system_server" && !it.getBoolean("faulted"))
                    check(it.getLong("runtimeGeneration") == expectedGeneration && it.getString("reloadState") == "RUNNING")
                }
            }
            report.put("apkSha256", actualApk).put("activationEvidenceSha256", activation)
                .put("protocol", expectedProtocol).put("runtimeBefore", identity())
                .put("status", "running")
            save(output, report, calls)
            val countedRuntime = Proxy.newProxyInstance(IHukoriRuntime::class.java.classLoader, arrayOf(IHukoriRuntime::class.java)) { _, method, args ->
                when (method.name) {
                    "getProtocolVersion" -> remote.protocolVersion
                    "asBinder" -> binder
                    "openApplicationDirectory" -> {
                        check(endpoint.get() == null) { "Only one owned directory connection is allowed" }
                        val observer = args!![0] as IHukoriDirectoryObserver
                        val countedObserver = object : IHukoriDirectoryObserver.Stub() {
                            override fun onInvalidated(serial: Long) {
                                invalidations.incrementAndGet()
                                observer.onInvalidated(serial)
                            }
                        }
                        val opened = checkNotNull(remote.openApplicationDirectory(countedObserver))
                        endpoint.set(opened)
                        object : IHukoriApplicationDirectory.Stub() {
                            override fun profiles(): Bundle {
                                reads.incrementAndGet()
                                return opened.profiles()
                            }
                            override fun page(serial: Long, revision: Long, offset: Int, query: String, modules: Boolean): Bundle {
                                reads.incrementAndGet()
                                val start = SystemClock.elapsedRealtimeNanos()
                                val value = opened.page(serial, revision, offset, query, modules)
                                synchronized(calls) {
                                    calls.put(JSONObject().put("serial", serial).put("offset", offset)
                                        .put("revision", value.getLong("revision", -1)).put("query", query)
                                        .put("modules", modules).put("stale", value.getBoolean("stale"))
                                        .put("total", value.getInt("total", -1)).put("rows", value.getStringArray("packages")?.size ?: 0)
                                        .put("elapsedNanos", SystemClock.elapsedRealtimeNanos() - start))
                                }
                                return value
                            }
                            override fun components(serial: Long, revision: Long, pkg: String, kind: Int, offset: Int): Bundle =
                                error("Component access is outside this read-only catalog acceptance")
                            override fun icon(serial: Long, revision: Long, pkg: String): ByteArray =
                                error("Icon access is outside this read-only catalog acceptance")
                            override fun close() {
                                opened.close()
                                endpointClosed.set(true)
                            }
                        }
                    }
                    else -> error("Unexpected read-only runtime call: ${method.name}")
                }
            } as IHukoriRuntime
            val user = Process.myUid() / 100000
            val catalog = ApplicationDirectory(user)
            directory = catalog
            val owned = catalog.connection()
            connection = owned
            owned.activate()
            owned.attach(countedRuntime)
            ready(catalog.snapshots)
            val scope = checkNotNull(catalog.profiles.value)
            val serial = context.getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle())
            check(scope.owner.userId == user && scope.owner.serial == serial)
            val profiles = JSONArray()
            for (profile in scope.profiles) {
                val snapshot = ready(catalog.view(profile, modules = false))
                check(snapshot.entries.all { it.application.userId == profile.userId && it.application.profile == profile.key })
                check(HashSet(packageNames(snapshot)).size == snapshot.entries.size)
                if (profile == scope.owner) check(snapshot.entries.any { it.application.packageName == context.packageName })
                profiles.put(JSONObject().put("userId", profile.userId).put("serial", profile.serial)
                    .put("directory", profile.key.directory).put("revision", snapshot.revision).put("rows", snapshot.entries.size)
                    .put("packages", JSONArray(packageNames(snapshot))))
            }
            report.put("profiles", profiles)
            cases.put(JSONObject().put("case", "authenticated-profile-pages").put("status", "passed"))
            catalog.request(modules = true)
            val warm = ready(catalog.snapshots, modules = true)
            val before = reads.get()
            val eventsBefore = invalidations.get()
            val timings = JSONArray()
            repeat(30) {
                val start = SystemClock.elapsedRealtimeNanos()
                catalog.request(modules = true)
                val current = catalog.view(scope.owner, modules = true).value
                check(current === warm && current.ready && current.modulesReady)
                check(current.search(SearchIndex.fold(context.packageName)).any { it.application.packageName == context.packageName })
                check(current.search("") === current.entries)
                timings.put(SystemClock.elapsedRealtimeNanos() - start)
            }
            check(reads.get() == before && invalidations.get() == eventsBefore) { "Directory changed during the hot-cache sample" }
            cases.put(JSONObject().put("case", "hot-open-search-clear").put("status", "passed").put("rounds", 30)
                .put("directoryReadDelta", reads.get() - before).put("elapsedNanos", timings)
                .put("measurement", "Client API only; not UI latency or all-process Binder/PM enumeration counts"))
            if (mode == "events") {
                val eventPackage = "com.hewei.hukori.applicationsetshewei.editorcheck"
                check(user == 0) { "The owned replacement fixture is installed only for user 0" }
                val eventToken = requireNotNull(arguments.getString("applicationDirectoryEventToken"))
                require(UUID.fromString(eventToken).toString() == eventToken)
                val beforePackages = packageNames(warm)
                check(eventPackage in beforePackages) { "Install the fixed owned fixture before starting the event check" }
                val replaced = CompletableDeferred<Long>()
                eventSignal = replaced
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.action == Intent.ACTION_PACKAGE_REPLACED && intent.data?.schemeSpecificPart == eventPackage) {
                            replaced.complete(SystemClock.elapsedRealtimeNanos())
                        }
                    }
                }
                val filter = IntentFilter(Intent.ACTION_PACKAGE_REPLACED).apply { addDataScheme("package") }
                // Keep the owner before registration so partial registration failures also clean up.
                eventReceiver = receiver
                report.put("eventReceiverReleased", false)
                if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                else @Suppress("DEPRECATION") context.registerReceiver(receiver, filter)
                val invalidationsBefore = invalidations.get()
                val readyNanos = SystemClock.elapsedRealtimeNanos()
                save(output, report, calls)
                runner.sendStatus(0, Bundle().apply {
                    putString("stream", "HUKORI_DIRECTORY_EVENT_READY token=$eventToken\n")
                })
                val eventNanos = AtomicLong()
                val refreshed = runBlocking {
                    withTimeout(240_000) {
                        eventNanos.set(replaced.await())
                        val snapshot = catalog.snapshots.first {
                            it.failure != null || (it.ready && it.modulesReady && it.revision > warm.revision)
                        }
                        snapshot.failure?.let { throw it }
                        snapshot
                    }
                }
                val afterPackages = packageNames(refreshed)
                check(afterPackages == beforePackages) { "Same-APK replacement changed the complete package set" }
                check(refreshed.entries.all { it.application.userId == user && it.application.profile == scope.owner.key })
                check(invalidations.get() > invalidationsBefore) { "No directory invalidation accompanied replacement" }
                cases.put(JSONObject().put("case", "owned-package-replacement").put("status", "passed")
                    .put("token", eventToken).put("package", eventPackage).put("userId", user)
                    .put("profileSerial", scope.owner.serial).put("directory", scope.owner.key.directory)
                    .put("beforeRevision", warm.revision).put("afterRevision", refreshed.revision)
                    .put("beforePackages", JSONArray(beforePackages)).put("afterPackages", JSONArray(afterPackages))
                    .put("invalidations", invalidations.get() - invalidationsBefore)
                    .put("readyNanos", readyNanos).put("replacementBroadcastNanos", eventNanos.get())
                    .put("observedReadyNanos", SystemClock.elapsedRealtimeNanos()))
            }
            report.put("runtimeAfter", identity()).put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("error", ApplicationDirectoryFailures.trace(error))
        } finally {
            // Reject late callbacks before unregistering; each resource has independent cleanup.
            eventSignal?.cancel(null)
            eventReceiver?.let { receiver ->
                try {
                    runner.targetContext.unregisterReceiver(receiver)
                    eventReceiver = null
                    report.put("eventReceiverReleased", true)
                } catch (error: Throwable) {
                    cleanupComplete = false
                    if (failure == null) failure = error else ApplicationDirectoryFailures.suppress(failure!!, error)
                }
            }
            try {
                connection?.release()
                connectionReleased = connection != null
            } catch (error: Throwable) {
                cleanupComplete = false
                if (failure == null) failure = error else ApplicationDirectoryFailures.suppress(failure!!, error)
            }
            // release joins its worker before closing the endpoint. A failed join must remain a
            // cleanup failure; closing the endpoint here would race an unconfirmed in-flight read.
            if (endpoint.get() != null && !endpointClosed.get()) cleanupComplete = false
            try {
                directory?.close()
            } catch (error: Throwable) {
                cleanupComplete = false
                if (failure == null) failure = error else ApplicationDirectoryFailures.suppress(failure!!, error)
            }
            if (!cleanupComplete && failure == null) failure = IllegalStateException("Directory cleanup is incomplete")
            report.put("endpointClosed", endpointClosed.get()).put("connectionReleased", connectionReleased)
                .put("workerJoined", connectionReleased).put("connectionCreated", connection != null)
                .put("cleanupComplete", cleanupComplete).put("directoryReadCount", reads.get()).put("invalidations", invalidations.get())
            failure?.let { report.put("status", "failed").put("error", ApplicationDirectoryFailures.trace(it)) }
            try { save(output, report, calls) } catch (error: Throwable) {
                if (failure == null) failure = error else ApplicationDirectoryFailures.suppress(failure!!, error)
                report.put("status", "failed").put("evidenceWriteError", ApplicationDirectoryFailures.trace(error))
                output = null
            }
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", "HUKORI_APPLICATION_DIRECTORY ${report.getString("status")} file=${output?.absolutePath ?: "none"}\n")
                if (output == null) putString("failure", ApplicationDirectoryFailures.bounded(report.toString()))
            })
        }
    }

    private fun save(output: File?, report: JSONObject, calls: JSONArray) {
        report.put("directoryCalls", synchronized(calls) { JSONArray(calls.toString()) })
        ApplicationDirectoryFailures.write(checkNotNull(output), report.toString(2))
    }

    private fun packageNames(snapshot: InstalledApplicationCatalog.Snapshot): List<String> {
        val names = ArrayList<String>(snapshot.entries.size)
        for (entry in snapshot.entries) names.add(entry.application.packageName)
        Collections.sort(names)
        return names
    }

}
