package com.hewei.hukori.hook

import android.app.AppOpsManager
import android.content.ClipData
import android.os.Handler
import android.os.UserHandle
import android.util.Pair
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.invoke.MethodHandle
import java.lang.reflect.Modifier

/** AOSP local write preparation. Permission work stays outside ClipboardService's commit lock. */
internal class ClipboardLocalWrite(private val service: Any, private val binder: Any,
    private val packageName: String, private val user: Int,
) {
    private fun method(receiver: Any, name: String, result: Class<*>, vararg parameters: Class<*>): MethodHandle? =
        HukoriMethodContracts.inherited(receiver.javaClass, name, result, *parameters)
            ?.let { HukoriMethodContracts.bind(receiver, it) }
    private fun required(receiver: Any, name: String, result: Class<*>, vararg parameters: Class<*>): MethodHandle =
        method(receiver, name, result, *parameters)
            ?: throw CapabilityUnavailable("剪贴板原子回写缺少已核对的接口：$name")

    private val int = Integer.TYPE
    private val string = String::class.java
    private val clip = ClipData::class.java
    private val boolean = java.lang.Boolean.TYPE
    // Some services keep the caller UID and target user separate. Resolve the complete
    // layout up front so an incomplete contract can never retry a committed edit.
    private val userCommit = method(service, "setPrimaryClipInternalLocked", Void.TYPE, clip, int, int, int, string)
    private val deviceCommit = userCommit ?: method(service, "setPrimaryClipInternalLocked", Void.TYPE, clip, int, int, string)
    private val commit = deviceCommit ?: required(service, "setPrimaryClipInternalLocked", Void.TYPE, clip, int, string)
    private val uid = required(service, if (userCommit != null) "getCallingUidFlagged" else "getIntendingUid", int, string, int)
    private val targetUser = if (userCommit != null) required(service, "getIntendingUserId", int, string, int) else null
    private val device = if (deviceCommit != null) required(service, "getIntendingDeviceId", int, int, int) else null
    private val attributedAccess = if (device != null) null
        else method(service, "clipboardAccessAllowed", boolean, int, string, string, int, int)
    private val access = when {
        device != null -> required(service, "clipboardAccessAllowed", boolean, int, string, string, int, int, int)
        attributedAccess != null -> attributedAccess
        else -> required(service, "clipboardAccessAllowed", boolean, int, string, int, int)
    }
    private val owner = required(service, "checkDataOwner", Void.TYPE, clip, int)
    private val writeOp = AppOpsManager::class.java.getDeclaredField("OP_WRITE_CLIPBOARD").apply {
        check(type == int && Modifier.isStatic(modifiers))
        isAccessible = true
    }.getInt(null)
    private val schedule = if (device != null) required(binder, "scheduleAutoClear", Void.TYPE, int, int, int)
        else method(binder, "scheduleAutoClear", Void.TYPE, int, int)
    private val clearHandlerField = try { binder.javaClass.getDeclaredField("mClipboardClearHandler") }
        catch (_: NoSuchFieldException) { null }

    init {
        check(schedule != null || clearHandlerField == null) { "剪贴板自动清理接口不完整" }
    }

    // A release build can inline MSG_CLEAR. An edit only needs scheduleAutoClear,
    // which already replaces the old message. Never guess a handler message ID.
    private val clearOperation by lazy {
        val handler = requireNotNull(clearHandlerField).apply { isAccessible = true }.get(binder) as Handler
        val remove = required(handler, "removeEqualMessages", Void.TYPE, int, Any::class.java)
        val message = try { handler.javaClass.getDeclaredField("MSG_CLEAR") }
            catch (_: NoSuchFieldException) { throw CapabilityUnavailable("系统未提供剪贴板自动清理消息标识") }
        check(message.type == int && Modifier.isStatic(message.modifiers))
        message.isAccessible = true
        val key: Any = if (device != null) Pair(user, 0) else user
        SystemControlAccess.fixed(remove, 0, message.getInt(null), key)
    }

    /** Returns only the platform's existing locked body; no service lookup or permission work. */
    fun prepare(replacement: ClipData?): () -> Unit {
        if (replacement != null) require(replacement.itemCount > 0)
        val intendedUid = uid.invokeWithArguments(packageName, user) as Int
        check(intendedUid >= 0 && user >= 0) { "剪贴板用户身份无效" }
        if (targetUser != null) {
            check(targetUser.invokeWithArguments(packageName, user) == user) { "剪贴板目标用户不匹配" }
        } else {
            check(UserHandle.getUserHandleForUid(intendedUid) == UserHandle.getUserHandleForUid(user * 100000))
        }
        val intendedDevice = device?.invokeWithArguments(0, intendedUid) as? Int ?: 0
        val allowed = when {
            device != null -> access.invokeWithArguments(writeOp, packageName, null, intendedUid, user, intendedDevice)
            attributedAccess != null -> access.invokeWithArguments(writeOp, packageName, null, intendedUid, user)
            else -> access.invokeWithArguments(writeOp, packageName, intendedUid, user)
        }
        if (allowed != true) throw CapabilityUnavailable("系统未授予剪贴板写入权限")
        check(intendedDevice == 0) { "剪贴板目标不是默认设备" }
        if (replacement != null) owner.invokeWithArguments(replacement, intendedUid)
        val cancelClear = if (replacement == null && schedule != null) clearOperation else null
        return {
            if (replacement == null) cancelClear?.invokeWithArguments()
            else if (device != null) schedule!!.invokeWithArguments(user, intendedUid, intendedDevice)
            else schedule?.invokeWithArguments(user, intendedUid)
            when {
                userCommit != null -> commit.invokeWithArguments(replacement, intendedUid, user, intendedDevice, packageName)
                device != null -> commit.invokeWithArguments(replacement, intendedUid, intendedDevice, packageName)
                else -> commit.invokeWithArguments(replacement, intendedUid, packageName)
            }
        }
    }
}
