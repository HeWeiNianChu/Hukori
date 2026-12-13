@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package com.hewei.hukori.validation

import android.content.*
import android.os.*
import android.telecom.PhoneAccountHandle
import com.hewei.hukori.discovery.*
import com.hewei.hukori.hook.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import dalvik.system.DexClassLoader
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Actual production source bindings/observers/decoder on ART with inert targets and fake Hook
 * installation. Native queries run on fixture DEX only; no critical process or radio is touched. */
object TelephonySourceDeviceChecks {
    class Ready { fun connected(component: ComponentName?, binder: IBinder?) {} }
    private class Hooks {
        data class Hook(val member: Executable, val observer: SystemEventSources.Observer, var closed: Boolean = false)
        val hooks = ArrayList<Hook>()
        var failAfter = Int.MAX_VALUE
        fun install(member: Executable, name: String, observer: SystemEventSources.Observer): AutoCloseable {
            check(hooks.size < failAfter) { "owned-install-failure" }
            val hook = Hook(member, observer).also(hooks::add)
            return AutoCloseable { hook.closed = true }
        }
        fun hook(name: String) = hooks.single { it.member.name == name && !it.closed }
        fun enter(name: String, receiver: Any?, args: Array<Any?>): Pair<Hook, Any?> =
            hook(name).let { it to it.observer.before(receiver, args) }
        fun leave(frame: Pair<Hook, Any?>, receiver: Any?, args: Array<Any?>, result: Any? = null, error: Throwable? = null) =
            frame.first.observer.after(receiver, args, frame.second, result, error)
        fun event(name: String, receiver: Any?, args: Array<Any?> = emptyArray(), body: () -> Any? = { null }): Any? {
            val frame = enter(name, receiver, args)
            var result: Any? = null; var failure: Throwable? = null
            try { result = body(); return result } catch (t: Throwable) { failure = t; throw t }
            finally { leave(frame, receiver, args, result, failure) }
        }
        fun constructed(receiver: Any, args: Array<Any?> = emptyArray()) {
            val hook = hooks.single { it.member is Constructor<*> && !it.closed }
            val frame = hook.observer.before(receiver, args)
            hook.observer.after(receiver, args, frame, null, null)
        }
        fun checkClosed() = check(hooks.all { it.closed }) { "owned hooks still retained" }
    }
    private fun set(target: Any, name: String, value: Any?) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    private fun get(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
    private fun new(loader: ClassLoader, name: String): Any = loader.loadClass(name).getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    private fun loader(context: Context, profile: String): Pair<ClassLoader, File> {
        val original = File(context.filesDir, "telephony-fixtures/$profile.dex")
        check(original.isFile) { "missing owned fixture $original" }
        val input = File(context.codeCacheDir, "telephony-fixture-${profile}-${System.nanoTime()}.dex")
        input.outputStream().use { out -> check(input.setReadOnly()); original.inputStream().use { it.copyTo(out) } }
        val parent = javaClass.classLoader!!
        val child = object : DexClassLoader(input.path, context.codeCacheDir.path, null, parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == "com.android.internal.util.HexDump") throw ClassNotFoundException(name)
                if (name in setOf("com.android.internal.telephony.InboundSmsHandler", "com.android.internal.telephony.InboundSmsTracker",
                        "com.android.internal.telephony.Phone", "com.android.internal.telephony.SubscriptionController", "com.android.internal.telephony.HexDump") ||
                    name.startsWith("com.android.internal.telephony.InboundSmsHandler$") || name.startsWith("com.android.server.telecom.")) {
                    synchronized(this) { return findLoadedClass(name) ?: findClass(name) }
                }
                return super.loadClass(name, resolve)
            }
        }
        return child to input
    }
    private fun methods(context: Context, loader: ClassLoader, input: File, profile: String) =
        TelephonySourceMethods(loader, File(context.codeCacheDir, "telephony-fixture-cache-$profile"),
            sourcePaths = { actual -> check(actual === loader); listOf(input) })

    @JvmStatic fun runOnly(runner: android.app.Instrumentation) {
        val context = runner.targetContext
        check(context.packageName == "com.hewei.hukori.telephony.editorcheck")
        val result = JSONObject(); val passed = JSONArray(); val evidence = JSONObject()
        var success = false
        try { run(context, passed, evidence); success = true }
        catch (error: Throwable) { result.put("error", android.util.Log.getStackTraceString(error)) }
        result.put("success", success).put("passed", passed).put("evidence", evidence)
        File(context.getExternalFilesDir(null), "telephony-sources-result.json").writeText(result.toString(2))
        runner.finish(if (success) android.app.Activity.RESULT_OK else android.app.Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", result.toString(2)) })
    }

    fun run(context: Context, passed: JSONArray, evidence: JSONObject) {
        check(context.packageName == "com.hewei.hukori.telephony.editorcheck")
        org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/telephony/", "Lcom/android/internal/telephony/")
        DexKitNativeLibrary.configure(context.applicationInfo.nativeLibraryDir)
        val profiles = JSONArray()
        for (profile in listOf("legacy", "modern", "vendor")) {
            val (loader, input) = loader(context, profile)
            try {
                val before = SystemClock.elapsedRealtimeNanos()
                sms(context, loader, input, profile, passed)
                profiles.put(JSONObject().put("profile", profile).put("ownedTestElapsedNanos", SystemClock.elapsedRealtimeNanos() - before))
                readiness(context, loader, input, profile, passed)
                if (profile == "modern") calls(context, loader, input, passed)
            } finally { check(input.delete()) }
        }
        evidence.put("ownedSourceProfiles", profiles)
        evidence.put("sourceScope", "Production source bindings, native DexKit fixture queries, observers, GSM decoder and queues. Hook installation and target methods are inert fixtures; no system telephony events or performance claim.")
    }

    private fun pdu(body: String, part: Int = 1, count: Int = 1): ByteArray {
        val header = if (count == 1) byteArrayOf() else byteArrayOf(5, 0, 3, 17, count.toByte(), part.toByte())
        val text = body.toByteArray(Charsets.UTF_16BE)
        return byteArrayOf(0, if (count == 1) 4 else 0x44, 4, 0x91.toByte(), 0x21, 0x43, 0, 8,
            0x62, 0x11, 0x61, 0x21, 0, 0, 0, (header.size + text.size).toByte()) + header + text
    }

    private fun sms(context: Context, loader: ClassLoader, input: File, profile: String, passed: JSONArray) {
        val hooks = Hooks(); val events = LinkedBlockingQueue<TriggerEvent>(); val problems = LinkedBlockingQueue<String>()
        val source = SmsEventSources(context, loader, hooks::install, { event, _ -> events.add(event) },
            { if (it != null) problems.add(it) }, methods(context, loader, input, "sms-$profile"))
        val handler = new(loader, "com.android.internal.telephony.InboundSmsHandler")
        var sequence = 0
        fun receive(text: String, blocked: Boolean = false, multipart: Boolean = false, deliveryFailure: Boolean = false): Any {
            val tracker = new(loader, "com.android.internal.telephony.InboundSmsTracker")
            val pdus = if (multipart) listOf(pdu(text.take(1), 1, 2), pdu(text.drop(1), 2, 2)) else listOf(pdu(text))
            set(tracker, "pdu", pdus.first()); set(tracker, "count", pdus.size); set(tracker, "args", arrayOf((++sequence).toString()))
            var receiver: Any? = null
            hooks.event("processMessagePart", handler, arrayOf(tracker)) {
                if (profile != "modern" && multipart) pdus.forEach { data ->
                    hooks.event("hexStringToByteArray", null, arrayOf("fixture")) { data }
                }
                val constructor = hooks.hooks.single { it.member is Constructor<*> }.member as Constructor<*>
                receiver = constructor.newInstance(handler, tracker)
                hooks.constructed(receiver!!, arrayOf(handler, tracker))
                if (profile == "vendor") hooks.event("getSmsBroadcastReceiver", tracker, arrayOf(handler)) { receiver }
                if (profile == "modern") hooks.event("filterSms", handler,
                    arrayOf(pdus.toTypedArray(), -1, tracker, receiver, true, blocked)) { blocked }
                if (profile == "vendor" && blocked) hooks.event("romDispatchSmsDeliveryIntent", handler,
                    arrayOf(pdus.toTypedArray(), "3gpp", -1, receiver, true, -1, 0L, true))
                if (!blocked || profile == "vendor") {
                    val intent = Intent("android.provider.Telephony.SMS_DELIVER").putExtra("pdus", pdus.toTypedArray()).putExtra("format", "3gpp")
                    val name = if (profile == "legacy") "dispatchIntent" else "sendBroadcast"
                    val args = if (profile == "legacy") arrayOf<Any?>(intent, "", 0, null, receiver, null)
                        else if (profile == "modern") arrayOf<Any?>(intent, "", "", null, receiver, null)
                        else arrayOf<Any?>(intent, "", "", null, receiver, null, emptyList<Int>())
                    val frame = hooks.enter(name, handler, args)
                    hooks.leave(frame, handler, args, error = if (deliveryFailure) IllegalStateException("owned delivery failure") else null)
                    // A second actual callback for the same receiver must not duplicate delivery.
                    if (!deliveryFailure) hooks.event(name, handler, args)
                }
                true
            }
            // Production snapshots must be independent of subsequent target mutation.
            pdus.forEach { it.fill(0) }
            return tracker
        }
        fun take(expected: String, phase: String): TriggerEvent = requireNotNull(events.poll(5, TimeUnit.SECONDS)) {
            "missing $profile $phase: $problems"
        }.also { check(it.values["body"] == JsonPrimitive(expected) && it.values["phase"] == JsonPrimitive(phase)) { it.toString() } }
        try {
            source.update(0, 1, true, true); source.start()
            val tracker = receive("测试短信", multipart = true)
            val pre = take("测试短信", "PREFILTER"); val delivered = take("测试短信", "DELIVERY")
            check(pre.values["smsId"] == delivered.values["smsId"])
            check(delivered.values["partCount"] == JsonPrimitive(2))
            hooks.event("deleteFromRawTable", handler, arrayOf(get(tracker, "where"), get(tracker, "args"), 2))
            receive("测试短信", multipart = true)
            check(take("测试短信", "PREFILTER").values["smsId"] != pre.values["smsId"]); take("测试短信", "DELIVERY")
            receive("被拦截", blocked = true)
            take("被拦截", "PREFILTER")
            receive("交付失败", deliveryFailure = true)
            take("交付失败", "PREFILTER")
            // A later FIFO publication is a barrier for all prior successful admissions.
            receive("末尾")
            take("末尾", "PREFILTER"); take("末尾", "DELIVERY")
            check(events.isEmpty() && problems.isEmpty()) { "unexpected $profile: $events / $problems" }
            passed.put("sms_${profile}_native_preparation_complete_multipart_blocked_failed_delivery_identity_and_snapshot")
        } finally { source.close(); hooks.checkClosed(); check(source.idle()) }
        // A partial Hook install must retain and then close all acquired handles.
        val failedHooks = Hooks().apply { failAfter = 2 }
        val failed = SmsEventSources(context, loader, failedHooks::install, { _, _ -> error("no early publication") }, {},
            methods(context, loader, input, "sms-$profile"))
        try { failed.update(0, 2, true, true); check(runCatching { failed.start() }.isFailure) }
        finally { failed.close(); failedHooks.checkClosed() }
        passed.put("sms_${profile}_partial_install_cleanup_and_closed_worker")
    }

    private fun readiness(context: Context, loader: ClassLoader, input: File, profile: String, passed: JSONArray) {
        val hooks = Hooks(); val pending = java.util.ArrayDeque<() -> Unit>()
        var service: IBinder? = null
        var lookups = 0
        fun resolve() = TelecomReadiness.resolve(SystemSourceMethods(loader,
            SystemDexResolver(File(context.codeCacheDir, "telecom-ready-$profile")), { "owned-unknown-sdk" }) { actual ->
            check(actual === loader); listOf(input)
        })
        val readyMethod = resolve()
        check(readyMethod.declaringClass.simpleName == if (profile == "modern") "LoaderServiceConnection" else "TelecomServiceConnection")
        val receiver = readyMethod.declaringClass.getDeclaredConstructor().newInstance()
        val args = arrayOf<Any?>(ComponentName(context, Ready::class.java), null)
        val source = CallEventSources(context, loader, hooks::install, { pending.addLast(it) },
            { _, _ -> error("no call was created") }, {}, { lookups++; service }, ::resolve,
            { methods(context, it, input, "ready-$profile") })
        fun notifyReady() = hooks.event("onServiceConnected", receiver, args) { readyMethod.invoke(receiver, *args) }
        fun drain() { while (pending.isNotEmpty()) pending.removeFirst().invoke() }
        try {
            source.start()
            check(lookups == 1 && hooks.hooks.size == 1 && source.ready())
            val failed = hooks.enter("onServiceConnected", receiver, args)
            hooks.leave(failed, receiver, args, error = IllegalStateException("owned callback failure"))
            check(pending.isEmpty() && lookups == 1)
            notifyReady(); check(lookups == 1); drain()
            check(lookups == 2 && hooks.hooks.size == 1)
            service = new(loader, "com.android.server.telecom.OwnedTelecomService") as IBinder
            notifyReady(); drain()
            val installed = hooks.hooks.size
            check(installed > 1)
            repeat(3) { notifyReady() }; drain()
            check(hooks.hooks.size == installed)
            val previous = hooks.hooks.drop(1).toList()
            service = new(loader, "com.android.server.telecom.OwnedTelecomService") as IBinder
            notifyReady(); drain()
            check(previous.all { it.closed })
            check(hooks.hooks.count { !it.closed } == installed)
            notifyReady() // Already queued work cannot revive a closed source.
            val inflight = hooks.enter("onServiceConnected", receiver, args)
            val beforeClose = lookups
            source.close()
            drain(); hooks.leave(inflight, receiver, args)
            check(lookups == beforeClose && pending.isEmpty())
        } finally { source.close(); hooks.checkClosed(); check(source.idle()) }
        passed.put("readiness_${profile}_actual_loader_native_query_late_service_duplicates_replacement_and_close")

        // Foreign Binder proxies and plain platform Binders cannot install Telecom call observers.
        val remote = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IBinder::class.java)) { _, _, _ ->
            error("nonlocal service must not be invoked")
        } as IBinder
        for ((name, value) in listOf("nonlocal" to remote, "plain-binder" to Binder())) {
            val badHooks = Hooks()
            val bad = CallEventSources(context, loader, badHooks::install, { it() }, { _, _ -> error("no event") }, {},
                { value }, ::resolve, { actual ->
                    check(name == "plain-binder" && actual !== loader)
                    error("owned_non_telecom_loader")
                })
            try {
                val failure = runCatching { bad.start() }.exceptionOrNull()
                check(failure != null)
                check(if (name == "nonlocal") failure.message == "telecom_service_not_local"
                    else failure.message in setOf("telecom_loader_missing", "owned_non_telecom_loader"))
                check(badHooks.hooks.size == 1)
            } finally { bad.close(); badHooks.checkClosed(); check(bad.idle()) }
        }
        val partialHooks = Hooks().apply { failAfter = 3 }
        val partial = CallEventSources(context, loader, partialHooks::install, { it() }, { _, _ -> error("no event") }, {},
            { new(loader, "com.android.server.telecom.OwnedTelecomService") as IBinder }, ::resolve,
            { methods(context, it, input, "ready-partial-$profile") })
        try {
            check(runCatching { partial.start() }.isFailure)
            check(partialHooks.hooks.drop(1).all { it.closed })
        } finally { partial.close(); partialHooks.checkClosed(); check(partial.idle()) }
        passed.put("readiness_${profile}_nonlocal_invalid_loader_and_partial_install_cleanup")
    }

    private fun calls(context: Context, loader: ClassLoader, input: File, passed: JSONArray) {
        val hooks = Hooks(); val events = LinkedBlockingQueue<TriggerEvent>(); val problems = LinkedBlockingQueue<String>()
        val service = new(loader, "com.android.server.telecom.OwnedTelecomService") as IBinder
        val source = CallEventSources(context, loader, hooks::install, { it() }, { event, _ -> events.add(event) },
            { if (it != null) problems.add(it) }, { service },
            { Ready::class.java.getDeclaredMethod("connected", ComponentName::class.java, IBinder::class.java) },
            { methods(context, it, input, "calls") })
        val router = TriggerRouter()
        val rule = RuleDefinition(id = "owned-calls", name = "owned", hook = null, enabled = true, automatic = true,
            triggers = TelephonyTriggers.definitions.filter { it.trigger!!.provider in TelephonyTriggers.calls }.map {
                TriggerInstance(spec = it.trigger!!.copy(configuration = if (it.trigger!!.provider == TelephonyTriggers.DURATION)
                    mapOf("duration" to JsonPrimitive("1"), "unit" to JsonPrimitive("SECONDS")) else emptyMap()))
            }, actions = emptyList())
        router.replace(listOf(rule), 1)
        val manager = new(loader, "com.android.server.telecom.CallsManager")
        val logger = new(loader, "com.android.server.telecom.CallLogManager")
        fun call(direction: Int): Any {
            val constructor = hooks.hooks.single { it.member is Constructor<*> }.member as Constructor<*>
            val args = arrayOf<Any?>("owned", context, manager, null, null, null, android.net.Uri.parse("tel:1234"), null,
                null, PhoneAccountHandle(ComponentName(context, Ready::class.java), "owned"), direction, false, false, null)
            return constructor.newInstance(*args).also { hooks.constructed(it, args) }
        }
        fun state(call: Any, value: Int) = hooks.event("setState", call, arrayOf(value, "owned")) {
            (hooks.hook("setState").member as Method).invoke(call, value, "owned")
        }
        // An unprivileged fixture UID is subject to AlarmManager's five-second min_futurity.
        // The production system UID is exempt; this test checks one-shot semantics, not latency.
        fun take(provider: String) = requireNotNull(events.poll(if (provider == TelephonyTriggers.DURATION) 12 else 5, TimeUnit.SECONDS)) { "missing $provider: $problems" }
            .also { check(it.provider == provider) { "expected $provider: $it" }; check(source.accepts(it)) }
        try {
            source.update(0, router.plan); source.start()
            val outgoing = call(1)
            state(outgoing, CallEventController.DIALING); take(TelephonyTriggers.DIALING)
            state(outgoing, CallEventController.ANSWERED)
            check(events.isEmpty())
            state(outgoing, CallEventController.ACTIVE); val connection = take(TelephonyTriggers.CONNECTED)
            check(connection.values["connected"] == JsonPrimitive(true))
            state(outgoing, CallEventController.HOLD); state(outgoing, CallEventController.ACTIVE)
            take(TelephonyTriggers.DURATION)
            hooks.event("markCallAsDisconnected", manager, arrayOf(outgoing, android.telecom.DisconnectCause(2)))
            state(outgoing, CallEventController.DISCONNECTED); take(TelephonyTriggers.ENDED)
            hooks.event("removeCall", manager, arrayOf(outgoing))
            val incoming = call(2)
            state(incoming, CallEventController.RINGING); check(events.isEmpty())
            hooks.event("addCall", manager, arrayOf(incoming)); take(TelephonyTriggers.RINGING)
            hooks.event("logCall", logger, arrayOf(incoming, 5, null, null)) // rejected
            hooks.event("logCall", logger, arrayOf(incoming, 3, null, null)) // cannot override rejection
            hooks.event("removeCall", manager, arrayOf(incoming))
            val missed = call(2)
            hooks.event("logCall", logger, arrayOf(missed, 3, null, null)); take(TelephonyTriggers.MISSED)
            hooks.event("logCall", logger, arrayOf(missed, 3, null, null))
            hooks.event("destroy", missed)
            check(events.isEmpty() && problems.isEmpty())
            passed.put("call_source_native_binding_committed_dialing_answered_active_hold_duration_end_admission_missed_and_rejected")

            val delayed = call(1)
            val pending = hooks.enter("setState", delayed, arrayOf(5, "owned"))
            source.close()
            set(delayed, "mState", 5)
            hooks.leave(pending, delayed, arrayOf(5, "owned"), true)
            check(events.isEmpty() && !source.accepts(connection))
            passed.put("call_source_close_rejects_inflight_callback_and_source_epoch")
        } finally { source.close(); hooks.checkClosed(); check(source.idle()) }
    }
}
