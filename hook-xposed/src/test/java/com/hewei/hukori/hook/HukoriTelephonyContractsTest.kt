@file:Suppress("UNUSED_PARAMETER")
package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

class HukoriTelephonyContractsTest {
    class Callback
    interface Listener { fun onUserMobileDataStateChanged(enabled: Boolean) }
    interface WrongListener { fun onUserMobileDataStateChanged(enabled: Boolean): Boolean }
    class Complete {
        var calls = 0
        fun registerTelephonyCallback(executor: Executor, callback: Callback) { calls++ }
        fun unregisterTelephonyCallback(callback: Callback) { calls++ }
    }
    class Partial { fun registerTelephonyCallback(executor: Executor, callback: Callback) {} }
    private fun type(name: String) = when(name) {
        "android.telephony.TelephonyCallback" -> Callback::class.java
        "android.telephony.TelephonyCallback\$UserMobileDataStateListener" -> Listener::class.java
        else -> throw ClassNotFoundException(name)
    }
    @Test fun incompleteModernFamilyFallsBackBeforeAnyListenerIsRegistered() {
        assertNull(HukoriTelephonyContracts.callback(Partial::class.java, ::type))
        assertNull(HukoriTelephonyContracts.callback(Complete::class.java) { throw ClassNotFoundException(it) })
        assertNull(HukoriTelephonyContracts.callback(Complete::class.java) {
            if(it.endsWith("StateListener")) WrongListener::class.java else type(it)
        })
        val target = Complete()
        val route = HukoriTelephonyContracts.callback(Complete::class.java, ::type)!!
        assertEquals(0, target.calls)
        val listener = Callback()
        route.register.invoke(target, Executor { it.run() }, listener)
        route.unregister.invoke(target, listener)
        assertEquals(2, target.calls)
    }
}
