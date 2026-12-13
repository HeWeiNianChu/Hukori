package com.hewei.hukori.ipc

import android.os.IBinder

/** ServiceManager may be denied by SELinux; callers must retain Provider discovery. */
object ServiceDiscovery {
    const val STORE="hukori.store.v1"
    const val RUNTIME="hukori.runtime.v3"
    fun find(name: String): IBinder? = runCatching {
        (Class.forName("android.os.ServiceManager").getMethod("checkService",String::class.java).invoke(null,name) as? IBinder)
            ?.takeIf{it.interfaceDescriptor==if(name==STORE)"com.hewei.hukori.ipc.IHukoriStore" else "com.hewei.hukori.ipc.IHukoriRuntime"}
    }.getOrNull()
    fun publish(name: String,binder: IBinder): Boolean = runCatching {
        Class.forName("android.os.ServiceManager").getMethod("addService",String::class.java,IBinder::class.java).invoke(null,name,binder)
        find(name)==binder
    }.getOrDefault(false)
    /** A framework Binder tombstone cannot retain the retiring module's ClassLoader. */
    fun retire(name:String,binder:IBinder):Boolean {
        if(find(name)!=binder)return true
        return runCatching {
            Class.forName("android.os.ServiceManager").getMethod("addService",String::class.java,IBinder::class.java)
                .invoke(null,name,android.os.Binder())
            find(name)==null
        }.getOrDefault(false)
    }
}
