package com.hewei.hukori.network

import com.hewei.hukori.model.*
import okhttp3.*
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.*

/** Pools/cache/TLS are isolated by UID, network generation, proxy and actual certificate bytes. */
class HukoriHttpClients(private val environment: HukoriNetworkEnvironment, private val cookies: HukoriCookieSessions) : Closeable {
    private class Entry(val key: String, val client: OkHttpClient, val cache: Cache?) {
        var users = 1
        var retired = false
        var disposing = false
        val disposed = CompletableFuture<Unit>()
    }
    class Lease internal constructor(val client: OkHttpClient, private val release: () -> Unit) : Closeable {
        private val closed = AtomicBoolean()
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }
    val terminated = CompletableFuture<Unit>()
    private var workerExited = false
    private var failure: Throwable? = null
    private val executor = object : ThreadPoolExecutor(16, 16, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { work -> Thread(work, "hukori-http").apply {
            isDaemon = true
            // Never hand an owned worker failure to Android RuntimeInit in SystemUI.
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                synchronized(this@HukoriHttpClients) { failure = failure ?: error }
                close()
            }
        } }) {
        override fun terminated() { synchronized(this@HukoriHttpClients) { workerExited = true }; checkTerminated() }
    }.apply { allowCoreThreadTimeOut(true) }
    private val dispatcher = Dispatcher(executor).apply { maxRequests = 16; maxRequestsPerHost = 8 }
    private val entries = LinkedHashMap<String, Entry>(8, .75f, true)
    private val creating = HashMap<String, CompletableFuture<Unit>>()
    private var closed = false
    private var completing = false
    private val cacheDirectory=lazy { HukoriHttpCacheDirectory(environment.cacheDirectory) }

    private class TlsMaterial(val spec: HukoriTlsSpec, val client: ByteArray) : Closeable {
        val digest = if (spec.caPem.isBlank() && spec.clientPkcs12.isBlank()) "platform" else
            digest((Wire.json.encodeToString(spec) + ":" + digest(client)).toByteArray())
        fun install(builder: OkHttpClient.Builder) {
            if (digest == "platform") return
            val trustStore = spec.caPem.takeIf { it.isNotBlank() }?.let { pem ->
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    val certificates = CertificateFactory.getInstance("X.509").generateCertificates(pem.byteInputStream())
                    require(certificates.isNotEmpty() && certificates.size <= 16) { "CA 证书数量无效" }
                    certificates.forEachIndexed { index, certificate -> setCertificateEntry("hukori-ca-$index", certificate) }
                }
            }
            val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }
                .trustManagers.filterIsInstance<X509TrustManager>().single()
            val keyManagers = if (client.isEmpty()) null else {
                val password = spec.clientPassword.toCharArray()
                try {
                    val store = KeyStore.getInstance("PKCS12").apply { client.inputStream().use { load(it, password) } }
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }.keyManagers
                } finally { password.fill('\u0000') }
            }
            val tls = SSLContext.getInstance("TLS").apply { init(keyManagers, arrayOf(manager), null) }
            builder.sslSocketFactory(tls.socketFactory, manager)
        }
        override fun close() { client.fill(0) }
    }

    @Suppress("UNUSED_PARAMETER")
    fun acquire(spec: HukoriHttpRequestSpec, action: String, trace: HukoriHttpTrace): Lease {
        // Recheck input bytes at preparation; expensive certificate parsing happens only on a pool miss.
        val route = environment.route(spec.network)
        val cookieLease = cookies.acquire(spec.cookies, action)
        try {
            val data = if (spec.network.tls.clientPkcs12.isBlank()) ByteArray(0)
                else environment.openInput(spec.network.tls.clientPkcs12).readBounded(524_288)
            val entry = TlsMaterial(spec.network.tls, data).use { tls ->
                val key = digest((environment.identity + "|" + route.key + "|" + Wire.json.encodeToString(spec.network.proxy) +
                    "|" + tls.digest + "|" + (spec.cache != HukoriCacheMode.OFF)).toByteArray())
                acquireEntry(key) { create(key, spec, route, tls) }
            }
            return try {
                Lease(entry.client.newBuilder().cookieJar(cookieLease.jar)
                    .connectTimeout(spec.timeouts.connectMs, TimeUnit.MILLISECONDS)
                    .readTimeout(spec.timeouts.readMs, TimeUnit.MILLISECONDS)
                    .writeTimeout(spec.timeouts.writeMs, TimeUnit.MILLISECONDS)
                    .callTimeout(spec.timeouts.overallMs, TimeUnit.MILLISECONDS).build()) {
                    try { release(entry) } finally { cookieLease.close() }
                }
            } catch (error: Throwable) { release(entry); throw error }
        } catch (error: Throwable) { cookieLease.close(); throw error }
    }

    private fun acquireEntry(key: String, create: () -> Entry): Entry {
        // Waiting is on real initialization/disposal completion, never timed state polling.
        while (true) {
            var wait: CompletableFuture<Unit>? = null
            var retired: Entry? = null
            var initialize: CompletableFuture<Unit>? = null
            synchronized(this) {
                check(!closed) { "网络连接池已关闭" }
                val existing = entries[key]
                if (existing != null && !existing.retired) { existing.users++; return existing }
                wait = existing?.disposed ?: creating[key]
                if (wait == null) {
                    if (entries.size + creating.size >= 8) {
                        retired = entries.values.firstOrNull { !it.retired && it.users == 0 }
                        if (retired == null) throw HukoriNetworkException("PROFILE_CAPACITY", "并发网络配置超过上限")
                        retired!!.retired = true
                        wait = retired!!.disposed
                    } else {
                        initialize = CompletableFuture<Unit>()
                        creating[key] = initialize!!
                    }
                }
            }
            retired?.let(::dispose)
            if (wait != null) { await(wait!!); continue }
            val signal = requireNotNull(initialize)
            var created: Entry? = null
            try {
                created = create()
                synchronized(this) {
                    check(!closed) { "网络连接池已关闭" }
                    entries[key] = created
                    creating.remove(key, signal)
                }
                signal.complete(Unit)
                return created
            } catch (error: Throwable) {
                // Leave the initialization promise installed until its Cache is actually closed.
                created?.let { entry ->
                    entry.retired = true; entry.users = 0
                    runCatching { entry.client.connectionPool.evictAll(); closeCache(entry) }
                        .onFailure { synchronized(this) { failure = failure ?: it } }
                }
                synchronized(this) { creating.remove(key, signal) }
                signal.completeExceptionally(error)
                checkTerminated()
                throw error
            }
        }
    }

    private fun create(key: String, spec: HukoriHttpRequestSpec, route: HukoriRouteBinding, tls: TlsMaterial): Entry {
        val owner=if(spec.cache==HukoriCacheMode.OFF)null else cacheDirectory.value
        var reserved=false
        var cache:Cache?=null
        try {
            if(owner!=null) {
                val path=owner.reserve(key);reserved=true
                cache=Cache(path,32L*1024*1024)
            }
            val builder = OkHttpClient.Builder().dispatcher(dispatcher).connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .socketFactory(route.sockets).dns(route.dns).followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).cache(cache)
                .eventListenerFactory { it.request().tag(HukoriHttpTrace::class.java) ?: EventListener.NONE }
            val proxy = spec.network.proxy
            when (proxy.mode) {
                HukoriProxyMode.NONE -> builder.proxy(Proxy.NO_PROXY)
                HukoriProxyMode.HTTP -> {
                    val manual = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxy.host, proxy.port))
                    // Plain HTTP proxy authentication is sent only on the actual proxy route.
                    // For HTTPS, CONNECT's preemptive authenticator handles it instead; never
                    // leak this header through the TLS tunnel to the origin.
                    if(proxy.username.isNotBlank())builder.addNetworkInterceptor { chain ->
                        val request=chain.request()
                        val next=if(!request.url.isHttps && chain.connection()?.route()?.proxy==manual)
                            request.newBuilder().header("Proxy-Authorization",Credentials.basic(proxy.username,proxy.password)).build() else request
                        chain.proceed(next)
                    }
                    builder.proxy(manual).proxyAuthenticator { actual, response ->
                        if (actual?.proxy != manual || response.request.header("Proxy-Authorization") != null || proxy.username.isBlank()) null
                        else response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(proxy.username, proxy.password)).build()
                    }
                }
                HukoriProxyMode.SYSTEM -> if (route.proxy != null) builder.proxy(route.proxy) else
                    builder.proxySelector(route.proxySelector ?: throw HukoriNetworkException("PROXY_UNAVAILABLE", "系统代理选择器不可用，未回退直连"))
            }
            tls.install(builder)
            return Entry(key, builder.build(), cache)
        } catch (error: Throwable) {
            try { cache?.close();if(reserved)owner!!.release(key) }
            catch(closeError:Throwable) { synchronized(this) { failure=failure ?: closeError };error.addSuppressed(closeError) }
            throw error
        }
    }
    private fun closeCache(entry:Entry) {
        entry.cache?.close()
        if(entry.cache!=null)cacheDirectory.value.release(entry.key)
    }
    private fun await(future: CompletableFuture<Unit>) {
        try { future.join() } catch (error: CompletionException) { throw (error.cause ?: error) }
    }
    private fun release(entry: Entry) {
        val destroy = synchronized(this) { check(entry.users > 0); --entry.users == 0 && entry.retired }
        if (destroy) dispose(entry)
    }
    private fun dispose(entry: Entry) {
        synchronized(this) { if (entry.disposing) return; check(entry.users == 0); entry.disposing = true }
        var error: Throwable? = null
        try { entry.client.connectionPool.evictAll() } catch (failure: Throwable) { error = failure }
        try { closeCache(entry) } catch (failure: Throwable) { error = error ?: failure }
        synchronized(this) {
            if (error == null) entries.remove(entry.key, entry) else failure = failure ?: error
        }
        if (error == null) entry.disposed.complete(Unit) else entry.disposed.completeExceptionally(error)
        checkTerminated()
    }
    private fun checkTerminated() {
        val result = synchronized(this) {
            if (!closed || !workerExited || completing || creating.isNotEmpty() || entries.values.any { it.users != 0 || !it.disposed.isDone }) return
            completing=true
            failure
        }
        if (result != null) { terminated.completeExceptionally(result);return }
        try {
            if(cacheDirectory.isInitialized())cacheDirectory.value.close()
            terminated.complete(Unit)
        } catch(error:Throwable) { terminated.completeExceptionally(error) }
    }
    override fun close() {
        val retired = synchronized(this) {
            if (closed) return
            closed = true
            entries.values.toList().onEach { it.retired = true }.filter { it.users == 0 }
        }
        dispatcher.cancelAll()
        retired.forEach(::dispose)
        executor.shutdown()
        checkTerminated()
    }
    internal fun cleartextAllowed(host: String) = environment.cleartextAllowed(host)
    internal fun openInput(path: String) = environment.openInput(path)
}
