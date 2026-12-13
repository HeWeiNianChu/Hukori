package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.telecom.Connection
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telephony.SubscriptionManager
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/** Telecom state commits in its actual local service loader; no PHONE_STATE or status polling. */
internal class CallEventSources(private val context: Context, private val systemLoader: ClassLoader,
    private val install: (Executable, String, SystemEventSources.Observer) -> AutoCloseable,
    private val enqueue: (() -> Unit) -> Unit, private val emit: (TriggerEvent, Long) -> Unit,
    private val problem: (String?) -> Unit,
    private val lookupService: () -> IBinder? = {
        Class.forName("android.os.ServiceManager").getDeclaredMethod("checkService", String::class.java)
            .invoke(null, Context.TELECOM_SERVICE) as? IBinder
    },
    private val readinessMethod: () -> Method = {
        TelecomReadiness.resolve(SystemSourceMethods(systemLoader))
    },
    private val sourceMethods: (ClassLoader) -> TelephonySourceMethods = {
        TelephonySourceMethods(it, File("/data/system/hukori/device/telecom-dex-cache"))
    }) : AutoCloseable {
    private val readiness = SourceResources()
    private var source: SourceResources? = null
    private var binder: IBinder? = null
    private var plan: TriggerRouter.Plan? = null
    private var user = -1
    @Volatile private var closed = false
    @Volatile private var bound = false
    private var started = false
    private val lifecycleLock = Any()
    private val controller = CallEventController()
    private val identities = BoundedIdentityLedger<String>(256) { id -> apply(controller.remove(id)); metadata.remove(id) }
    private val metadata = java.util.concurrent.ConcurrentHashMap<String, Metadata>()
    private val ids = AtomicLong()
    private val session = java.util.UUID.randomUUID().toString()
    private val alarm = ScreenDeadlineAlarm(context, "call") { problem("通话计时调度失败：${it.javaClass.simpleName}") }
    private data class Resolved(val carrier: Boolean, val sub: Int?, val slot: Int?)
    private class Metadata(val handle: PhoneAccountHandle?, val registrar: Any, val account: Method,
        val subId: Method, val sim: Boolean?) { var resolved: Resolved? = null }
    private data class Delivery(val value: CallEventController.Emission, val metadata: Metadata, val epoch: Long)
    private val output = BoundedEventWorker<Delivery>("hukori-call-metadata", 256, 2L * 1024 * 1024, { item ->
        val meta = item.metadata
        val handle = meta.handle
        if (closed || item.epoch != controller.epoch()) return@BoundedEventWorker
        val resolved = meta.resolved ?: run {
            val carrier = meta.sim == true || handle?.let { meta.account.invoke(meta.registrar, it) as? PhoneAccount }
                ?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) == true
            val sub = if (carrier) handle?.let { runCatching { meta.subId.invoke(meta.registrar, it) as Int }.getOrNull()?.takeIf { it in 0 until Int.MAX_VALUE } } else null
            Resolved(carrier, sub, sub?.let { hukoriSubscriptionSlotIndex(it).takeIf { it >= 0 } }).also { meta.resolved = it }
        }
        if (!resolved.carrier) return@BoundedEventWorker
        if (!closed && item.epoch == controller.epoch()) emit(item.value.event.copy(values = item.value.event.values + mapOf(
            "sourceEpoch" to JsonPrimitive("$session:${item.epoch}"),
            "subscriptionId" to (resolved.sub?.let(::JsonPrimitive) ?: JsonNull), "slotIndex" to (resolved.slot?.let(::JsonPrimitive) ?: JsonNull))), item.value.revision)
    }, { problem("电话事件处理失败：${it.javaClass.simpleName}") })

    fun start() {
        check(!closed) { "call_source_closed" }
        if (started) { if (!bound) connect(); return }
        val method = readinessMethod()
        readiness.handles += install(method, "telecom-ready", readiness.observer(object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error == null) enqueue { if (!closed) connect() }
            }
        }))
        connect()
        started = true
    }
    fun update(userId: Int, next: TriggerRouter.Plan) = synchronized(lifecycleLock) {
        if (user != userId) { identities.clear(); metadata.clear() }
        user = userId; plan = next
        apply(controller.update(userId, next))
        val keep = controller.callIds()
        identities.retainValues(keep); metadata.keys.retainAll(keep)
    }
    private fun connect() {
        val next = lookupService()
        if (next == null) { problem("电话服务尚未就绪，等待系统服务连接通知"); return }
        check(next is Binder) { "telecom_service_not_local" }
        if (next === binder && source != null) return
        synchronized(lifecycleLock) { bound = false }
        source?.close(); source = null; binder = null
        synchronized(lifecycleLock) {
            apply(controller.invalidate()); identities.clear(); metadata.clear()
            plan?.let { apply(controller.update(user, it)) }
        }
        val local = next.queryLocalInterface("com.android.internal.telecom.ITelecomService") ?: next
        val loader = requireNotNull(local.javaClass.classLoader) { "telecom_loader_missing" }
        val prepared = sourceMethods(loader)
        val binding = prepared.prepare { Binding(prepared) }
        val resources = SourceResources().also { source = it }
        try { bind(binding, resources); binder = next; bound = true; problem(null) }
        catch (error: Throwable) { runCatching { resources.close() }.onFailure(error::addSuppressed); throw error }
    }

    private class Binding(private val methods: TelephonySourceMethods) {
        val call = methods.type("com.android.server.telecom.Call")
        val manager = methods.type("com.android.server.telecom.CallsManager")
        private val standardRegistrar = methods.optionalType("com.android.server.telecom.PhoneAccountRegistrar")
        private val renamed = standardRegistrar == null
        val registrar = standardRegistrar ?: methods.type("com.android.server.telecom.za")
        private val void = Void.TYPE
        private val int = Int::class.javaPrimitiveType!!
        private val bool = Boolean::class.javaPrimitiveType!!
        private fun method(owner: Class<*>, standard: String, alias: String, result: Class<*>,
            parameters: List<Class<*>>, vararg anchors: String) = if (renamed)
            methods.anchored(owner, alias, result, parameters, anchors.toList())
            else methods.method(owner, standard, result, *parameters.toTypedArray())
        val setState = method(call, "setState", "H5", bool, listOf(int, String::class.java), "setState %s -> %s", "SET_ACTIVE", "SET_DIALING")
        val addCall = method(manager, "addCall", "c0", void, listOf(call), "addCall(%s)")
        val removeCall = method(manager, "removeCall", "C3", void, listOf(call), "removeCall(%s)")
        val disconnect = method(manager, "markCallAsDisconnected", "L2", void, listOf(call, DisconnectCause::class.java),
            "markCallAsDisconnected: call=%s; disconnectCause=%s")
        val destroy = method(call, "destroy", "F", void, emptyList(), "DESTROYED")
        val log = method(methods.type("com.android.server.telecom.CallLogManager"), "logCall", "j", void, listOf(call, int,
            methods.type(if (renamed) "com.android.server.telecom.j2" else "com.android.server.telecom.CallLogManager\$LogCallCompletedListener"),
            methods.type(if (renamed) "com.android.server.telecom.callfiltering.i" else "com.android.server.telecom.callfiltering.CallFilteringResult")), "LOG_CALL")
        val constructors = methods.constructors(call) { p ->
            if (renamed) return@constructors p == listOf("java.lang.String", "android.content.Context", manager.name,
                "t6.a", "com.android.server.telecom.ConnectionServiceRepository", "com.android.server.telecom.db", "android.net.Uri", "java.util.List",
                "android.telecom.PhoneAccountHandle", "android.telecom.PhoneAccountHandle", "int", "boolean", "boolean",
                "com.android.server.telecom.z5", "com.android.server.telecom.rd",
                "com.android.internal.hidden_from_bootclasspath.com.android.server.telecom.flags.FeatureFlags")
            val prefix = listOf("java.lang.String", "android.content.Context", manager.name, "com.android.server.telecom.TelecomSystem\$SyncRoot",
                "com.android.server.telecom.ConnectionServiceRepository", "com.android.server.telecom.PhoneNumberUtilsAdapter", "android.net.Uri")
            val middle = listOf("android.telecom.GatewayInfo", "android.telecom.PhoneAccountHandle", "android.telecom.PhoneAccountHandle", "int", "boolean", "boolean")
            val rest = p.drop(prefix.size).let { if (it.firstOrNull() == "java.util.List") it.drop(1) else it }
            p.take(prefix.size) == prefix && rest.take(middle.size) == middle &&
                rest.drop(middle.size).let { tail ->
                    val adjusted = if (tail.take(2) == listOf("long", "long")) tail.drop(2) else tail
                    adjusted == listOf("com.android.server.telecom.ClockProxy") ||
                        adjusted.take(2) == listOf("com.android.server.telecom.ClockProxy", "com.android.server.telecom.ui.ToastFactory") &&
                        adjusted.drop(2) in listOf(emptyList(), listOf("com.android.server.telecom.flags.FeatureFlags"),
                            listOf("com.android.internal.hidden_from_bootclasspath.com.android.server.telecom.flags.FeatureFlags"))
                }
        }
        private fun field(standard: String, alias: String, type: String) = methods.field(call, if (renamed) alias else standard, type)
        val state = field("mState", "T", "int")
        val direction = field("mCallDirection", "D", "int")
        val handle = field("mHandle", "X", "android.net.Uri")
        val accountHandle = field("mTargetPhoneAccountHandle", "O", "android.telecom.PhoneAccountHandle")
        val connectWall = field("mConnectTimeMillis", "I", "long")
        val connectElapsed = field("mConnectElapsedTimeMillis", "J", "long")
        val creationWall = field("mCreationTimeMillis", "G", "long")
        val cause = field("mDisconnectCause", "o0", "android.telecom.DisconnectCause")
        val callsManager = field("mCallsManager", "N0", manager.name)
        val phoneRegistrar = methods.field(manager, if (renamed) "H" else "mPhoneAccountRegistrar", registrar.name)
        val selfManaged = field("mIsSelfManaged", "g1", "boolean")
        val properties = field("mConnectionProperties", "z0", "int")
        val conference = field("mIsConference", "B0", "boolean")
        val sim = try { field("mIsSimCall", "O1", "boolean") } catch (_: NoSuchFieldException) { null }
        val account = method(registrar, "getPhoneAccountUnchecked", "z", PhoneAccount::class.java, listOf(PhoneAccountHandle::class.java))
        val subId = method(registrar, "getSubscriptionIdForPhoneAccount", "L", int, listOf(PhoneAccountHandle::class.java))
    }
    private fun bind(binding: Binding, resources: SourceResources) {
        fun hook(member: Executable, observer: SystemEventSources.Observer) {
            // Keep weak identity/session/metadata publication atomic with plan replacement.
            // The original method and all Binder work run outside this lock.
            val serialized = object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? = synchronized(lifecycleLock) {
                    if (closed || !bound) null else observer.before(receiver, args)
                }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) = synchronized(lifecycleLock) {
                    if (closed || !bound) observer.cancelled(state) else observer.after(receiver, args, state, result, error)
                }
                override fun cancelled(state: Any?) = synchronized(lifecycleLock) { observer.cancelled(state) }
            }
            resources.handles += install(member, "telecom:${member.name}:${ids.incrementAndGet()}", resources.observer(serialized))
        }
        fun snapshot(call: Any): CallEventController.Snapshot? {
            val id = identities[call] ?: return null
            if (binding.selfManaged.getBoolean(call) || binding.properties.getInt(call) and Connection.PROPERTY_IS_EXTERNAL_CALL != 0 || binding.conference.getBoolean(call)) {
                identities.remove(call); apply(controller.remove(id)); metadata.remove(id)
                return null
            }
            val registrar = binding.phoneRegistrar.get(requireNotNull(binding.callsManager.get(call))) ?: return null
            val handle = binding.accountHandle.get(call) as? PhoneAccountHandle
            val sim = binding.sim?.getBoolean(call)
            metadata.compute(id) { _, previous ->
                if (previous != null && previous.handle == handle && previous.registrar === registrar && previous.sim == sim) previous
                else Metadata(handle, registrar, binding.account, binding.subId, sim)
            }
            return CallEventController.Snapshot(id, binding.state.getInt(call), when (binding.direction.getInt(call)) { 1 -> "OUTGOING"; 2 -> "INCOMING"; else -> null },
                (binding.handle.get(call) as? Uri)?.schemeSpecificPart?.takeIf { it.length <= 1024 }, binding.creationWall.getLong(call).takeIf { it > 0 },
                binding.connectWall.getLong(call).takeIf { it > 0 }, binding.connectElapsed.getLong(call).takeIf { it > 0 },
                SystemClock.elapsedRealtime(), System.currentTimeMillis(), (binding.cause.get(call) as? DisconnectCause)?.code)
        }
        data class ConstructorFrame(val receiver: Any, val fence: CallEventController.Fence,
            val previous: ConstructorFrame?, val outer: Boolean)
        val construction = ThreadLocal<ConstructorFrame>()
        binding.constructors.forEach { constructor -> hook(constructor, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                if (!bound || closed || receiver == null) return null
                val previous = construction.get()
                val outer = generateSequence(previous) { it.previous }.none { it.receiver === receiver }
                return ConstructorFrame(receiver, controller.fence(), previous, outer).also(construction::set)
            }
            private fun leave(state: Any?) {
                val frame = state as? ConstructorFrame ?: return
                if (frame.previous == null) construction.remove() else construction.set(frame.previous)
            }
            override fun cancelled(state: Any?) { leave(state) }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                try {
                    val frame = state as? ConstructorFrame ?: return
                    if (!frame.outer || receiver == null || error != null || frame.fence.owners.isEmpty()) return
                    val id = "$session:${ids.incrementAndGet()}"
                    identities.put(receiver, id)
                    val value = snapshot(receiver) ?: run { identities.remove(receiver); return }
                    val directionIndex = constructor.parameterTypes.indexOfFirst { it == Int::class.javaPrimitiveType }
                    val restored = constructor.parameterTypes.any { it == Long::class.javaPrimitiveType } || value.connectedElapsed != null ||
                        value.direction == null || args.getOrNull(directionIndex + 1) == true
                    apply(controller.created(frame.fence, value, restored))
                    if (!controller.contains(id)) { identities.remove(receiver); metadata.remove(id) }
                } finally { leave(state) }
            }
        }) }
        hook(binding.setState, object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (receiver != null && error == null && result == true) snapshot(receiver)?.let { value ->
                    if (value.state == args[0]) apply(controller.changed(value))
                }
            }
        })
        hook(binding.addCall, object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error == null) args[0]?.let(::snapshot)?.let { apply(controller.changed(it, admitted = true)) }
            }
        })
        hook(binding.disconnect, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                args[0]?.let { identities[it] }?.let { apply(controller.disconnected(it, SystemClock.elapsedRealtime(), System.currentTimeMillis())) }
                return null
            }
        })
        hook(binding.log, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                (args[1] as? Int)?.let { type -> args[0]?.let(::snapshot)?.let { apply(controller.classified(it, type)) } }
                return null
            }
        })
        fun removed(value: Any?) { value?.let { identities.remove(it) }?.let { id -> apply(controller.remove(id, completed = true)); metadata.remove(id) } }
        hook(binding.removeCall, object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) { if (error == null) removed(args[0]) }
        })
        hook(binding.destroy, object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) { if (error == null) removed(receiver) }
        })
    }
    private fun apply(effects: CallEventController.Effects) {
        effects.events.forEach { value ->
            val id = (value.event.values["callId"] as JsonPrimitive).content
            metadata[id]?.let { if (!output.offer(Delivery(value, it, value.epoch), 8192)) problem("电话事件队列已满") }
        }
        alarm.replaceCurrent(controller::deadline) { synchronized(lifecycleLock) {
            if (!closed) apply(controller.reached(SystemClock.elapsedRealtime(), System.currentTimeMillis()))
        } }
    }
    fun idle() = output.idle()
    fun accepts(event: TriggerEvent) = !closed && bound && event.values["sourceEpoch"] == JsonPrimitive("$session:${controller.epoch()}")
    fun ready() = started && !closed
    override fun close() {
        synchronized(lifecycleLock) {
            closed = true; bound = false; started = false; controller.invalidate(); identities.clear(); metadata.clear()
        }
        SourceResources.closeAll(readiness, source ?: AutoCloseable {}, alarm, output,
            AutoCloseable { check(output.awaitClosed(2000)) { "call_event_worker_busy" } })
        source = null; binder = null; plan = null
    }
}

/** Both supplied loader layouts publish telecom before this callback returns. No SDK selector. */
internal object TelecomReadiness {
    val variants = listOf("TelecomServiceConnection", "LoaderServiceConnection").map { name ->
        SystemMethodDescriptor("com.android.server.telecom.TelecomLoaderService\$$name", "onServiceConnected",
            listOf("android.content.ComponentName", "android.os.IBinder"), "void")
    }
    fun resolve(methods: SystemSourceMethods): Method =
        methods.serviceVariant("telecom.ready/2", variants, listOf("telecom"))
}
