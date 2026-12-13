package com.hewei.hukori.model

import kotlinx.serialization.json.*

object NfcNativeEvents {
    const val MIN_RUNTIME_VERSION=60
    fun isHost(process:String)=process==NfcTriggers.PACKAGE
    fun accepts(uid:Int,process:String,packages:Set<String>)=uid%100000==1027 && isHost(process) && NfcTriggers.PACKAGE in packages
    fun valid(event:TriggerEvent):Boolean {
        val uid=(event.values["uid"] as? JsonPrimitive)?.takeIf{it.isString}?.content ?: return false
        return event.provider==NfcTriggers.ID && event.id.length in 1..128 && event.values.keys==setOf("uid") &&
            !event.truncated && event.triggerIds.isEmpty() && event.triggerTags.isEmpty() && uid.isNotEmpty() && runCatching{NfcTriggers.normalize(uid)==uid}.getOrDefault(false)
    }
}
