package com.hewei.hukori.hook

import java.lang.reflect.InvocationTargetException

/** System-runtime read for the authenticated SystemUI UID, including a blocked default network.
 * No UID supplied by a remote caller is accepted. All platform work remains inside the lease.
 */
internal class QuickSettingsDefaultNetworkAccess(
    members: SystemBarMembers, private val manager: Any,
    private val caller: () -> Unit, private val validateUser: (Int) -> Unit,
    private val callingUid: () -> Int, private val clearIdentity: () -> Long,
    private val restoreIdentity: (Long) -> Unit, private val retain: () -> AutoCloseable,
) {
    private val current = members.method("android.net.ConnectivityManager", "getActiveNetworkForUid",
        "android.net.Network", "int", "boolean")

    fun read(user: Int): Any? {
        require(user >= 0)
        caller()
        val uid = callingUid()
        require(uid >= 0)
        return retain().use {
            validateUser(user)
            val identity = clearIdentity()
            try {
                val network = try { current.invoke(manager, uid, true) }
                    catch (failure: InvocationTargetException) { throw failure.targetException }
                validateUser(user)
                network
            } finally { restoreIdentity(identity) }
        }
    }
}
