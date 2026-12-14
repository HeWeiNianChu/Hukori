package com.hewei.hukori.hook

import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Process

/** Media-worker owned grants; never borrows ClipboardService's revocable permission owner. */
internal class ClipboardHistoryUriAccess(
    private val grants: Grants,
    private val packageName: String,
) : AutoCloseable {
    constructor(loader: ClassLoader, packageName: String) : this(PlatformGrants(loader), packageName)

    /** The platform binding is prepared once; ownership and cleanup are shared with host tests. */
    internal interface Grants : AutoCloseable {
        val valid: Boolean
        fun create(): IBinder
        fun grant(owner: IBinder, sourceUid: Int, targetPackage: String, source: Source, targetUser: Int)
        fun revoke(owner: IBinder)
    }

    private class PlatformGrants(loader: ClassLoader) : Grants {
        private val access = SystemControlAccess(loader)
        private val internalType = access.type("com.android.server.uri.UriGrantsManagerInternal")
        private val internal = requireNotNull(access.type("com.android.server.LocalServices")
            .getMethod("getService", Class::class.java).invoke(null, internalType))
        private val create = HukoriCallTarget(internal, internalType)
            .required("newUriPermissionOwner", IBinder::class.java, String::class.java)
        private val revoke = HukoriCallTarget(internal, internalType).required("revokeUriPermissionFromOwner", Void.TYPE,
            IBinder::class.java, Uri::class.java, Integer.TYPE, Integer.TYPE)
        private val service = access.service("uri_grants", "android.app.IUriGrantsManager")
        private val grant = try {
            HukoriCallTarget(service.api, service.type).required("grantUriPermissionFromOwner", Void.TYPE,
                IBinder::class.java, Integer.TYPE, String::class.java, Uri::class.java,
                Integer.TYPE, Integer.TYPE, Integer.TYPE)
        } catch (failure: Throwable) {
            try { service.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }

        override val valid get() = service.valid
        override fun create() = create.invokeWithArguments("hukori-clipboard-import") as IBinder
        override fun grant(owner: IBinder, sourceUid: Int, targetPackage: String, source: Source, targetUser: Int) {
            grant.invokeWithArguments(owner, sourceUid, targetPackage, source.uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION, source.user, targetUser)
        }
        override fun revoke(owner: IBinder) {
            // A null URI removes all read grants belonging to this owner, across source users.
            revoke.invokeWithArguments(owner, null, Intent.FLAG_GRANT_READ_URI_PERMISSION, 0)
        }
        override fun close() = service.close()
    }

    private val retained = LinkedHashSet<IBinder>()
    private var closed = false
    val valid get() = !closed && grants.valid

    data class Source(val uri: Uri, val user: Int) {
        val qualified: Uri get() = uri.buildUpon().encodedAuthority("$user@${uri.encodedAuthority}").build()
    }

    companion object {
        fun source(value: String, defaultUser: Int): Source {
            val uri = Uri.parse(value)
            require(uri.scheme == "content")
            val authority = requireNotNull(uri.encodedAuthority)
            val at = authority.indexOf('@')
            val user = if (at < 0) defaultUser else requireNotNull(authority.substring(0, at).toIntOrNull())
            val provider = authority.substring(at + 1)
            require(user in 0..21474 && provider.isNotBlank() && '@' !in provider && '%' !in provider)
            return Source(uri.buildUpon().encodedAuthority(provider).build(), user)
        }
    }

    fun <T> read(value: String, sourceUid: Int, action: (Uri) -> T): T {
        check(valid)
        check(retained.size < 128) { "剪贴板图片授权尚未释放" }
        require(sourceUid >= 0) { "剪贴板图片写入身份未知" }
        // Unqualified URIs belong to the writing UID's user, even for a cross-profile clip.
        val source = source(value, sourceUid / 100000)
        val identity = Binder.clearCallingIdentity()
        try {
            val owner = grants.create()
            retained.add(owner)
            var failure: Throwable? = null
            try {
                grants.grant(owner, sourceUid, packageName, source, Process.myUid() / 100000)
                return action(source.qualified)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    grants.revoke(owner)
                    retained.remove(owner)
                } catch (cleanup: Throwable) {
                    if (failure == null) throw cleanup else failure.addSuppressed(cleanup)
                }
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun close() {
        closed = true
        val identity = Binder.clearCallingIdentity()
        try {
            var failure: Throwable? = null
            retained.toList().forEach { owner ->
                try {
                    grants.revoke(owner)
                    retained.remove(owner)
                } catch (error: Throwable) {
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                }
            }
            if (retained.isEmpty()) grants.close()
            failure?.let { throw it }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }
}
