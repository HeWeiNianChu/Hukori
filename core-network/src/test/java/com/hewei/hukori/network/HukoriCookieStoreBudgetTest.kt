package com.hewei.hukori.network

import com.hewei.hukori.store.KeyValueStore
import org.junit.Assert.*
import org.junit.Test

class HukoriCookieStoreBudgetTest {
    private class Tx:KeyValueStore.Writer {
        val rows=java.util.TreeMap<String,ByteArray>()
        var blobReads=0
        override fun get(key:String)=rows[key].also { blobReads++ }
        override fun sizes(keys:List<String>)=keys.mapNotNull { key -> rows[key]?.let { key to it.size } }.toMap()
        override fun scanSizes(prefix:String,after:String,limit:Int)=rows.entries.filter { it.key.startsWith(prefix) && it.key>after }.take(limit).map { it.key to it.value.size }
        override fun put(key:String,value:ByteArray) { rows[key]=value }
        override fun delete(key:String) { rows.remove(key) }
        override fun scan(prefix:String,after:String,limit:Int)=rows.entries.filter { it.key.startsWith(prefix) && it.key>after }.take(limit).map { it.key to it.value }
    }
    @Test fun countLimitNeverEvictsAnotherNamedAccountAndStillAllowsExistingUpdates() {
        val tx=Tx();tx.put("task/owned",byteArrayOf(9))
        repeat(256) { HukoriCookieStoreBudget.write(tx,"named:$it",byteArrayOf(1)) }
        val failure=assertThrows(HukoriNetworkException::class.java) { HukoriCookieStoreBudget.write(tx,"named:overflow",byteArrayOf(2)) }
        assertEquals("COOKIE_STORAGE_CAPACITY",failure.code)
        HukoriCookieStoreBudget.write(tx,"named:0",byteArrayOf(3))
        assertArrayEquals(byteArrayOf(3),tx.get("cookie/named:0"));assertArrayEquals(byteArrayOf(9),tx.get("task/owned"))
        assertEquals(257,tx.rows.size)
    }
    @Test fun emptyPersistentJarReleasesItsRecordAndOnlyItsOwnRecord() {
        val tx=Tx();repeat(256) { HukoriCookieStoreBudget.write(tx,"named:$it",byteArrayOf(1)) }
        HukoriCookieStoreBudget.write(tx,"named:0",null)
        HukoriCookieStoreBudget.write(tx,"named:new",byteArrayOf(2))
        assertEquals(256,tx.rows.size);assertNull(tx.get("cookie/named:0"));assertNotNull(tx.get("cookie/named:1"))
    }
    @Test fun capacityChecksReadOnlyMetadataNotCookieCiphertext() {
        val tx=Tx()
        HukoriCookieStoreBudget.write(tx,"named:owned",ByteArray(1024))
        HukoriCookieStoreBudget.write(tx,"named:owned",ByteArray(2048))
        assertEquals(0,tx.blobReads)
    }
    @Test fun oversizedRecordIsRejectedBeforePublication() {
        val tx=Tx()
        assertThrows(IllegalArgumentException::class.java) { HukoriCookieStoreBudget.write(tx,"named:big",ByteArray(HukoriCookieStoreBudget.MAX_ENCRYPTED_BYTES+1)) }
        assertTrue(tx.rows.isEmpty())
    }
}
