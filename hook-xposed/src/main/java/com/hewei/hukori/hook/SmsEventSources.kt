package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.os.Bundle
import android.os.UserHandle
import android.provider.Telephony
import android.telephony.SubscriptionManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import java.io.File
import java.lang.reflect.Executable
import java.lang.reflect.Modifier

/** Observes complete PDUs without modifying system trackers, arrays, intents or inbox data. */
internal class SmsEventSources(context: Context, loader: ClassLoader,
    private val install: (Executable, String, SystemEventSources.Observer) -> AutoCloseable,
    private val emit: (TriggerEvent, Long) -> Unit, private val problem: (String?) -> Unit,
    private val methods: TelephonySourceMethods = TelephonySourceMethods(loader, File(context.codeCacheDir, "hukori-sms-dex"))) : AutoCloseable {
    private data class Interest(val user: Int, val revision: Long, val normal: Boolean, val blocked: Boolean)
    private data class Raw(val reception: SmsReceptionLedger.Reception, val phase: String, val pdus: List<ByteArray>,
        val format: String, val sub: Int?, val captured: Long, val interest: Interest, val legacyParts: Int? = null)
    private data class Tracker(val count: Int, val format: String, val port: Int, val sub: Int?, val rawKey: String, val received: Long)
    private class Frame(val handler: Any, val tracker: Any, val info: Tracker, val interest: Interest) {
        val pdus = ArrayList<ByteArray>(); var bytes = 0; var invalid = false
    }
    private class Invocation(val frame: Frame?, val previous: Invocation?)
    @Volatile private var interest = Interest(-1, 0, false, false)
    @Volatile private var closed = false
    @Volatile private var started = false
    private val lifecycleLock = Any()
    private val ledger = SmsReceptionLedger()
    private val receiverInfo = BoundedIdentityLedger<Tracker>(1024)
    private val resources = SourceResources()
    private val invocation = ThreadLocal<Invocation>()
    private val decoder = SmsPduDecoder(loader)
    private val worker = BoundedEventWorker<Raw>("hukori-sms-decode", TelephonyTriggers.SMS_QUEUE_ITEMS,
        TelephonyTriggers.SMS_QUEUE_BYTES.toLong(), { raw ->
            if (closed || raw.interest !== interest) return@BoundedEventWorker
            val message = decoder.decode(raw.pdus, raw.format, raw.legacyParts)
            val slot = raw.sub?.let { hukoriSubscriptionSlotIndex(it).takeIf { it >= 0 } }
            val event = TriggerEvent(id = "${raw.reception.id}:${raw.phase}", provider = TelephonyTriggers.SMS,
                userId = raw.interest.user, timestamp = raw.reception.receivedAt, capturedNanos = raw.captured, values = buildMap {
                    put("smsId", JsonPrimitive(raw.reception.id)); put("phase", JsonPrimitive(raw.phase))
                    put("sender", message.sender?.let(::JsonPrimitive) ?: JsonNull); put("body", JsonPrimitive(message.body))
                    put("sentAt", message.sentAt?.let(::JsonPrimitive) ?: JsonNull); put("receivedAt", JsonPrimitive(raw.reception.receivedAt))
                    put("partCount", JsonPrimitive(message.count)); put("format", JsonPrimitive(raw.format))
                    put("subscriptionId", raw.sub?.let(::JsonPrimitive) ?: JsonNull); put("slotIndex", slot?.let(::JsonPrimitive) ?: JsonNull)
                })
            check(Wire.json.encodeToString(event).toByteArray().size <= TelephonyTriggers.MAX_SMS_BYTES) { "sms_event_budget" }
            if (!closed && raw.interest === interest) emit(event, raw.interest.revision)
        }, { problem("短信采集未完成：${it.javaClass.simpleName}") })

    fun update(user: Int, revision: Long, normal: Boolean, blocked: Boolean) = synchronized(lifecycleLock) {
        val next = Interest(user, revision, normal, blocked)
        if (interest == next) return@synchronized
        if (interest.user != user) { ledger.clear(); receiverInfo.clear() }
        interest = next
    }
    fun start() {
        check(!closed) { "sms_source_closed" }
        if (started) return
        val binding = methods.prepare { Binding(methods) }
        fun hook(member: Executable, name: String, observer: SystemEventSources.Observer) {
            val serialized = object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? = synchronized(lifecycleLock) { observer.before(receiver, args) }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) = synchronized(lifecycleLock) {
                    observer.after(receiver, args, state, result, error)
                }
                override fun cancelled(state: Any?) = synchronized(lifecycleLock) { observer.cancelled(state) }
            }
            resources.handles += install(member, "sms:$name", resources.observer(serialized))
        }
        fun key(handler: Any, where: String?, args: Array<*>?): String {
            require(where != null && where.length in 1..2048 && args != null && args.size in 1..16 && args.all { it is String && it.length <= 1024 }) { "sms_raw_identity_missing" }
            val phone = binding.phone.get(handler)
            val phoneId = binding.phoneId.getInt(phone)
            return buildString {
                append(phoneId); append(':'); append(where.length); append(':'); append(where)
                args.forEach { append(':'); append((it as String).length); append(':'); append(it) }
            }.also { require(it.length <= 4096) { "sms_raw_identity_budget" } }
        }
        fun info(handler: Any, tracker: Any): Tracker = Tracker(binding.count.invoke(tracker) as Int,
            binding.format.invoke(tracker) as String, binding.port.invoke(tracker) as Int,
            binding.subscription(handler, tracker),
            key(handler, binding.where.invoke(tracker) as? String, binding.whereArgs.invoke(tracker) as? Array<*>), System.currentTimeMillis())
        fun reception(handler: Any, receiver: Any, view: Interest, tracker: Tracker? = null): SmsReceptionLedger.Reception =
            ledger.find(receiver) ?: ledger.reception(receiver, tracker?.rawKey ?: key(handler,
                binding.receiverWhere.get(receiver) as? String, binding.receiverArgs.get(receiver) as? Array<*>),
                tracker?.received ?: System.currentTimeMillis(), view.revision)
        fun reserve(receiver: Any, handler: Any, phase: String, raw: List<ByteArray>, format: String,
            sub: Int?, view: Interest, tracker: Tracker? = null): Raw? {
            if (!started || closed || view !== interest || phase == "PREFILTER" && !view.blocked || phase == "DELIVERY" && !view.normal) return null
            val token = reception(handler, receiver, view, tracker)
            if (token.generation != view.revision || !ledger.mark(token, phase)) return null
            return Raw(token, phase, raw, format, sub, System.nanoTime(), view)
        }
        fun publish(raw: Raw) {
            if (closed || raw.interest !== interest || !worker.offer(raw, raw.pdus.sumOf { it.size.toLong() } + 1024)) {
                ledger.unmark(raw.reception, raw.phase)
                problem("短信队列达到容量或内存上限，本次完整短信未发布")
            }
        }
        fun capture(receiver: Any, handler: Any, phase: String, raw: List<ByteArray>, format: String,
            sub: Int?, view: Interest, tracker: Tracker? = null) {
            reserve(receiver, handler, phase, raw, format, sub, view, tracker)?.let(::publish)
        }
        hook(binding.process, "process", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val previous = invocation.get()
                val frame = runCatching {
                    val tracker = args[0] ?: return@runCatching null
                    if (receiver == null || closed || !started) return@runCatching null
                    val value = info(receiver, tracker)
                    if (value.port != -1 || value.count !in 1..TelephonyTriggers.MAX_PARTS) return@runCatching null
                    Frame(receiver, tracker, value, interest).also { frame ->
                        if (binding.assemblyFence && frame.interest.blocked && value.count == 1) {
                            val pdu = binding.pdu.invoke(tracker) as? ByteArray
                            if (pdu == null || pdu.isEmpty() || pdu.size > TelephonyTriggers.MAX_SMS_BYTES) frame.invalid = true
                            else { frame.pdus += pdu.copyOf(); frame.bytes = pdu.size }
                        }
                    }
                }.onFailure { runCatching { problem("短信采集未完成：${it.javaClass.simpleName}") } }.getOrNull()
                // Even an ignored nested invocation masks its parent's PDU collector.
                return Invocation(frame, previous).also(invocation::set)
            }
            private fun leave(state: Any?) {
                val current = state as? Invocation ?: return
                if (current.previous == null) invocation.remove() else invocation.set(current.previous)
                current.frame?.pdus?.clear()
            }
            override fun cancelled(state: Any?) = leave(state)
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) = leave(state)
        })
        fun assembled(frame: Frame, resultReceiver: Any) {
            if (!binding.assemblyFence || !frame.interest.blocked || frame.invalid || frame.pdus.isEmpty() || frame.pdus.size < frame.info.count) return
            reserve(resultReceiver, frame.handler, "PREFILTER", frame.pdus.toList(), frame.info.format, frame.info.sub, frame.interest, frame.info)
                ?.copy(legacyParts = frame.info.count)?.let(::publish)
            frame.pdus.clear()
        }
        binding.constructors.forEachIndexed { index, ctor -> hook(ctor, "receiver:$index", object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || receiver == null) return
                val frame = invocation.get()?.frame ?: return
                if (!started || closed || frame.interest !== interest) return
                if (args[0] !== frame.handler || args[1] !== frame.tracker || frame.info.port != -1) return
                receiverInfo.put(receiver, frame.info)
                reception(frame.handler, receiver, frame.interest, frame.info)
                if (binding.receiverFence == null) assembled(frame, receiver)
            }
        }) }
        binding.receiverFence?.let { fence -> hook(fence, "assembled-receiver", object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                val frame = invocation.get()?.frame ?: return
                if (error != null || result == null || !started || closed || frame.interest !== interest ||
                    receiver !== frame.tracker || args[0] !== frame.handler || ledger.find(result) == null) return
                assembled(frame, result)
            }
        }) }
        binding.vendorDelivery?.let { dispatch -> hook(dispatch, "vendor-blocked", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                if (started && !closed && args[2] == -1 && args[7] == true)
                    args[3]?.let(ledger::find)?.let(ledger::blocked)
                return null
            }
        }) }
        if (binding.filter != null) hook(binding.filter, "prefilter", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val view = interest
                if (receiver == null || !started || closed || args[1] != -1) return null
                val resultReceiver = args[3] ?: return null
                val token = ledger.find(resultReceiver) ?: return null
                if (args[5] == true) ledger.blocked(token)
                if (!view.blocked || binding.assemblyFence) return null
                val tracker = args[2] ?: return null
                val value = info(receiver, tracker)
                // An async callback from a receiver created before activation/user switch is old.
                if (ledger.find(resultReceiver) == null) return null
                capture(resultReceiver, receiver, "PREFILTER", SmsParts.copy(args[0] as Array<*>), value.format, value.sub, view, value)
                return null
            }
        })
        if (binding.assemblyFence) hook(requireNotNull(binding.hex).invoke(), "assembled-pdu", object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                val frame = invocation.get()?.frame ?: return
                if (!frame.interest.blocked || frame.info.port != -1 || frame.info.count <= 1 || frame.invalid) return
                val part = result as? ByteArray
                if (error != null || part == null || part.isEmpty() || frame.pdus.size >= 1024 ||
                    part.size > TelephonyTriggers.MAX_SMS_BYTES - frame.bytes) { frame.invalid = true; frame.pdus.clear(); return }
                frame.pdus += part.copyOf(); frame.bytes += part.size
            }
        })
        hook(binding.delivery, "delivery", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val view = interest
                if (receiver == null || !started || !view.normal) return null
                val intent = args[0] as? Intent ?: return null
                if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return null
                val resultReceiver = args[4]?.takeIf(binding.receiver::isInstance) ?: return null
                if (ledger.find(resultReceiver) == null) return null
                val info = receiverInfo[resultReceiver]
                val sub = (args.getOrNull(6) as? Int)?.takeIf { it in 0 until Int.MAX_VALUE }
                    ?: intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1).takeIf { it in 0 until Int.MAX_VALUE }
                    ?: intent.getIntExtra("subscription", -1).takeIf { it in 0 until Int.MAX_VALUE } ?: info?.sub
                @Suppress("DEPRECATION") val pdus = intent.getSerializableExtra("pdus") as? Array<*> ?: return null
                return reserve(resultReceiver, receiver, "DELIVERY", SmsParts.copy(pdus),
                    intent.getStringExtra("format") ?: return null, sub, view, info)
            }
            override fun cancelled(state: Any?) { (state as? Raw)?.let { ledger.unmark(it.reception, it.phase) } }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                val raw = state as? Raw ?: return
                if (error != null) { cancelled(raw); return }
                // Old dispatch layouts put the subscription extras on the Intent in the body.
                val intent = args[0] as Intent
                val sub = raw.sub ?: intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1).takeIf { it in 0 until Int.MAX_VALUE }
                    ?: intent.getIntExtra("subscription", -1).takeIf { it in 0 until Int.MAX_VALUE }
                publish(raw.copy(sub = sub))
            }
        })
        hook(binding.delete, "delete-completed", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? = receiver?.let {
                ledger.pending(key(it, args[0] as? String, args[1] as? Array<*>))
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error == null && state is SmsReceptionLedger.Reception) ledger.deleted(state)
            }
        })
        started = true
        problem(null)
    }
    private class Binding(methods: TelephonySourceMethods) {
        val handler = methods.type("com.android.internal.telephony.InboundSmsHandler")
        val tracker = methods.type("com.android.internal.telephony.InboundSmsTracker")
        val receiver = methods.type("${handler.name}\$SmsBroadcastReceiver")
        private val int = Int::class.javaPrimitiveType!!
        private val bool = Boolean::class.javaPrimitiveType!!
        private val pdus = Array<ByteArray>::class.java
        val process = methods.method(handler, "processMessagePart", bool, tracker)
        val count = methods.method(tracker, "getMessageCount", int)
        val format = methods.method(tracker, "getFormat", String::class.java)
        val port = methods.method(tracker, "getDestPort", int)
        val sub = methods.optionalMethod(tracker, "getSubId", int)
        val pdu = methods.method(tracker, "getPdu", ByteArray::class.java)
        val where = methods.method(tracker, "getDeleteWhere", String::class.java)
        val whereArgs = methods.method(tracker, "getDeleteWhereArgs", Array<String>::class.java)
        val receiverWhere = methods.field(receiver, "mDeleteWhere", "java.lang.String")
        val receiverArgs = methods.field(receiver, "mDeleteWhereArgs", "java.lang.String[]")
        val phone = methods.field(handler, "mPhone", "com.android.internal.telephony.Phone")
        val phoneId = methods.field(methods.type("com.android.internal.telephony.Phone"), "mPhoneId", "int")
        // Android 10's Phone.getSubId reads this local map. Read only its bounded primitive
        // snapshot, avoiding service/logging calls and keeping borrowed objects on this thread.
        private val legacySubscriptions = if (sub != null) null else {
            val controller = methods.type("com.android.internal.telephony.SubscriptionController")
            val lookup = methods.method(controller, "getSubIdUsingPhoneId", int, int)
            val slots = methods.method(controller, "getSubId", IntArray::class.java, int)
            val phoneSub = methods.method(methods.type("com.android.internal.telephony.Phone"), "getSubId", int)
            methods.requireInvokes(phoneSub, lookup)
            methods.requireInvokes(lookup, slots)
            methods.field(controller, "sSlotIndexToSubIds", "java.util.Map").also {
                check(Modifier.isStatic(it.modifiers)) { "sms_subscription_map_not_static" }
            }
        }
        fun subscription(handlerObject: Any, trackerObject: Any): Int? {
            val value = if (sub != null) sub.invoke(trackerObject) as? Int else runCatching {
                val slot = phoneId.getInt(phone.get(handlerObject))
                if (slot !in 0..31) return@runCatching null
                val slots = legacySubscriptions?.get(null) as? java.util.concurrent.ConcurrentMap<*, *> ?: return@runCatching null
                val ids = slots[slot] as? ArrayList<*> ?: return@runCatching null
                if (ids.size !in 1..32) null else ids[0] as? Int
            }.getOrNull()
            return value?.takeIf { it in 0 until Int.MAX_VALUE }
        }
        val constructors = methods.constructors(receiver) { it == listOf(handler.name, tracker.name) }
        val filter = methods.optionalMethod(handler, "filterSms", bool, pdus, int, tracker, receiver, bool, bool)?.also {
            check(!Modifier.isStatic(it.modifiers)) { "sms_filter_static_overload" }
        }
        val vendorDelivery = methods.optionalMethod(handler, "romDispatchSmsDeliveryIntent", Void.TYPE,
            pdus, String::class.java, int, receiver, bool, int, Long::class.javaPrimitiveType!!, bool)
        val assemblyFence = filter == null || vendorDelivery != null
        val receiverFence = if (vendorDelivery == null) null else
            methods.method(tracker, "getSmsBroadcastReceiver", receiver, handler).also { methods.requireInvokes(process, it, vendorDelivery) }
        val hex = if (!assemblyFence) null else {
            // The old complete-assembly fence precedes the blacklist branch. Only its invocation
            // may collect this telephony helper's results; no Cursor/JDK hook is installed.
            if (filter == null) methods.method(handler, "filterSms", bool, pdus, int, tracker, receiver, bool)
            val helpers = listOf("com.android.internal.telephony.HexDump", "com.android.internal.util.HexDump")
                .mapNotNull(methods::optionalType).map { methods.method(it, "hexStringToByteArray", ByteArray::class.java, String::class.java) }
            methods.invoked(process, helpers)
        }
        val dispatch = run {
            val old = listOf(Intent::class.java, String::class.java, int, Bundle::class.java, BroadcastReceiver::class.java, UserHandle::class.java)
            val layouts = listOf(old, old + int,
                listOf(Intent::class.java, String::class.java, String::class.java, Bundle::class.java, BroadcastReceiver::class.java, UserHandle::class.java, int),
                listOf(Intent::class.java, String::class.java, String::class.java, Bundle::class.java, receiver, UserHandle::class.java, int))
            val matches = layouts.mapNotNull { parameters -> methods.optionalMethod(handler, "dispatchIntent", Void.TYPE, *parameters.toTypedArray()) }
            check(matches.size == 1) { "sms_delivery_layout_not_unique" }; matches.single()
        }
        val delivery = run {
            vendorDelivery?.let { methods.requireInvokes(it, dispatch) }
            val parameters = listOf(Intent::class.java, String::class.java, String::class.java,
                Bundle::class.java, receiver, UserHandle::class.java)
            val send = methods.optionalMethod(handler, "sendBroadcast", Void.TYPE, *(parameters + Collection::class.java).toTypedArray())
                ?: methods.optionalMethod(handler, "sendBroadcast", Void.TYPE, *parameters.toTypedArray())
            if (send != null) {
                if (send.parameterCount == 7) {
                    val users = methods.method(handler, "dispatchSmsToUsers", Void.TYPE, *(parameters + Collection::class.java).toTypedArray())
                    methods.requireInvokes(dispatch, users)
                    methods.requireInvokes(users, send)
                } else methods.requireInvokes(dispatch, send)
            }
            send ?: dispatch
        }
        val delete = methods.method(handler, "deleteFromRawTable", Void.TYPE, String::class.java, Array<String>::class.java, int)
    }
    fun idle() = worker.idle()
    override fun close() {
        synchronized(lifecycleLock) { closed = true; started = false; interest = interest.copy(normal = false, blocked = false) }
        SourceResources.closeAll(resources, worker, AutoCloseable { check(worker.awaitClosed(2000)) { "sms_decoder_worker_busy" } })
        synchronized(lifecycleLock) { ledger.clear(); receiverInfo.clear(); invocation.remove() }
    }
    fun ready() = started && !closed
}
