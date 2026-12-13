package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** Reads package defaults through the original finite suspend operation, without starting its
 * shared request flow or changing binding/user state. Only activation is consumed by this caller;
 * the borrowed committed Tile is never modified or persisted.
 */
internal class QuickSettingsCustomDefaults(m: SystemBarMembers, private val calls: QuickSettingsForeignCalls) {
    class Snapshot(val data: Any, val validate: () -> Unit)
    private val prefix = "com.android.systemui.qs.tiles.impl.custom."
    private val repository = prefix + "data.repository.CustomTileDefaultsRepositoryImpl"
    private val dataName = prefix + "domain.model.CustomTileDataModel"
    private val resultName = prefix + "data.model.CustomTileDefaults\$Result"
    private val repositoryType = m.type(repository)
    private val dataType = m.type(dataName)
    private val resultType = m.type(resultName)
    private val source = m.field(prefix + "domain.interactor.CustomTileDataInteractor", "defaultsRepository")
    private val dispatcher = m.field(repository, "backgroundDispatcher", "kotlinx.coroutines.CoroutineDispatcher")
    private val context = m.field(repository, "context", "android.content.Context")
    private val forUser = m.method("android.content.Context", "createContextAsUser", "android.content.Context", "android.os.UserHandle", "int")
    private val contextUser = m.method("android.content.Context", "getUserId", "int")
    private val userId = m.method("android.os.UserHandle", "getIdentifier", "int")
    private val manager = m.method("android.content.Context", "getPackageManager", "android.content.pm.PackageManager")
    private val componentPackage = m.method("android.content.ComponentName", "getPackageName", "java.lang.String")
    private val packageInfo = m.method("android.content.pm.PackageManager", "getPackageInfo", "android.content.pm.PackageInfo", "java.lang.String", "int")
    private val packageName = m.field("android.content.pm.PackageInfo", "packageName", "java.lang.String")
    private val version = m.method("android.content.pm.PackageInfo", "getLongVersionCode", "long")
    private val installed = m.field("android.content.pm.PackageInfo", "firstInstallTime", "long")
    private val updated = m.field("android.content.pm.PackageInfo", "lastUpdateTime", "long")
    private val app = m.field("android.content.pm.PackageInfo", "applicationInfo", "android.content.pm.ApplicationInfo")
    private val appUid = m.field("android.content.pm.ApplicationInfo", "uid", "int")
    private val apk = m.field("android.content.pm.ApplicationInfo", "sourceDir", "java.lang.String")
    private val splits = m.field("android.content.pm.ApplicationInfo", "splitSourceDirs", "java.lang.String[]")
    private val load = m.method(repository, "loadDefaults", "java.lang.Object", "android.os.UserHandle", "android.content.ComponentName", "kotlin.coroutines.Continuation")
    private val user = m.field(dataName, "user", "android.os.UserHandle")
    private val component = m.field(dataName, "componentName", "android.content.ComponentName")
    private val tile = m.field(dataName, "tile", "android.service.quicksettings.Tile")
    private val toggleable = m.field(dataName, "isToggleable", "boolean")
    private val uid = m.field(dataName, "callingAppUid", "int")
    private val pending = m.field(dataName, "hasPendingBind", "boolean")
    private val icon = m.field(resultName, "icon", "android.graphics.drawable.Icon")
    private val label = m.field(resultName, "label", "java.lang.CharSequence")
    private val iconType = m.method("android.graphics.drawable.Icon", "getType", "int")
    private val iconPackage = m.method("android.graphics.drawable.Icon", "getResPackage", "java.lang.String")
    private val iconResource = m.method("android.graphics.drawable.Icon", "getResId", "int")
    private val copy = m.method(dataName, "copy", dataName, "android.os.UserHandle", "android.content.ComponentName",
        "android.service.quicksettings.Tile", "boolean", "int", "boolean", "java.lang.CharSequence", "android.graphics.drawable.Icon")
    private data class PackageStamp(val version: Long, val installed: Long, val updated: Long, val uid: Int,
        val apk: String, val splits: List<String>)
    private data class Defaults(val icon: Any, val label: CharSequence, val resource: Pair<String, Int>, val text: String)
    private fun unavailable(): Nothing = throw CapabilityUnavailable("自定义磁贴当前包资源不可用或读取期间已变化")

    /** Worker only. Both reads are finite requests, never a retry or background freshness loop. */
    fun capture(interactor: Any, value: Any, timeoutMs: Long = 2000): Snapshot {
        require(timeoutMs >= 0)
        if (!dataType.isInstance(value)) unavailable()
        val selected = source.get(interactor)
        if (!repositoryType.isInstance(selected)) unavailable()
        val worker = dispatcher.get(selected) ?: unavailable()
        val selectedUser = user.get(value) ?: unavailable()
        val selectedComponent = component.get(value) ?: unavailable()
        val originalContext = context.get(selected) ?: unavailable()
        val requestedUser = userId.call(selectedUser) as Int
        val userContext = forUser.call(originalContext, selectedUser, 0) ?: unavailable()
        val packages = manager.call(userContext) ?: unavailable()
        val expectedPackage = componentPackage.call(selectedComponent) as? String ?: unavailable()
        fun stamp(): PackageStamp {
            if (context.get(selected) !== originalContext || contextUser.call(userContext) != requestedUser) unavailable()
            val info = packageInfo.call(packages, expectedPackage, 0) ?: unavailable()
            if (packageName.get(info) != expectedPackage) unavailable()
            val application = app.get(info) ?: unavailable()
            val base = apk.get(application) as? String ?: unavailable()
            val splitFiles = splits.get(application) as? Array<*>
            if (base.isBlank() || base.length > 4096 || (splitFiles?.size ?: 0) > 128) unavailable()
            val paths = splitFiles?.map { it as? String ?: unavailable() } ?: emptyList()
            if (paths.any { it.isBlank() || it.length > 4096 }) unavailable()
            return PackageStamp(version.call(info) as Long, installed.getLong(info), updated.getLong(info),
                appUid.getInt(application), base, paths)
        }
        val packageBefore = stamp()
        fun current() {
            if (source.get(interactor) !== selected || dispatcher.get(selected) !== worker ||
                user.get(value) !== selectedUser || component.get(value) !== selectedComponent) unavailable()
        }
        fun read(): Defaults {
            current()
            val call = calls.submit(worker) { continuation -> load.call(selected, selectedUser, selectedComponent, continuation) }
            val fresh = try { call.result.get(timeoutMs, TimeUnit.MILLISECONDS) }
            catch (failure: ExecutionException) { throw failure.cause ?: failure }
            catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
            finally { call.cancel() }
            current()
            if (!resultType.isInstance(fresh)) unavailable()
            val drawable = icon.get(fresh) ?: unavailable()
            val text = label.get(fresh) as? CharSequence ?: unavailable()
            // loadDefaults creates an untinted resource Icon, never arbitrary user icon content.
            if (iconType.call(drawable) != 2) unavailable()
            val packageName = iconPackage.call(drawable) as? String ?: unavailable()
            val resource = iconResource.call(drawable) as? Int ?: unavailable()
            if (packageName != expectedPackage || resource == 0) unavailable()
            return Defaults(drawable, text, packageName to resource, text.toString())
        }
        val fresh = read()
        val projected = copy.call(value, selectedUser, selectedComponent, tile.get(value), toggleable.getBoolean(value),
            uid.getInt(value), pending.getBoolean(value), fresh.label, fresh.icon)
        if (projected === value || !dataType.isInstance(projected)) unavailable()
        return Snapshot(requireNotNull(projected)) {
            val after = read()
            if (after.resource != fresh.resource || after.text != fresh.text || stamp() != packageBefore) unavailable()
        }
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: InvocationTargetException) { throw failure.targetException }
