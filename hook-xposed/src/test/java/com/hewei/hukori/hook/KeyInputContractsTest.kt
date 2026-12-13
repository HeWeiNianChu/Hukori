package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class KeyInputContractsTest {
    @Test fun exportExactProductionSignaturesForSampleVerification() {
        fun SystemMethodDescriptor.json()=buildJsonObject {
            put("owner",owner);put("name",name);put("result",result);put("parameters",JsonArray(parameters.map(::JsonPrimitive)))
        }
        fun SystemMethodQuery.descriptors()=parameters.map {SystemMethodDescriptor(declaringClass,name,it,returnType)}
        val data=buildJsonObject {
            put("keyguard",JsonArray(KeyInputContracts.keyguard.map{it.json()}))
            put("queue",JsonArray(KeyInputContracts.queue.descriptors().map{it.json()}))
            put("filter",JsonArray(KeyInputContracts.filter.descriptors().map{it.json()}))
            put("owner",JsonArray(KeyInputContracts.setFilter.descriptors().map{it.json()}))
            put("focus",JsonArray(KeyInputContracts.focusVariants.map{it.json()}))
            put("inject",JsonArray(KeyInputContracts.nativeInject.map{it.json()}))
            put("enable",JsonArray(KeyInputContracts.nativeEnable.map{it.json()}))
        }
        File("build/reports/key-input-contracts.json").apply{parentFile.mkdirs();writeText(data.toString())}
        assertEquals(3,KeyInputContracts.nativeInject.size)
        assertEquals(0x04000000,KeyInputContracts.POLICY_FILTERED)
        assertEquals(0x40000000,KeyInputContracts.POLICY_PASS_TO_USER)
    }
}
