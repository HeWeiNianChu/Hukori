package com.hewei.hukori.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.JsonPrimitive
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/** Capture enabled/installed flags at their actual setters, while the caller owns the PM lock.
 * Package broadcasts cover publication/removal/update of a package object; they cause one bounded
 * read of that package, never a scan. References live only as long as at least one app waiter. */
internal class SystemWaitApplications(context: Context, private val loader: ClassLoader, private val user: Int,
    private val bus: WaitStateBus, private val install: (Method, String, SystemEventSources.Observer) -> AutoCloseable,
    private val owns: () -> Boolean = { true }) : AutoCloseable {
    private val live = AtomicBoolean(true)
    private val resources = SourceResources()
    private val contexts = HukoriUserContext(context)
    private val context = contexts.forUser(user)
    private val access = SystemControlAccess(loader)
    private var binding: SystemControlBinding? = null
    private val setting = loader.loadClass("com.android.server.pm.PackageSetting")
    private fun declared(type: Class<*>, name: String, vararg args: Class<*>): Method {
        var current: Class<*>? = type
        while (current != null) {
            try { return current.getDeclaredMethod(name, *args).apply { isAccessible = true } } catch (_: NoSuchMethodException) { current = current.superclass }
        }
        throw NoSuchMethodException("${type.name}.$name")
    }
    private val nameGetter = try { declared(setting, "getPackageName") } catch (_: NoSuchMethodException) { null }
    private val nameField = if (nameGetter == null) StateConditionMembers.field(setting, "name", String::class.java) else null
    private val getEnabled = declared(setting, "getEnabled", Int::class.javaPrimitiveType!!).also { check(it.returnType == Int::class.javaPrimitiveType) }
    private val getInstalled = declared(setting, "getInstalled", Int::class.javaPrimitiveType!!).also { check(it.returnType == Boolean::class.javaPrimitiveType) }
    private val getPkg = try { declared(setting, "getPkg") } catch (_: NoSuchMethodException) { null }
    private val pkgField = if (getPkg == null) StateConditionMembers.field(setting, "pkg") else null
    private val pkgType = getPkg?.returnType ?: pkgField!!.type
    private val manifestGetter = try { pkgType.getMethod("isEnabled").also { check(it.returnType == Boolean::class.javaPrimitiveType) } } catch (_: NoSuchMethodException) { null }
    private val appInfo = if (manifestGetter == null) StateConditionMembers.field(pkgType, "applicationInfo", ApplicationInfo::class.java) else null
    private fun packageName(value: Any): String = (nameGetter?.invoke(value) ?: nameField!!.get(value)) as String
    private fun state(value: Any): Boolean {
        if (getInstalled.invoke(value, user) != true) return false
        return when (val enabled = getEnabled.invoke(value, user) as Int) {
            1 -> true
            2, 3, 4 -> false
            0 -> {
                val pkg = (getPkg?.invoke(value) ?: pkgField?.get(value)) ?: throw CapabilityUnavailable("应用包尚未发布")
                if (manifestGetter != null) manifestGetter.invoke(pkg) as Boolean else (appInfo!!.get(pkg) as ApplicationInfo).enabled
            }
            else -> throw CapabilityUnavailable("应用启用状态未知：$enabled")
        }
    }
    private fun publish(packageName: String, value: Result<Boolean>) {
        val key = WaitStateBus.key(user.toLong(), "app:$packageName")
        if (live.get() && owns() && bus.has(key)) value.fold(
            { enabled -> bus.publish(key, ObservedCondition { _, _ -> enabled }) }, { error -> bus.fail(key, error) })
    }
    private fun read(packageName: String): Boolean {
        val node = ScriptNode(provider = StateConditions.APP, configuration = mapOf("packageName" to JsonPrimitive(packageName)))
        val identity = Binder.clearCallingIdentity()
        try { return requireNotNull(binding).read(StateConditions.parse(node), RunToken()) as Boolean }
        finally { Binder.restoreCallingIdentity(identity) }
    }
    fun start() {
        try {
            binding = StateConditionBindings.application(context, access, user).also { resources.handles += it }
            val methods = SystemSourceMethods(loader)
            val owners = listOf("com.android.server.pm.PackageSetting", "com.android.server.pm.PackageSettingBase")
            val setEnabled = methods.serviceVariant("wait.application.enabled/1", owners.map { SystemMethodDescriptor(it, "setEnabled", listOf("int", "int", "java.lang.String"), "void") })
            val setInstalled = methods.serviceVariant("wait.application.installed/1", owners.map { SystemMethodDescriptor(it, "setInstalled", listOf("boolean", "int"), "void") })
            val observer = object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? {
                    if (!live.get() || !owns() || args.getOrNull(1) != user || receiver == null) return null
                    val name = packageName(receiver)
                    return name.takeIf { bus.has(WaitStateBus.key(user.toLong(), "app:$it")) }
                }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                    if (error == null && state is String && receiver != null) publish(state, runCatching { this@SystemWaitApplications.state(receiver) })
                }
            }
            resources.handles += install(setEnabled, "hukori.wait.application.enabled.$user", resources.observer(observer))
            resources.handles += install(setInstalled, "hukori.wait.application.installed.$user", resources.observer(observer))
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val name = intent.data?.schemeSpecificPart ?: return
                    if (!live.get() || !owns() || !bus.has(WaitStateBus.key(user.toLong(), "app:$name"))) return
                    if (intent.action == Intent.ACTION_PACKAGE_REMOVED && !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) publish(name, Result.success(false))
                    else publish(name, runCatching { read(name) })
                }
            }
            var registered = false
            resources.handles += AutoCloseable { if (registered) { context.unregisterReceiver(receiver); registered = false } }
            registered = true
            PlatformReceiverRegistration.register(context, receiver, IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_CHANGED); addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }, null, Handler(Looper.getMainLooper()))
        } catch (t: Throwable) { try { close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup) }; throw t }
    }
    override fun close() { live.set(false); resources.close(); binding = null }
}
