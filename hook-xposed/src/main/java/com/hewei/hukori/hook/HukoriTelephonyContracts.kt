package com.hewei.hukori.hook

import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.reflect.Method
import java.util.concurrent.Executor

/** Select the complete registration/removal/listener family before constructing a callback. */
internal object HukoriTelephonyContracts {
    data class Callback(val register: Method, val unregister: Method)
    fun callback(manager: Class<*>, type: (String) -> Class<*>): Callback? {
        val callback: Class<*>
        val listener: Class<*>
        try {
            callback = type("android.telephony.TelephonyCallback")
            listener = type("android.telephony.TelephonyCallback\$UserMobileDataStateListener")
            callback.getConstructor()
        } catch(_: ClassNotFoundException) { return null }
        catch(_: NoSuchMethodException) { return null }
        if(!listener.isInterface || HukoriMethodContracts.optional(listener, "onUserMobileDataStateChanged", Void.TYPE, java.lang.Boolean.TYPE) == null) return null
        val register = HukoriMethodContracts.optional(manager, "registerTelephonyCallback", Void.TYPE, Executor::class.java, callback) ?: return null
        val unregister = HukoriMethodContracts.optional(manager, "unregisterTelephonyCallback", Void.TYPE, callback) ?: return null
        return Callback(register, unregister)
    }
}
