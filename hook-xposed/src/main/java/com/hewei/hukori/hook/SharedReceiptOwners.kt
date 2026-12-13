package com.hewei.hukori.hook

import java.util.concurrent.ConcurrentHashMap

/** acquire/release belong to the cleanup lane; callback lookup is concurrent and bounded. */
internal class SharedReceiptOwners<T:Any>(private val register:()->Unit,private val unregister:()->Unit) {
    private val owners=ConcurrentHashMap<String,T>()
    private var attempted=false
    private var ready=false
    fun acquire(id:String,owner:T) {
        require(owners.size<128 || owners[id]===owner) { "回执接收器任务达到上限" }
        check(owners[id]==null || owners[id]===owner)
        owners[id]=owner // Retain responsibility even if registration partially succeeds.
        if(!attempted) {
            attempted=true
            register()
            ready=true
        }
        check(ready) { "上次回执接收器注册尚未清理" }
    }
    operator fun get(id:String?)=id?.let(owners::get)
    fun release(id:String,owner:T) {
        if(owners[id]!==owner)return
        if(owners.size==1 && attempted) {
            unregister() // A failure keeps the owner/handle reachable for explicit cleanup.
            attempted=false;ready=false
        }
        owners.remove(id,owner)
    }
}
