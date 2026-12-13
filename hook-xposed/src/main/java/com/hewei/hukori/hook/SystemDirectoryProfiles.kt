package com.hewei.hukori.hook

import android.content.Context
import android.os.Binder
import android.os.UserHandle
import android.os.UserManager
import android.util.AtomicFile
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.ipc.ApplicationDirectoryWire.Profile
import com.hewei.hukori.model.ApplicationTriggers
import com.hewei.hukori.model.ApplicationActions
import com.hewei.hukori.model.ApplicationProfileKey
import com.hewei.hukori.model.ApplicationServices
import com.hewei.hukori.model.DeviceAppControls
import com.hewei.hukori.model.ScreenshotTriggers
import com.hewei.hukori.runtime.HukoriUserContext
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** The directory and the execution worker consult the same device-bound identities. */
internal class SystemDirectoryProfiles(private val context: Context) {
    private val contexts = HukoriUserContext(context)
    private val identifier by lazy { UserHandle::class.java.getMethod("getIdentifier") }
    private val directoryId by lazy {
        val file = File("/data/system/hukori/device/application-directory-id")
        val atomic = AtomicFile(file)
        try {
            atomic.openRead().use { input ->
                val bytes = ByteArray(32)
                java.io.DataInputStream(input).readFully(bytes)
                check(input.read() == -1) { "设备应用目录标识无效" }
                String(bytes, Charsets.US_ASCII).also { ApplicationProfileKey(it, 0) }
            }
        } catch (missing: FileNotFoundException) {
            check(!file.exists()) { "无法读取设备应用目录标识" }
            val id = UUID.randomUUID().toString().replace("-", "")
            val output = atomic.startWrite()
            try { output.write(id.toByteArray(Charsets.US_ASCII)); atomic.finishWrite(output) }
            catch (failure: Throwable) { atomic.failWrite(output); throw failure }
            id
        }
    }

    private val allUserHandles by lazy {
        try { UserManager::class.java.getMethod("getUserHandles", Boolean::class.javaPrimitiveType) }
        catch (_: NoSuchMethodException) { null }
    }

    private fun managerFor(user: Int) = checkNotNull(contexts.forUser(user).getSystemService(UserManager::class.java))

    private val legacyUsers by lazy {
        UserManager::class.java.getMethod("getUsers", Boolean::class.javaPrimitiveType)
    }
    private val userInfoHandle by lazy {
        Class.forName("android.content.pm.UserInfo").getMethod("getUserHandle")
    }

    private fun handles(manager: UserManager): List<UserHandle> {
        val modern = allUserHandles
        val values = (modern ?: legacyUsers).invoke(manager, true) as List<*>
        return values.map { value ->
            if (modern != null) value as UserHandle else userInfoHandle.invoke(value) as UserHandle
        }
    }

    private fun available(manager: UserManager, handle: UserHandle): Boolean =
        manager.isUserUnlocked(handle) && !manager.isQuietModeEnabled(handle)

    /** The authenticated manager chooses targets; inventory authority belongs to system_server. */
    fun scope(user: Int, uid: Int? = null): ApplicationDirectoryWire.Scope = asSystem {
        require(uid == null || uid / 100000 == user) { "管理端所属用户不匹配" }
        val manager = managerFor(user)
        val directory = directoryId
        val rows = handles(manager).mapNotNull { handle ->
            if (!available(manager, handle)) return@mapNotNull null
            val id = identifier.invoke(handle) as Int
            val serial = manager.getSerialNumberForUser(handle)
            if (serial < 0) null else Profile(id, ApplicationProfileKey(directory, serial))
        }
        check(rows.size <= ApplicationDirectoryWire.MAX_PROFILES) { "用户目录数量超过上限" }
        val owner = rows.singleOrNull { it.userId == user } ?: throw CapabilityUnavailable("管理用户的目录不可用")
        ApplicationDirectoryWire.Scope(owner, rows)
    }

    /** Revalidate only the requested identity; never reinterpret a missing serial as the owner. */
    fun isCurrent(user: Int, uid: Int, profile: Profile): Boolean = asSystem {
        if (uid / 100000 != user || directoryId != profile.key.directory) return@asSystem false
        val manager = managerFor(user)
        if (!available(manager, UserHandle.getUserHandleForUid(uid))) return@asSystem false
        val handle = manager.getUserForSerialNumber(profile.serial) ?: return@asSystem false
        identifier.invoke(handle) == profile.userId && available(manager, handle)
    }

    /** Sources keep their own preparation gates; this index only selects already observed events. */
    fun observableEvents(): Set<String> = ApplicationTriggers.ids + ScreenshotTriggers.ID

    /** System authority does not bypass restrictions imposed on the selected user's applications. */
    fun canExecute(owner: Int, target: Int, provider: String): Boolean = asSystem {
        require(owner >= 0 && target >= 0)
        val controlsApps = provider in ApplicationActions.targeted || provider == ApplicationActions.CLEAR_BACKGROUND ||
            provider == ApplicationServices.SUSPEND || provider == ApplicationServices.UNSUSPEND ||
            provider in DeviceAppControls.batchActions
        !controlsApps || !managerFor(target).hasUserRestriction(UserManager.DISALLOW_APPS_CONTROL)
    }

    fun resolve(user: Int, key: ApplicationProfileKey): Profile = scope(user).profiles.singleOrNull { it.key == key }
        ?: throw CapabilityUnavailable("应用所属资料已移除、已暂停或不在本机，请重新选择")

    private inline fun <T> asSystem(block: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        try { return block() } finally { Binder.restoreCallingIdentity(identity) }
    }
}
