package com.hewei.hukori.hook

import android.util.SparseArray
import com.hewei.hukori.model.ApplicationTriggers
import com.hewei.hukori.model.PrivacyUsage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import com.hewei.hukori.discovery.SystemMethodDescriptor

/** Per-source contracts observe committed AppOps state without changing its invocation. */
internal class PrivacyEventSources(
    private val loader: ClassLoader,
    private val user: () -> Int, private val revision: () -> Long,
    private val emit: (Int, Map<String, JsonElement>, Long, Long) -> Unit,
    private val problem: (String, String?) -> Unit,
    private val acceptsUser: (Int) -> Boolean = { it == user() },
) : AutoCloseable {
    private val stats = PrivacyStream.Stats()
    private var session: Session? = null
    fun diagnostics() = stats.values()
    fun refresh() { session?.refresh() }
    fun install(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        check(session == null) { "隐私采集尚未释放" }
        val next = Session()
        session = next
        handles += AutoCloseable { next.close(); if (session === next) session = null }
        next.install(add, handles)
        // Close the gate before uninstalling hooks; in-flight callbacks still release their tickets.
        handles += AutoCloseable { next.disable() }
        next.refresh()
    }
    override fun close() { session?.close(); session = null }

    private fun type(name: String): Class<*> = when (name) {
        "int" -> Int::class.javaPrimitiveType!!
        "boolean" -> Boolean::class.javaPrimitiveType!!
        else -> Class.forName(name, false, loader)
    }
    private data class Capture(val ticket: PrivacyTransactions.Ticket, val token: PrivacyStream.Token)

    private inner class Session : AutoCloseable {
        private val serviceClass = type("com.android.server.appop.AppOpsService")
        private val service = requireNotNull(type("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "appops"))
            .also { check(serviceClass.isInstance(it)) { "AppOps 服务不是已核对的本地实现" } }
        private val access=ApplicationSourceAccess(loader,mapOf(ApplicationTriggers.PRIVACY to PrivacyHookProfile.contract)).apply {
            prepare(setOf(ApplicationTriggers.PRIVACY));requireReady(ApplicationTriggers.PRIVACY)
        }
        private val profile=PrivacyHookProfile.layouts.single { it.id==access.layout(ApplicationTriggers.PRIVACY) }
        private val attributionClass = type(profile.owner)
        private val opClass = type("com.android.server.appop.AppOpsService\$Op")
        private val members = profile.fields.associate { spec ->
            (spec.owner to spec.name) to access.field(spec.owner,spec.role)
        }
        private fun member(cls:Class<*>,name:String)=members.getValue(cls.name to name)
        private val parent=if(profile.opLevel)null else member(attributionClass,"parent")
        private val tag=if(profile.opLevel)null else member(attributionClass,"tag")
        private val device=if(profile.devices)member(attributionClass,"persistentDeviceId") else null
        private val inProgress=if(profile.opLevel)null else member(attributionClass,"mInProgressEvents")
        private val running=if(profile.opLevel)member(opClass,"running") else null
        private val uid=if(profile.opLevel)member(type("com.android.server.appop.AppOpsService\$UidState"),"uid") else member(opClass,"uid")
        private val uidState=if(profile.opLevel)member(opClass,"uidState") else null
        private fun uidOf(op:Any)=uid.getInt(uidState?.get(op) ?: op)
        private val pkg=member(opClass,"packageName")
        private val code=member(opClass,"op")
        private val attributions=if(profile.opLevel)null else member(opClass,if(profile.devices)"mDeviceAttributedOps" else "mAttributions")
        private val uidStates=member(serviceClass,"mUidStates")
        private val packages=member(type("com.android.server.appop.AppOpsService\$UidState"),"pkgOps")
        private val operations = PrivacyUsage.bindOperations(PrivacyUsage.operationNames.keys.mapNotNull { name ->
            val constant = try { type("android.app.AppOpsManager").getDeclaredField(name) } catch (_: NoSuchFieldException) { return@mapNotNull null }
            check(constant.type == Int::class.javaPrimitiveType && Modifier.isStatic(constant.modifiers)) { "隐私操作常量类型不符：$name" }
            constant.isAccessible = true
            name to constant.getInt(null)
        }.toMap())
        private val methods = profile.methods.map { access.method(ApplicationTriggers.PRIVACY,it.name) }
        private val transactions = PrivacyTransactions()
        private val stream = PrivacyStream(0, revision, user, { edge, nanos, rev ->
            emit(edge.uid / 100000, mapOf("packageName" to JsonPrimitive(edge.packageName), "uid" to JsonPrimitive(edge.uid),
                "operation" to JsonPrimitive(edge.operation), "event" to JsonPrimitive(if (edge.started) "STARTED" else "STOPPED")), nanos, rev)
        }, { message -> problem(ApplicationTriggers.PRIVACY, message) }, stats, operations = operations, acceptsUser = acceptsUser)

        private fun snapshot(receiver: Any, knownParent: Any? = null): PrivacyObservations.Snapshot {
            check(Thread.holdsLock(service)) { "AppOps 状态更新未持有服务锁" }
            val op = knownParent ?: if(profile.opLevel)receiver else requireNotNull(parent!!.get(receiver))
            val key = PrivacyObservations.Key(uidOf(op), pkg.get(op) as String, code.getInt(op),
                if (device == null) "default:0" else device.get(receiver) as String, tag?.get(receiver) as? String)
            val active=if(profile.opLevel)running!!.getBoolean(op) else !(inProgress!!.get(receiver) as? Map<*, *>).isNullOrEmpty()
            return PrivacyObservations.Snapshot(key, active)
        }
        fun install(add: (Method, SystemEventSources.Observer) -> AutoCloseable, handles: MutableList<AutoCloseable>) {
            methods.forEach { method ->
            // The old finish helper keeps the AppOps lock and updates nesting before returning.
            // Op.finished also splits durations on UID changes, so it is not an end-use source.
            val finishOp=profile.opLevel && method.declaringClass==serviceClass
            val observer = object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? {
                    val token = stream.capture() ?: return null
                    val observed=if(finishOp)args[0] else receiver
                    if (observed == null) return null
                    return try {
                        val op = if(profile.opLevel)observed else requireNotNull(parent!!.get(observed))
                        if (code.getInt(op) !in operations || !acceptsUser(uidOf(op) / 100000)) null
                        else Capture(transactions.enter(observed) { snapshot(observed, op) }, token)
                    } catch (t: Throwable) { stream.fail("隐私使用采集失败：${t.javaClass.simpleName}"); null }
                }
                override fun cancelled(state: Any?) {
                    (state as? Capture)?.let { transactions.leave(it.ticket) }
                }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                    val capture = state as? Capture ?: return
                    try {
                        if (!transactions.leave(capture.ticket)) return
                        if (!stream.owns(capture.token)) return
                        // Inspect actual state even on an original exception: a failed pre-insertion start stays inactive.
                        val next = snapshot(capture.ticket.receiver)
                        if (next == capture.ticket.before) return
                        val nanos = System.nanoTime()
                        stream.accept(capture.token, next, nanos)
                    } catch (t: Throwable) { stream.fail("隐私使用采集失败：${t.javaClass.simpleName}") }
                }
            }
            handles += add(method, observer)
            }
        }
        fun refresh() {
            if (!stream.needsBaseline) return
            try {
                synchronized(service) {
                    if (!stream.needsBaseline) return
                    val token = stream.beginBaseline()
                    val rows = ArrayList<PrivacyObservations.Snapshot>()
                    val states = uidStates.get(service) as SparseArray<*>
                    for (i in 0 until states.size()) {
                        val opsByPackage = packages.get(states.valueAt(i)) as? Map<*, *> ?: continue
                        opsByPackage.values.forEach { value ->
                            val ops = value as SparseArray<*>
                            for (j in 0 until ops.size()) {
                                val op = ops.valueAt(j) ?: continue
                                if (!acceptsUser(uidOf(op) / 100000) || code.getInt(op) !in operations) continue
                                if(profile.opLevel) {
                                    snapshot(op).takeIf { it.active }?.let { row ->
                                        check(rows.size<8192){"隐私使用基线超出容量"};rows.add(row)
                                    }
                                    continue
                                }
                                val attributed = attributions!!.get(op) as Map<*, *>
                                val groups = if (device == null) listOf(attributed) else attributed.values.map { it as Map<*, *> }
                                groups.forEach { group -> group.values.forEach { attribution ->
                                    snapshot(requireNotNull(attribution), op).takeIf { it.active }?.let { row ->
                                        check(rows.size < 8192) { "隐私使用基线超出容量" }; rows.add(row)
                                    }
                                } }
                            }
                        }
                    }
                    stream.seed(token, rows)
                }
            } catch (t: Throwable) { stream.fail("隐私使用基线建立失败：${t.javaClass.simpleName}") }
        }
        fun disable() = stream.disable()
        override fun close() { stream.close();access.close() }
    }
}

/** Entire AppOps layouts, including old Op and attribution implementations; no SDK selector. */
internal object PrivacyHookProfile {
    data class Layout(val id:String,val owner:String,val devices:Boolean,val opLevel:Boolean,
        val methods:List<SystemMethodDescriptor>,val fields:List<ApplicationSourceContracts.Field>) {
        fun contract()=ApplicationSourceContracts.Group(methods.map { ApplicationSourceContracts.Method(it.name,listOf(it)) },fields,layout=id)
    }
    fun methods(owner: String, deviceAttributed: Boolean): List<SystemMethodDescriptor> {
        require(owner in setOf("com.android.server.appop.AppOpsService\$AttributedOp", "com.android.server.appop.AttributedOp"))
        val start = if (!deviceAttributed) listOf("android.os.IBinder", "int", "java.lang.String", "java.lang.String", "int", "int", "boolean", "boolean", "int", "int")
            else listOf("android.os.IBinder", "int", "int", "java.lang.String", "java.lang.String", "java.lang.String", "int", "int", "int", "int", "boolean", "boolean")
        return listOf("startedOrPaused" to start, "finishOrPause" to listOf("android.os.IBinder", "boolean", "boolean"),
            "pause" to emptyList(), "resume" to emptyList(), "onUidStateChanged" to listOf("int"))
            .map { (name, params) -> SystemMethodDescriptor(owner, name, params, "void") }
    }
    fun fields(owner: String, deviceAttributed: Boolean): List<ApplicationSourceContracts.Field> {
        val service="com.android.server.appop.AppOpsService";val op="$service\$Op"
        fun f(cls:String,name:String,type:String)=ApplicationSourceContracts.Field(cls,name,listOf(type))
        return listOf(f(owner,"parent",op),f(owner,"tag","java.lang.String"),f(owner,"mInProgressEvents","android.util.ArrayMap"),
            f(op,"uid","int"),f(op,"packageName","java.lang.String"),f(op,"op","int"),
            f(op,if(deviceAttributed)"mDeviceAttributedOps" else "mAttributions","android.util.ArrayMap"),
            f(service,"mUidStates","android.util.SparseArray"),f("$service\$UidState","pkgOps","android.util.ArrayMap")) +
            if(deviceAttributed)listOf(f(owner,"persistentDeviceId","java.lang.String")) else emptyList()
    }

    val layouts:List<Layout> = buildList {
        listOf("com.android.server.appop.AppOpsService\$AttributedOp","com.android.server.appop.AttributedOp").forEach { owner ->
            listOf(false,true).forEach { devices -> add(Layout("$owner/${if(devices)"devices" else "attributed"}",owner,devices,false,
                methods(owner,devices),fields(owner,devices))) }
        }
        val service="com.android.server.appop.AppOpsService";val op="$service\$Op";val owner="$service\$AttributedOp"
        add(Layout("attributed-start-finish",owner,false,false,listOf(
            SystemMethodDescriptor(owner,"started",listOf("android.os.IBinder","int","boolean"),"void"),
            SystemMethodDescriptor(owner,"finished",listOf("android.os.IBinder","boolean"),"void"),
            SystemMethodDescriptor(owner,"onUidStateChanged",listOf("int"),"void")),fields(owner,false)))
        fun f(cls:String,name:String,type:String)=ApplicationSourceContracts.Field(cls,name,listOf(type))
        add(Layout("op-nesting",op,false,true,listOf(SystemMethodDescriptor(op,"started",listOf("long","int","int"),"void"),
            SystemMethodDescriptor(service,"finishOperationLocked",listOf(op,"boolean"),"void")),listOf(
            f(op,"running","boolean"),f(op,"startNesting","int"),f(op,"uidState","$service\$UidState"),
            f("$service\$UidState","uid","int"),f(op,"packageName","java.lang.String"),f(op,"op","int"),
            f(service,"mUidStates","android.util.SparseArray"),f("$service\$UidState","pkgOps","android.util.ArrayMap"))))
    }
    val contract:ApplicationSourceContracts.Group = layouts.first().contract().copy(alternatives=layouts.drop(1).map { it.contract() })
}
