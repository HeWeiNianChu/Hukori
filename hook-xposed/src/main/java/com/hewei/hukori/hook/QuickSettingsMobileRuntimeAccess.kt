package com.hewei.hukori.hook

/** Forward only an authenticated SystemUI request under system identity and the current generation. */
internal class QuickSettingsMobileRuntimeAccess<T>(
    private val caller: () -> Unit,
    private val validateUser: (Int) -> Unit,
    private val clearIdentity: () -> Long,
    private val restoreIdentity: (Long) -> Unit,
    private val retain: () -> AutoCloseable,
    private val readPhone: () -> T,
) {
    fun read(user: Int): T {
        require(user >= 0)
        caller()
        return retain().use {
            validateUser(user)
            val identity = clearIdentity()
            try { readPhone().also { validateUser(user) } }
            finally { restoreIdentity(identity) }
        }
    }
}
