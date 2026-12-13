package com.hewei.hukori.ipc

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises the production Hub across the kernel Binder boundary, in an independent test APK. */
class PeerIpcInstrumentation : Instrumentation() {
    companion object { const val CONTROL = "com.hewei.hukori.ipc.PeerFixture" }
    private val bindings = mutableListOf<ServiceConnection>()
    private val completed = AtomicReference<CountDownLatch?>()
    private val calls = Collections.synchronizedList(mutableListOf<JSONObject>())
    private val checks = mutableListOf<String>()

    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    private fun bind(type: Class<out PeerFixtureClientService>): IBinder {
        val ready = CountDownLatch(1)
        val binder = AtomicReference<IBinder?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { binder.set(service); ready.countDown() }
            override fun onServiceDisconnected(name: ComponentName) = Unit
            override fun onNullBinding(name: ComponentName) { ready.countDown() }
        }
        check(targetContext.bindService(Intent(targetContext, type), connection, Context.BIND_AUTO_CREATE))
        bindings += connection
        check(ready.await(10, TimeUnit.SECONDS)) { "fixture bind timeout" }
        return requireNotNull(binder.get())
    }

    private fun request(client: IBinder, command: String, args: Bundle = Bundle(), allowError: Boolean = false): Bundle {
        val input = Parcel.obtain(); val output = Parcel.obtain()
        try {
            input.writeInterfaceToken(CONTROL); input.writeString(command); input.writeBundle(args)
            check(client.transact(IBinder.FIRST_CALL_TRANSACTION, input, output, 0))
            output.readException()
            return requireNotNull(output.readBundle(javaClass.classLoader)).also {
                check(allowError || !it.containsKey("error")) { "$command: ${it.getString("error")}" }
            }
        } finally { input.recycle(); output.recycle() }
    }

    private fun oneway(client: IBinder, command: String, args: Bundle = Bundle()) {
        val latch = CountDownLatch(1)
        check(completed.compareAndSet(null, latch))
        try {
            request(client, command, args)
            check(latch.await(5, TimeUnit.SECONDS)) { "$command callback timeout" }
        } finally { completed.set(null) }
    }

    override fun onStart() {
        val report = JSONObject().put("scope", "owned APK / remote Binder; no real system hooks, rules, SMS, images or screen content")
        Thread.setDefaultUncaughtExceptionHandler { _, failure ->
            runCatching { File(targetContext.filesDir, "peer-instrumentation-failure.txt").writeText(android.util.Log.getStackTraceString(failure)) }
            runCatching { finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", failure.toString()) }) }
            Process.killProcess(Process.myPid())
        }
        var hub: HookPeerHub? = null
        var failure: Throwable? = null
        try {
            check(targetContext.packageName == "com.hewei.hukori.ipc.peercheck")
            val received = Collections.synchronizedList(mutableListOf<P.Events>())
            val screens = AtomicInteger()
            val identity = AtomicReference<HookPeerIdentity>()
            val broker = object : ScreenPeerBroker {
                override fun attach(identity: HookPeerIdentity, peer: IHukoriScreenPeer) = Unit
                override fun changed(identity: HookPeerIdentity, displayId: Int, windowId: Int, sourceId: String?, text: String?) {
                    check(displayId == 1 && windowId == 23 && sourceId == "owned-node" && text == "owned-text")
                    screens.incrementAndGet()
                }
                override fun detach(identity: HookPeerIdentity) = Unit
            }
            var fixtureProcess=ScreenshotNativeEvents.SYSTEM_UI
            val runtime = HookPeerHub({
                HookPeerIdentity(Binder.getCallingUid(), Binder.getCallingPid(), 0, fixtureProcess,
                    setOf(ScreenshotNativeEvents.SYSTEM_UI)).also(identity::set)
            }, { _, bytes -> received += P.Events.parseFrom(bytes) }, screen = broker)
            hub = runtime
            fun owner(id: String, provider: String) = HookPlanOwner(id, 7,
                HookSpec(packageName = ScreenshotNativeEvents.SYSTEM_UI, processName = ScreenshotNativeEvents.SYSTEM_UI,
                    className = "owned.Fixture", methodName = "event", returnType = "void"), provider,
                screenshotRequested = provider == ScreenshotTriggers.ID, screenshotSaved = provider == ScreenshotTriggers.ID)
            val shot = owner("owned-shot", ScreenshotTriggers.ID)
            val auth = owner("owned-auth", Providers.AUTHENTICATION)
            val method = owner("owned-method", "")
            runtime.publish(7, 0, listOf(shot, auth, method))
            val bootstrap = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                    data.enforceInterface(CONTROL)
                    val channel = runtime.connect(requireNotNull(data.readStrongBinder()))
                    val forwarding = object : Binder() {
                        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                            val async = flags and FLAG_ONEWAY != 0
                            val row = JSONObject().put("code", code).put("oneway", async)
                                .put("uid", getCallingUid()).put("pid", getCallingPid())
                            try { return channel.asBinder().transact(code, data, reply, flags) }
                            catch (error: Throwable) { row.put("error", error.toString()); if (!async) throw error; return true }
                            finally { if (async) { calls += row; completed.get()?.countDown() } }
                        }
                    }
                    requireNotNull(reply).writeNoException(); reply.writeStrongBinder(forwarding)
                    return true
                }
            }
            val client = bind(PeerFixtureClientService::class.java)
            val connected = request(client, "connect", Bundle().apply { putBinder("bootstrap", bootstrap) })
            report.put("hostPid", Process.myPid()).put("peerPid", connected.getInt("pid")).put("peerUid", connected.getInt("uid"))
            check(connected.getInt("pid") != Process.myPid())
            check(identity.get().pid == connected.getInt("pid") && identity.get().uid == connected.getInt("uid"))
            checks += "synchronous_connection_binds_real_uid_pid_and_lifetime"
            fun negotiate(version: Int) {
                val q = P.Request.newBuilder().setVersion(1).setOperation("hook-plan:$version").build().toByteArray()
                val plan = request(client, "plan", Bundle().apply { putByteArray("request", q) })
                check(P.HookPlan.parseFrom(plan.getByteArray("plan")).ownersCount == 3)
            }
            fun reportError(message: String, caller: IBinder = client) = oneway(caller, "report", Bundle().apply {
                putStringArray("ids", arrayOf(shot.id)); putStringArray("messages", arrayOf(message))
            })
            val key = "${ScreenshotNativeEvents.SYSTEM_UI}:${ScreenshotTriggers.ID}"
            negotiate(Protocol.RUNTIME_VERSION)
            reportError("")
            check(calls.single().getInt("pid") == 0 && calls.single().getInt("uid") == identity.get().uid)
            checks += "kernel_oneway_pid_is_zero_uid_is_preserved"
            check(key !in runtime.diagnostics()) { "ready report rejected: ${runtime.diagnostics()}, rejected=${runtime.rejected.get()}" }
            checks += "screenshot_ready_report_received"
            reportError("owned preparation failure")
            check(runtime.diagnostics()[key] == "owned preparation failure")
            reportError(""); check(key !in runtime.diagnostics())
            checks += "concrete_preparation_error_and_recovery_received"
            oneway(client, "report", Bundle().apply {
                putStringArray("ids", arrayOf(auth.id, method.id))
                putStringArray("messages", arrayOf("owned authentication failure", "owned method failure"))
            })
            check(runtime.diagnostics()["${identity.get().process}:${auth.provider}"] == "owned authentication failure")
            check(runtime.diagnostics()["${identity.get().process}:${method.id}"] == "owned method failure")
            reportError(""); check(runtime.diagnostics().isEmpty())
            checks += "authentication_and_method_preparation_errors_received"
            negotiate(ScreenshotTriggers.MIN_RUNTIME_VERSION - 1)
            reportError(""); check(key in runtime.diagnostics())
            negotiate(Protocol.RUNTIME_VERSION)
            reportError(""); check(key !in runtime.diagnostics())
            checks += "minimum_protocol_still_enforced"
            fun event(owner: HookPlanOwner, body: TriggerEvent? = null, revision: Long = owner.revision): ByteArray {
                val e = P.Event.newBuilder().setRuleId(owner.id).setRevision(revision).setUserId(0)
                    .setPackageName(owner.spec.packageName).setProcessName(owner.spec.processName)
                    .setMethod(owner.spec.methodName).setPhase(owner.spec.phase.ordinal)
                body?.let { e.triggerEvent = ByteString.copyFromUtf8(Wire.json.encodeToString(it)) }
                return P.Events.newBuilder().addEvents(e).build().toByteArray()
            }
            fun submit(bytes: ByteArray, caller: IBinder = client) = oneway(caller, "submit", Bundle().apply { putByteArray("events", bytes) })
            for (stage in listOf("REQUESTED", "SAVED")) {
                submit(event(shot, TriggerEvent(provider = ScreenshotTriggers.ID, userId = 0, values = mapOf(
                    "stage" to JsonPrimitive(stage), "screenshotType" to JsonPrimitive("FULL"),
                    "screenshotUri" to if (stage == "SAVED") JsonPrimitive("content://owned/1") else JsonNull))))
                check(received.size == if (stage == "REQUESTED") 1 else 2)
                checks += "screenshot_${stage.lowercase()}_received"
            }
            for ((index, type) in listOf("PIN", "PASSWORD", "PATTERN").withIndex()) {
                submit(event(auth, TriggerEvent(provider = Providers.AUTHENTICATION, userId = 0,
                    values = mapOf("method" to JsonPrimitive(type)))))
                check(received.size == 3 + index)
                checks += "authentication_${type.lowercase()}_received"
            }
            submit(event(method)); check(received.size == 6)
            checks += "ordinary_method_event_received"
            val rejectedBefore = runtime.rejected.get()
            submit(event(method, revision = 6)); check(received.size == 6 && runtime.rejected.get() == rejectedBefore + 1)
            checks += "stale_owner_revision_rejected"
            oneway(client, "screen"); check(screens.get() == 1)
            checks += "screen_change_reaches_existing_broker"
            oneway(client, "protocolAsOneway")
            check(calls.last().optString("error").contains("peer_session_closed"))
            checks += "synchronous_method_sent_as_oneway_is_rejected"
            val local = IHukoriHookPeer.Stub.asInterface(connected.getBinder("peer"))
            check(runCatching { local.protocolVersion }.isFailure)
            checks += "other_pid_cannot_use_synchronous_session_methods"
            val foreign = bind(ForeignPeerFixtureClientService::class.java)
            val adopted = request(foreign, "adopt", Bundle().apply { putBinder("peer", connected.getBinder("peer")) })
            check(adopted.getInt("uid") != identity.get().uid)
            report.put("foreignUid", adopted.getInt("uid"))
            check(request(foreign, "protocol", allowError = true).getString("error").orEmpty().contains("peer_session_closed"))
            val foreignRejected = runtime.rejected.get()
            reportError("forged error", foreign)
            submit(event(method), foreign)
            oneway(foreign, "screen")
            check(runtime.rejected.get() == foreignRejected + 2 && received.size == 6 && screens.get() == 1)
            check(key !in runtime.diagnostics())
            checks += "foreign_uid_rejected_for_reports_events_screen_and_sync_calls"
            val nextShot = shot.copy(id = "owned-shot-8", revision = 8)
            runtime.publish(8, 0, listOf(nextShot, auth, method))
            reportError(""); check(key in runtime.diagnostics())
            negotiate(Protocol.RUNTIME_VERSION)
            oneway(client, "report", Bundle().apply {
                putStringArray("ids", arrayOf(nextShot.id)); putStringArray("messages", arrayOf(""))
            })
            check(key !in runtime.diagnostics())
            checks += "new_plan_requires_readiness_from_current_owner"
            request(client, "close")
            check(runtime.activeSessions == 0)
            val retiredRejected = runtime.rejected.get()
            reportError(""); submit(event(method))
            check(runtime.rejected.get() == retiredRejected + 2 && received.size == 6 && key in runtime.diagnostics())
            oneway(client, "screen"); check(screens.get() == 1)
            check(calls.last().optString("error").contains("peer_session_closed"))
            check(request(client, "protocol", allowError = true).getString("error").orEmpty().contains("peer_session_closed"))
            checks += "retired_session_rejects_readiness_events_screen_and_sync_calls"
            // Same real Binder UID/PID transport, projected as the declared screenshot child.
            // Keep foreground-user normalization limited to native screenshot owners.
            fixtureProcess=ScreenshotNativeEvents.SYSTEM_UI_SCREENSHOT
            val childShot=shot.copy(id="owned-child-shot-10",revision=10,spec=shot.spec.copy(processName=fixtureProcess))
            val childMethod=method.copy(spec=method.spec.copy(processName=fixtureProcess))
            runtime.publish(10,10,listOf(childShot,childMethod,auth))
            val childKey="$fixtureProcess:${ScreenshotTriggers.ID}"
            check(childKey in runtime.diagnostics())
            request(client,"connect",Bundle().apply { putBinder("bootstrap",bootstrap) })
            val childPlan=P.HookPlan.parseFrom(request(client,"plan",Bundle().apply {
                putByteArray("request",P.Request.newBuilder().setVersion(1).setOperation("hook-plan:${Protocol.RUNTIME_VERSION}").build().toByteArray())
            }).getByteArray("plan"))
            check(childPlan.userId==10 && childPlan.ownersList.map{it.id}==listOf(childShot.id))
            oneway(client,"report",Bundle().apply { putStringArray("ids",arrayOf(childShot.id));putStringArray("messages",arrayOf("")) })
            check(childKey !in runtime.diagnostics())
            val childBody=TriggerEvent(provider=ScreenshotTriggers.ID,userId=10,values=mapOf("stage" to JsonPrimitive("SAVED"),
                "screenshotType" to JsonPrimitive("FULL"),"screenshotUri" to JsonPrimitive("content://owned/child")))
            val childEvent=P.Events.parseFrom(event(childShot,childBody)).toBuilder()
                .setEvents(0,P.Events.parseFrom(event(childShot,childBody)).getEvents(0).toBuilder().setUserId(10)).build().toByteArray()
            submit(childEvent);check(received.size==7)
            submit(event(childShot,childBody));check(received.size==7)
            submit(event(childMethod));check(received.size==7)
            request(client,"close");check(childKey in runtime.diagnostics())
            checks += "screenshot_child_plan_readiness_saved_active_user_and_method_isolation"
            check(calls.all { it.getInt("pid") == 0 })
        } catch (error: Throwable) { failure = error }
        finally {
            bindings.asReversed().forEach { runCatching { targetContext.unbindService(it) } }
            bindings.clear()
            hub?.let {
                try { it.close(); check(it.activeSessions == 0 && it.awaitClosed(2000)); checks += "hub_sessions_and_notification_worker_closed" }
                catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
            }
            report.put("passed", failure == null).put("checks", JSONArray(checks)).put("transactions", JSONArray(calls))
            failure?.let { report.put("error", android.util.Log.getStackTraceString(it)) }
            runCatching { File(targetContext.filesDir, "peer-ipc-result.json").writeText(report.toString(2)) }
        }
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", "HUKORI_PEER_IPC=$report") })
    }
}
