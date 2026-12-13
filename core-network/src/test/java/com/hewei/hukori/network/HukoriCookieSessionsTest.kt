package com.hewei.hukori.network

import com.hewei.hukori.model.*
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class HukoriCookieSessionsTest {
    private val url="https://example.test/".toHttpUrl()
    private fun cookie(name:String="session",persistent:Boolean=false,value:String="value")=Cookie.Builder()
        .name(name).value(value).hostOnlyDomain(url.host).path("/").apply {
            if(persistent)expiresAt(System.currentTimeMillis()+3_600_000)
        }.build()
    @Test fun endingSessionRetainsBorrowedJarUntilItsLastCallExits() {
        val manager=HukoriCookieSessions()
        val spec=HukoriCookieSpec(HukoriCookieMode.ACTION)
        val lease=manager.acquire(spec,"action")
        lease.jar.saveFromResponse(url,listOf(cookie()))
        manager.endAction("action")
        assertTrue(manager.hasActions)
        assertEquals(1,lease.jar.loadForRequest(url).size)
        assertThrows(IllegalStateException::class.java) { manager.acquire(spec,"action") }
        lease.close();lease.close();assertFalse(manager.hasActions)
        manager.acquire(spec,"action").use { assertTrue(it.jar.loadForRequest(url).isEmpty()) }
        manager.close()
    }
    @Test fun closeDoesNotClearAnotherCallsBorrowedCookies() {
        val manager=HukoriCookieSessions();val lease=manager.acquire(HukoriCookieSpec(),"held")
        lease.jar.saveFromResponse(url,listOf(cookie()));manager.close()
        assertEquals(1,lease.jar.loadForRequest(url).size);lease.close();assertFalse(manager.hasActions)
    }
    @Test fun onlyPersistentCookiesSurviveAPersistentJarReload() {
        val rows=HashMap<String,String>()
        val persistence=object:HukoriCookiePersistence {
            override fun read(key:String)=rows[key]
            override fun write(key:String,value:String) { rows[key]=value }
        }
        val spec=HukoriCookieSpec(HukoriCookieMode.NAMED,"account")
        HukoriCookieSessions(persistence).use { manager -> manager.acquire(spec,"one").use {
            it.jar.saveFromResponse(url,listOf(cookie("session"),cookie("persistent",true)))
        } }
        HukoriCookieSessions(persistence).use { manager -> manager.acquire(spec,"two").use {
            assertEquals(listOf("persistent"),it.jar.loadForRequest(url).map { cookie -> cookie.name })
        } }
    }
    @Test fun idlePersistentOnlyJarsCanBeEvictedWithoutLosingStoredCookies() {
        val rows=HashMap<String,String>()
        val store=object:HukoriCookiePersistence {
            override fun read(key:String)=rows[key]
            override fun write(key:String,value:String) { rows[key]=value }
        }
        HukoriCookieSessions(store).use { manager ->
            repeat(100) { n -> manager.acquire(HukoriCookieSpec(HukoriCookieMode.NAMED,"session$n"),"run").use {
                it.jar.saveFromResponse(url,listOf(cookie("persistent",true,"$n")))
            } }
            manager.acquire(HukoriCookieSpec(HukoriCookieMode.NAMED,"session0"),"run").use {
                assertEquals("0",it.jar.loadForRequest(url).single().value)
            }
        }
    }
    @Test fun storageFailureIsAnIOExceptionRatherThanAnUncaughtOkHttpWorkerFailure() {
        val store=object:HukoriCookiePersistence {
            override fun read(key:String):String?=throw IllegalStateException("private fixture failure")
            override fun write(key:String,value:String) { error("fixture") }
        }
        HukoriCookieSessions(store).use { manager -> manager.acquire(HukoriCookieSpec(HukoriCookieMode.NAMED,"account"),"run").use {
            val error=assertThrows(HukoriNetworkException::class.java) { it.jar.loadForRequest(url) }
            assertEquals("COOKIE_STORAGE",error.code);assertFalse(error.message.orEmpty().contains("private fixture"))
        } }
    }
    @Test fun cookieBytesAreBoundedAsWellAsTheEntryCount() {
        HukoriCookieSessions().use { manager -> manager.acquire(HukoriCookieSpec(),"run").use {
            it.jar.saveFromResponse(url,(0..100).map { n -> cookie("item$n",value="x".repeat(4096)) })
            assertTrue(it.jar.loadForRequest(url).sumOf { c -> c.toString().toByteArray().size }<=128*1024)
        } }
    }
}
