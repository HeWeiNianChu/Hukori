package com.hewei.hukori.hook

import android.os.Binder
import android.os.Process
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.ipc.IHukoriTileTelephonyPeer
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Borrowed phone endpoint; it neither installs hooks nor starts platform subscriptions. */
internal class QuickSettingsTileTelephonyHost(loader: ClassLoader, private val gate: GenerationGate) : IHukoriTileTelephonyPeer.Stub() {
    private val source by lazy {
        val members = SystemBarMembers(loader)
        val owner = "com.android.internal.telephony.data.PhoneSwitcher"
        val instance = members.method(owner, "getInstance", owner)
        val phones = members.method("com.android.internal.telephony.PhoneFactory", "getPhones", "com.android.internal.telephony.Phone[]")
        QuickSettingsMobileDataAccess(members, { instance.call() }, { phones.call() as? Array<*> }, {
            check(gate.enter()) { "runtime_reloading" }
            AutoCloseable { gate.leave() }
        })
    }
    override fun readActiveSubscription(): Int = QuickSettingsTileRpc.serve {
        check(Binder.getCallingUid() == Process.SYSTEM_UID) { "tile_telephony_caller" }
        gate.withLease { source.readActiveSubscription() }
    }
    override fun read(): IntArray = QuickSettingsTileRpc.serve {
        check(Binder.getCallingUid() == Process.SYSTEM_UID) { "tile_telephony_caller" }
        gate.withLease {
            val value = source.read()
            intArrayOf(value.subscriptionId, value.dataEnabled?.let { if (it) 1 else 0 } ?: -1)
        }
    }
}

private fun Method.call(): Any? = try { invoke(null) }
catch (failure: InvocationTargetException) { throw failure.targetException }
