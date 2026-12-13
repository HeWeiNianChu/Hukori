@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package com.hewei.hukori.runtime

import com.hewei.hukori.hook.ScreenPeerReads
import com.hewei.hukori.ipc.IHukoriScreenPeer
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

/** Successful input branch of 837ca5d ScreenEnhancementBroker, with owned Binder endpoints. */
class BaselineInputBroker(private val peers:List<IHukoriScreenPeer>):AutoCloseable {
    private val reads=ScreenPeerReads()
    fun text(target:InputNodeReference,request:JsonObject,token:RunToken):JsonObject {
        token.check()
        val matching=peers.filter { peer ->
            val until=minOf(token.deadlineNanos,System.nanoTime()+TimeUnit.SECONDS.toNanos(3))
            val reply=reads.read(token,until) { peer.input(buildJsonObject {
                put("target",Wire.json.encodeToJsonElement(target));put("command","probe");put("deadlineNanos",until)
            }.toString()) }
            Wire.json.parseToJsonElement(reply).jsonObject["available"]?.jsonPrimitive?.boolean==true
        }
        check(matching.size==1)
        val until=minOf(token.deadlineNanos,System.nanoTime()+TimeUnit.SECONDS.toNanos(3))
        val payload=JsonObject(request+mapOf("requestId" to JsonPrimitive(java.util.UUID.randomUUID().toString()),
            "target" to Wire.json.encodeToJsonElement(target),"deadlineNanos" to JsonPrimitive(until))).toString()
        return reads.read(token,until) { Wire.json.parseToJsonElement(matching.single().input(payload)).jsonObject }
    }
    override fun close()=reads.close()
}
