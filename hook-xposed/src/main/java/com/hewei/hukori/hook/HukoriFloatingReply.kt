package com.hewei.hukori.hook

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.*
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.NotificationHostReply
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriMethodContracts
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** Existing Color receiver only. Never constructs a vendor singleton, registers a receiver,
 * changes a Hook, sends an intent, or creates a native notification host. */
internal class HukoriFloatingReply(private val context: Context, private val gate: GenerationGate) {
    enum class Profile(val receiver: String) {
        COMMON("com.oplus.systemui.common.receiver.NotificationActionReceiver"),
        SMALL_REPLY("com.oplus.systemui.notification.smallreply.NotificationActionReceiver")
    }
    companion object {
        const val OPERATION = "FLOATING_REPLY_READY_V1"
        const val DIRECT_REGISTRATION_CHECK = IBinder.FIRST_CALL_TRANSACTION + 1
        const val ACTION = "oppo.intent.action.NOTIFICATION_ACTION_CLICK"
        const val PERMISSION = "oplus.permission.OPLUS_COMPONENT_SAFE"
        private const val BASE = "com.oplusos.systemui.common.receiver.AbstractReceiver"
        fun queries(profile: Profile): List<SystemMethodQuery> {
            val ctxIntent = listOf("android.content.Context", "android.content.Intent")
            val listener = profile.receiver + if(profile == Profile.COMMON) "\$\$ExternalSyntheticLambda1" else "\$\$ExternalSyntheticLambda0"
            val handler = if(profile == Profile.COMMON) profile.receiver else listener
            val launch = if(profile == Profile.COMMON) profile.receiver else profile.receiver + "\$\$ExternalSyntheticLambda1"
            return listOf(
                SystemMethodQuery("floating/${profile.name}/actions", profile.receiver, "getActions", "java.lang.String[]", listOf(emptyList()), strings = listOf(ACTION)),
                SystemMethodQuery("floating/registration/1", BASE, "register", "void", listOf(listOf("android.content.Context", "android.os.UserHandle", "android.os.Handler", "boolean", "boolean", "boolean")), strings = listOf(PERMISSION)),
                SystemMethodQuery("floating/${profile.name}/handler", handler, if(profile == Profile.COMMON) "handleReceive" else "onReceive", "void", listOf(ctxIntent),
                    strings = listOf(ACTION, "pendingIntent", "packageName", "userId"), invokes = listOf(
                        SystemMethodDescriptor("android.os.Handler", "post", listOf("java.lang.Runnable"), "boolean"))),
                SystemMethodQuery("floating/${profile.name}/launch", launch, if(profile == Profile.COMMON) "lambda\$handleReceive\$0" else "run", "void",
                    listOf(if(profile == Profile.COMMON) listOf("android.app.PendingIntent", "android.content.Context", "java.lang.String", "int") else emptyList()),
                    strings = listOf(if(profile == Profile.COMMON) "android:activity.mZoomLaunchFlags" else "opPkg"), invokes = listOf(
                        SystemMethodDescriptor("android.app.PendingIntent", "getIntent", emptyList(), "android.content.Intent"),
                        SystemMethodDescriptor("android.app.PendingIntent", "send", emptyList(), "void"))),
                SystemMethodQuery("floating/dispatcher/queue", HukoriFloatingRegistration.DISPATCHER, "registerReceiver", "void",
                    listOf(listOf("android.content.BroadcastReceiver", "android.content.IntentFilter", "java.util.concurrent.Executor", "android.os.UserHandle", "int", "java.lang.String")),
                    invokes = listOf(SystemMethodDescriptor("android.os.Message", "sendToTarget", emptyList(), "void"))),
                SystemMethodQuery("floating/dispatcher/consume", HukoriFloatingRegistration.DISPATCHER + "\$handler\$1", "handleMessage", "void",
                    listOf(listOf("android.os.Message")), invokes = listOf(SystemMethodDescriptor(HukoriFloatingRegistration.USER,
                        "registerReceiver", listOf(HukoriFloatingRegistration.DATA, "int"), "void"))),
                SystemMethodQuery("floating/dispatcher/register", HukoriFloatingRegistration.ACTION, "addReceiverData", "void",
                    listOf(listOf(HukoriFloatingRegistration.DATA)), invokes = listOf(SystemMethodDescriptor("kotlin.jvm.functions.Function2",
                        "invoke", listOf("java.lang.Object", "java.lang.Object"), "java.lang.Object")))
            )
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private data class Layout(val profile: Profile, val instance: Field, val registered: Field,
        val receiver: Field, val receiverOwner: Field, val weak: Field, val listeners: Field,
        val listener: Class<*>, val listenerOwner: Field) {
        fun ready(): Any {
            val owner = instance.get(null) ?: throw CapabilityUnavailable("浮窗接收器尚未初始化")
            check(registered.getBoolean(owner)) { "浮窗接收器尚未注册" }
            check((weak.get(owner) as? WeakReference<*>)?.get() === owner) { "浮窗接收器引用已失效" }
            val target = receiver.get(owner) ?: throw CapabilityUnavailable("浮窗接收器不存在")
            check(receiverOwner.get(target) === owner) { "浮窗接收器归属不匹配" }
            val callbacks = listeners.get(owner) as? Collection<*> ?: throw CapabilityUnavailable("浮窗监听集合未知")
            check(callbacks.size in 1..128 && callbacks.any { listener.isInstance(it) && listenerOwner.get(it) === owner }) {
                "浮窗处理监听未就绪"
            }
            return target
        }
    }
    private data class Prepared(val layout: Layout, val registration: Lazy<HukoriFloatingRegistration>,
        val direct: Result<Pair<HukoriDirectReceiverRegistration, Any>>)
    private val prepared by lazy { prepare() }
    private fun prepare(): Prepared {
        check(Looper.myLooper() != main.looper) { "浮窗契约准备不能阻塞主线程" }
        require(context.packageName == "com.android.systemui" && context.applicationInfo.uid == Process.myUid())
        val loader = context.classLoader
        fun type(name: String) = Class.forName(name, false, loader).also {
            if(name.startsWith("com.android.systemui.") || name.startsWith("com.oplus"))
                require(it.classLoader === loader) { "浮窗实现加载器不匹配：$name" }
        }
        val profiles = Profile.entries.mapNotNull { profile ->
            try { profile to type(profile.receiver) } catch(_: ClassNotFoundException) { null }
        }
        if(profiles.size != 1) throw CapabilityUnavailable("当前 SystemUI 没有唯一的已核对浮窗接收器")
        val (profile, owner) = profiles.single()
        val base = type(BASE); val receiver = type("$BASE\$mReceiver\$1")
        val listener = type(profile.receiver + if(profile == Profile.COMMON) "\$\$ExternalSyntheticLambda1" else "\$\$ExternalSyntheticLambda0")
        require(listOf(owner, base, receiver, listener).all { it.classLoader === loader }) { "浮窗实现加载器不匹配" }
        require(owner.superclass == base && BroadcastReceiver::class.java.isAssignableFrom(receiver))
        fun field(type: Class<*>, name: String, expected: Class<*>, static: Boolean = false): Field = type.getDeclaredField(name).apply {
            require(this.type == expected && Modifier.isStatic(modifiers) == static) { "浮窗字段契约不匹配：$name" }; isAccessible = true
        }
        val listeners = base.getDeclaredField("mListeners").apply {
            require(type == java.util.concurrent.CopyOnWriteArrayList::class.java || type == java.util.concurrent.CopyOnWriteArraySet::class.java)
            require(!Modifier.isStatic(modifiers)); isAccessible = true
        }
        val result = Layout(profile, field(owner, "sInstance", owner, true), field(base, "mHasRegister", java.lang.Boolean.TYPE),
            field(base, "mReceiver", receiver), field(receiver, "this\$0", base), field(base, "weakReference", WeakReference::class.java),
            listeners, listener, field(listener, "f\$0", owner))
        val direct = runCatching {
            val layout = HukoriDirectReceiverRegistration(::type)
            layout to layout.packageInfo(context)
        }
        val resolver = SystemDexResolver(File(context.codeCacheDir, "hukori-floating-reply-dex"))
        val loaded = SystemSourceMethods.loadedPaths(loader)
        val cp = HukoriFloatingSources.inputs(loaded,
            listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty())
        val queries = queries(profile)
        // Keep one bounded capture/hash/scan for both routes. A missing dispatcher does not
        // invalidate the common receiver contract, and no native result escapes preparation.
        val matches = resolver.prepareClasspath(cp, Build.FINGERPRINT.orEmpty().ifBlank { "unknown-build" }) {
            it.locateAll(queries) { match ->
                require(match.path in loaded) { "浮窗方法不属于实际代码加载来源" }
                match.descriptor.resolve(loader, loader)
                Unit
            }
        }
        queries.filterNot { it.id.startsWith("floating/dispatcher/") }.forEach { matches.getValue(it).getOrThrow() }
        val dispatcherResults = queries.filter { it.id.startsWith("floating/dispatcher/") }.map { matches.getValue(it) }
        val registration = lazy {
            dispatcherResults.forEach { it.getOrThrow() }
            HukoriFloatingRegistration(::type)
        }
        return Prepared(result, registration, direct)
    }
    fun readiness(user: Int, check: () -> Unit, directReady: (IBinder) -> Unit): NotificationHostReply = try {
        check()
        val current = HukoriMethodContracts.optionalStatic(ActivityManager::class.java, "getCurrentUser", Integer.TYPE)
            ?: throw CapabilityUnavailable("无法确认 SystemUI 当前用户")
        require(user >= 0 && HukoriMethodContracts.invoke(current, null) == user) { "浮窗回复用户已变化" }
        val selected = prepared
        check()
        val receiver = HukoriReadinessDispatch.read(gate, main::post, main::removeCallbacks, 1500) { selected.layout.ready() }
        val local = selected.direct.getOrNull()
        val direct = local?.let { (layout, info) -> layout.find(info, receiver) }
        if(direct != null) directReady(direct.token)
        else selected.registration.value.ready(receiver, user, gate)
        val stillCurrent = HukoriReadinessDispatch.read(gate, main::post, main::removeCallbacks, 1500) { selected.layout.ready() === receiver }
        check(stillCurrent) { "浮窗接收器已变化" }
        if(direct != null) check(requireNotNull(local).let { (layout, info) -> layout.unchanged(info, receiver, direct) }) { "直接广播注册已变化" }
        else check(local?.let { (layout, info) -> layout.find(info, receiver) } == null) { "广播注册路线已变化" }
        require(HukoriMethodContracts.invoke(current, null) == user) { "浮窗回复用户已变化" }
        check()
        NotificationHostReply("READY", keys = mapOf("profile" to selected.layout.profile.name))
    } catch(t: Exception) { NotificationHostReply("REJECTED", detail = (t.cause?.message ?: t.message ?: "浮窗接收器不可用").take(512)) }
}
