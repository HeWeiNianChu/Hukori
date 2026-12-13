package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class SystemAuthenticationContractsTest {
    @Test fun durationOrderUsesTheActualSuccessAndLockoutSlots() {
        val aosp=SystemAuthenticationContracts.layout(listOf("int","java.time.Duration","boolean","boolean"))
        val hyper=SystemAuthenticationContracts.layout(listOf("int","boolean","java.time.Duration","boolean"))
        val aospArgs=arrayOf<Any>(10,java.time.Duration.ofSeconds(30),false,true)
        val hyperArgs=arrayOf<Any>(10,true,java.time.Duration.ZERO,false)
        assertEquals(false,aospArgs[aosp.success]);assertEquals(java.time.Duration.ofSeconds(30),aospArgs[aosp.lockout])
        assertEquals(true,hyperArgs[hyper.success]);assertEquals(java.time.Duration.ZERO,hyperArgs[hyper.lockout])
        assertThrows(IllegalArgumentException::class.java) { SystemAuthenticationContracts.layout(listOf("int","boolean","boolean","java.time.Duration")) }
    }
}
