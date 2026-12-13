package com.hewei.hukori.network

import com.hewei.hukori.model.*
import okhttp3.tls.HeldCertificate
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.*

class HukoriHttpClientsTest {
    private lateinit var directory: File
    private lateinit var cookies: HukoriCookieSessions
    private lateinit var clients: HukoriHttpClients
    @Before fun setup() {
        directory = Files.createTempDirectory("hukori-pool").toFile(); cookies = HukoriCookieSessions()
        clients = HukoriHttpClients(environment(), cookies)
    }
    @After fun cleanup() { clients.close(); clients.terminated.get(5, TimeUnit.SECONDS); cookies.close(); directory.deleteRecursively() }
    private fun environment(directoryProvider: () -> File = { directory }) = object : HukoriNetworkEnvironment {
        override val identity = "owned-test"
        override val cacheDirectory: File get() = directoryProvider()
        override fun route(profile: HukoriNetworkProfile) = HukoriRouteBinding(profile.route.name, proxy = Proxy.NO_PROXY)
        override fun cleartextAllowed(host: String) = true
        override fun openInput(location: String) = File(location).inputStream()
    }
    private fun request(n: Int = 0) = HukoriHttpRequestSpec(url = "https://example.invalid", cache = HukoriCacheMode.STANDARD,
        network = HukoriNetworkProfile(proxy = HukoriProxySpec(HukoriProxyMode.HTTP, "localhost", 8000 + n)))
    @Test fun concurrentSameProfileHasOnePoolAndOneCache() {
        val workers = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val jobs = (1..16).map { workers.submit<HukoriHttpClients.Lease> { start.await(); clients.acquire(request(), "shared", HukoriHttpTrace()) } }
            start.countDown()
            val leases = jobs.map { it.get(5, TimeUnit.SECONDS) }
            try { assertEquals(1, leases.map { it.client.connectionPool }.toSet().size); assertEquals(1, leases.map { it.client.cache }.toSet().size) }
            finally { leases.forEach { it.close() } }
        } finally { workers.shutdown(); assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS)) }
    }
    @Test fun closeWaitsForBorrowedLeaseAndNeverDisposesItEarly() {
        val lease = clients.acquire(request(), "shared", HukoriHttpTrace())
        clients.close()
        assertFalse(clients.terminated.isDone)
        lease.close(); clients.terminated.get(5, TimeUnit.SECONDS)
        assertThrows(IllegalStateException::class.java) { clients.acquire(request(), "shared", HukoriHttpTrace()) }
    }
    @Test fun evictedCacheIsClosedBeforeTheSameKeyCanBeReopened() {
        repeat(3) { repeat(12) { n -> clients.acquire(request(n), "shared", HukoriHttpTrace()).use { assertNotNull(it.client.cache) } } }
        clients.acquire(request(), "shared", HukoriHttpTrace()).use { assertNotNull(it.client.cache) }
    }
    @Test fun tlsParsingAndPoolAreReusedButDifferentTrustBytesAreIsolated() {
        val first = HeldCertificate.Builder().commonName("one").build().certificatePem()
        val second = HeldCertificate.Builder().commonName("two").build().certificatePem()
        fun spec(pem: String) = request().copy(network = HukoriNetworkProfile(tls = HukoriTlsSpec(caPem = pem)))
        clients.acquire(spec(first), "shared", HukoriHttpTrace()).use { a ->
            clients.acquire(spec(first), "shared", HukoriHttpTrace()).use { b ->
                assertSame(a.client.sslSocketFactory, b.client.sslSocketFactory); assertSame(a.client.connectionPool, b.client.connectionPool)
            }
            clients.acquire(spec(second), "shared", HukoriHttpTrace()).use { b -> assertNotSame(a.client.connectionPool, b.client.connectionPool) }
        }
    }
    @Test fun initializationAndCloseRaceDoesNotDeclareRetirementBeforeCacheExit() {
        clients.close(); clients.terminated.get(5, TimeUnit.SECONDS)
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        clients = HukoriHttpClients(environment { started.countDown(); check(release.await(5, TimeUnit.SECONDS)); directory }, cookies)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val future = worker.submit { clients.acquire(request(), "test", HukoriHttpTrace()).close() }
            assertTrue(started.await(5, TimeUnit.SECONDS)); clients.close(); assertFalse(clients.terminated.isDone)
            release.countDown(); assertThrows(ExecutionException::class.java) { future.get(5, TimeUnit.SECONDS) }
            clients.terminated.get(5, TimeUnit.SECONDS)
        } finally { release.countDown(); worker.shutdown(); assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS)) }
    }
}
