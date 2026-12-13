package com.hewei.hukori.network

import com.hewei.hukori.model.*
import kotlinx.serialization.Serializable
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

@Serializable private data class HukoriStoredCookie(val name:String,val value:String,val expiresAt:Long,val domain:String,val path:String,val secure:Boolean,val httpOnly:Boolean,val hostOnly:Boolean) {
    fun cookie(): Cookie = Cookie.Builder().name(name).value(value).expiresAt(expiresAt).path(path).apply {
        if(hostOnly)hostOnlyDomain(domain)else domain(domain); if(secure)secure(); if(httpOnly)httpOnly()
    }.build()
}

/** Bounded, leased jars. Ending an action cannot clear cookies still borrowed by an actual Call. */
class HukoriCookieSessions(private val persistence: HukoriCookiePersistence? = null) : Closeable {
    class Lease internal constructor(val jar: CookieJar, private val release: () -> Unit) : Closeable {
        private val closed = AtomicBoolean()
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }
    private val jars = LinkedHashMap<String, Jar>(16, .75f, true)
    private var closed = false
    val hasActions: Boolean get() = synchronized(this) { jars.values.any { !it.persistent } }

    fun acquire(spec: HukoriCookieSpec, action: String): Lease {
        if (spec.mode == HukoriCookieMode.NONE) return Lease(CookieJar.NO_COOKIES) {}
        val key = if (spec.mode == HukoriCookieMode.NAMED) "named:${spec.session}" else "action:$action"
        var evicted: Jar? = null
        val jar = synchronized(this) {
            check(!closed) { "Cookie 会话已关闭" }
            jars[key]?.also { check(!it.ended) { "Cookie 会话仍在退出" }; it.users++ } ?: run {
                if (jars.size >= 64) {
                    // Only a persistent-only idle jar can be reloaded without losing session cookies.
                    evicted = jars.values.firstOrNull { it.persistent && it.users == 0 && !it.hasSessionCookies }
                        ?: throw HukoriNetworkException("COOKIE_CAPACITY", "同时打开的 Cookie 会话过多")
                    jars.remove(evicted!!.key)
                }
                Jar(key, spec.mode == HukoriCookieMode.NAMED).also { it.users = 1; jars[key] = it }
            }
        }
        evicted?.close()
        return Lease(jar) { release(jar) }
    }
    private fun release(jar: Jar) {
        val dispose = synchronized(this) {
            check(jar.users > 0); jar.users--
            (jar.users == 0 && (closed || jar.ended)).also { if (it) jars.remove(jar.key, jar) }
        }
        if (dispose) jar.close()
    }
    fun endAction(action: String) {
        val dispose = synchronized(this) {
            jars["action:$action"]?.also { it.ended = true }?.takeIf { it.users == 0 }?.also { jars.remove(it.key, it) }
        }
        dispose?.close()
    }
    override fun close() {
        val dispose = synchronized(this) {
            closed = true
            jars.values.toList().onEach { it.ended = true }.filter { it.users == 0 }.onEach { jars.remove(it.key, it) }
        }
        dispose.forEach(Jar::close)
    }
    private inner class Jar(val key: String, val persistent: Boolean) : CookieJar, Closeable {
        var users = 0 // guarded by the enclosing manager, never by the storage lock
        var ended = false
        @Volatile var hasSessionCookies = false
        private val cookies = LinkedHashMap<String, Cookie>()
        private val byteSizes = HashMap<String, Int>()
        private var cookieBytes = 0
        private var loaded = false
        private fun id(cookie: Cookie) = "${cookie.domain}\n${cookie.path}\n${cookie.name}"
        private fun put(cookie: Cookie) {
            val bytes = cookie.toString().toByteArray().size
            if(bytes > 8192)return
            val key = id(cookie)
            cookieBytes -= byteSizes.put(key,bytes) ?: 0
            cookieBytes += bytes; cookies[key] = cookie
        }
        private fun remove(key: String) { cookies.remove(key); cookieBytes -= byteSizes.remove(key) ?: 0 }
        private fun trim() {
            val now = System.currentTimeMillis()
            val iterator = cookies.entries.iterator()
            while(iterator.hasNext()) {
                val entry=iterator.next()
                if(entry.value.expiresAt <= now) { cookieBytes -= byteSizes.remove(entry.key) ?: 0; iterator.remove() }
            }
            while (cookies.size > 256 || cookieBytes > 128 * 1024) remove(cookies.entries.first().key)
            hasSessionCookies = cookies.values.any { !it.persistent }
        }
        private fun load() {
            if (loaded) return
            if (persistent) persistence?.read(key)?.let { text ->
                require(text.toByteArray().size <= 512 * 1024)
                HukoriNetworkActions.checkJson(text)
                val saved = Wire.json.decodeFromString<List<HukoriStoredCookie>>(text)
                require(saved.size <= 256)
                saved.forEach { stored -> put(stored.cookie()) }
            }
            trim(); loaded = true
        }
        private inline fun <T> storage(block: () -> T): T = try { block() }
            catch (error: HukoriNetworkException) { throw error }
            catch (_: Exception) { throw HukoriNetworkException("COOKIE_STORAGE", "Cookie 会话无法安全读取或保存") }
        @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> = storage {
            load(); trim(); cookies.values.filter { it.matches(url) }
        }
        @Synchronized override fun saveFromResponse(url: HttpUrl, values: List<Cookie>) = storage {
            load()
            values.forEach(::put)
            trim()
            if (persistent) persistence?.write(key, Wire.json.encodeToString(cookies.values.filter { it.persistent }.map {
                HukoriStoredCookie(it.name, it.value, it.expiresAt, it.domain, it.path, it.secure, it.httpOnly, it.hostOnly)
            }))
            Unit
        }
        @Synchronized override fun close() { cookies.clear(); byteSizes.clear(); cookieBytes = 0; loaded = false; hasSessionCookies = false }
    }
}
