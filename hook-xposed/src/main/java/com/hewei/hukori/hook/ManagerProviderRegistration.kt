package com.hewei.hukori.hook

import android.content.ContentResolver
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.Wire

internal object ManagerProviderRegistration {
    fun register(resolver: ContentResolver, runtime: IBinder, store: IBinder?) {
        val request = Bundle().apply {
            putBinder(Protocol.BINDER, runtime)
            putBinder(Protocol.STORE_BINDER, store)
        }
        fun exchange() {
            val client = checkNotNull(resolver.acquireUnstableContentProviderClient(Wire.AUTHORITY)) {
                "manager_provider_unavailable"
            }
            client.use {
                checkNotNull(it.call(Protocol.REGISTER, null, request)) { "manager_registration_not_acknowledged" }
            }
        }
        try { exchange() } catch (_: DeadObjectException) {
            // The framework invalidates the dead unstable provider. Registration of the same
            // Binder is idempotent; allow exactly one immediate reacquire for this death event.
            exchange()
        }
    }
}
