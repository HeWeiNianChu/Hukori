package com.hewei.hukori.network

import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import com.hewei.hukori.ipc.IHukoriNetworkCallback
import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** Real admission/close code with inert Android stubs; no SystemUI or framework reload is run. */
class HukoriNetworkEndpointReloadTest {
    @Test fun preparingReloadFreezesDirectPeerAdmissionBeforeAnyLibraryInitialization() {
        val host=HukoriNetworkEndpoint(ContextWrapper(null),HukoriNetworkIdentity.SYSTEM_UI,{})
        try {
            assertFalse(host.blocksHotReload);assertTrue(host.prepareReload())
            var error:HukoriNetworkError?=null
            host.invoke("fixture","HTTP","{}",null,object:IHukoriNetworkCallback.Stub() {
                override fun event(id:String,kind:String,payload:String,file:ParcelFileDescriptor?) {
                    assertEquals("error",kind);error=Wire.json.decodeFromString(payload)
                }
            })
            assertEquals("BUSY",error?.code);assertFalse(host.blocksHotReload)
            host.cancelReload();assertTrue(host.prepareReload())
        } finally { host.close();assertTrue(host.awaitClosed(5000)) }
    }
    @Test fun ownedWorkerExitDoesNotPretendSharedLibraryTasksWereUnloaded() {
        val host=HukoriNetworkEndpoint(ContextWrapper(null),HukoriNetworkIdentity.SYSTEM_UI,{})
        // Model a completed/partial initialization without Android network or database setup.
        val field=host.javaClass.getDeclaredField("libraryStarted").apply { isAccessible=true }
        (field.get(host) as AtomicBoolean).set(true)
        assertTrue(host.blocksHotReload);assertFalse(host.prepareReload())
        host.close();assertTrue(host.awaitClosed(5000));assertTrue(host.blocksHotReload)
    }
}
