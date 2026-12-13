package com.hewei.hukori.network

import com.hewei.hukori.model.*
import mockwebserver3.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.*
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class HukoriDownloadEngineTest {
    private lateinit var directory: File
    private lateinit var server: MockWebServer
    private lateinit var clients: HukoriHttpClients
    private lateinit var http: HukoriHttpTransport
    private lateinit var cookies: HukoriCookieSessions
    private lateinit var io: ExecutorService
    private lateinit var timers: ScheduledExecutorService
    private lateinit var engine: HukoriDownloadEngine
    private val requests = CopyOnWriteArrayList<String?>()
    @Before fun start() {
        directory = Files.createTempDirectory("hukori-download-test").toFile()
        server = MockWebServer(); server.start()
        cookies = HukoriCookieSessions()
        clients = HukoriHttpClients(object : HukoriNetworkEnvironment {
            override val identity = "test-app"
            override val cacheDirectory = File(directory, "cache")
            override fun route(profile: HukoriNetworkProfile) = HukoriRouteBinding("test", proxy = java.net.Proxy.NO_PROXY)
            override fun cleartextAllowed(host: String) = true
            override fun openInput(location: String) = File(location).inputStream()
        }, cookies)
        http = HukoriHttpTransport(clients)
        io = Executors.newFixedThreadPool(3); timers = Executors.newSingleThreadScheduledExecutor()
        engine = HukoriDownloadEngine(http, io, timers)
    }
    @After fun stop() {
        http.close(); clients.close(); clients.terminated.get(10, TimeUnit.SECONDS)
        cookies.close(); io.shutdown(); timers.shutdownNow()
        assertTrue(io.awaitTermination(10, TimeUnit.SECONDS)); server.close(); directory.deleteRecursively()
    }
    private fun spec() = HukoriDownloadSpec(request = HukoriHttpRequestSpec(url = server.url("/file").toString(), outputs = emptyList()),
        segmentThresholdBytes = 1024 * 1024, checksum = true)
    private fun serve(data: String, etag: String? = "\"v1\"", ignoreSegments: Boolean = false, wrongRange: Boolean = false) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.headers["Range"]; requests.add(range)
                val response = MockResponse.Builder()
                if (etag != null) response.addHeader("ETag", etag)
                if (range == "bytes=0-0" && data.isEmpty()) return response.code(416).addHeader("Content-Range", "bytes */0").build()
                if (range == null || ignoreSegments && range != "bytes=0-0") return response.body(data).build()
                val (first, last) = range.removePrefix("bytes=").split('-').map(String::toInt)
                return response.code(206).addHeader("Content-Range", "bytes ${if (wrongRange && first != 0) first + 1 else first}-$last/${data.length}")
                    .body(data.substring(first, last + 1)).build()
            }
        }
    }
    private fun run(spec: HukoriDownloadSpec = spec(), previous: HukoriDownloadCheckpoint = HukoriDownloadCheckpoint(),
                    file: File = File(directory, "owned.part"), progress: (HukoriDownloadProgress) -> Unit = {}): Result<HukoriDownloadTransferResult> {
        val result = CompletableFuture<Result<HukoriDownloadTransferResult>>()
        val target = HukoriChannelTarget(FileChannel.open(file.toPath(), READ, WRITE, CREATE))
        engine.transfer(spec, "test-task", previous, target, progress) { result.complete(it) }
        return result.get(20, TimeUnit.SECONDS)
    }
    private fun sha(data: String) = MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
    @Test fun diskWriteFailureIsNotReportedAsNetworkFailureAndTheTargetActuallyCloses() {
        serve("owned fixture")
        val closed=java.util.concurrent.atomic.AtomicBoolean()
        val result=CompletableFuture<Result<HukoriDownloadTransferResult>>()
        val target=object:HukoriRandomAccessTarget {
            override fun size()=0L
            override fun truncate(length:Long) {}
            override fun write(offset:Long,bytes:ByteArray,count:Int) { throw java.io.IOException("disk full fixture") }
            override fun read(offset:Long,bytes:ByteArray):Int=error("must not hash a failed write")
            override fun force() {}
            override fun close() { closed.set(true) }
        }
        engine.transfer(spec(),"owned-disk-failure",HukoriDownloadCheckpoint(),target,{}) { result.complete(it) }
        assertEquals("STORAGE_IO",(result.get(10,TimeUnit.SECONDS).exceptionOrNull() as HukoriNetworkException).code)
        assertTrue(closed.get())
    }
    @Test fun boundedSegmentsProduceExactBytesAndWholeFileChecksum() {
        val data = "0123456789abcdef".repeat(131_073); serve(data)
        val result = run().getOrThrow()
        assertEquals(data.length.toLong(), result.bytes); assertEquals(sha(data), result.sha256)
        assertEquals(data, File(directory, "owned.part").readText())
        assertEquals(4, result.checkpoint.segments.size); assertEquals(5, requests.size)
    }
    @Test fun noStrongValidatorUsesOneStreamAndDoesNotResume() {
        val data = "no-validator-data"; serve(data, etag = "W/\"weak\"")
        val result = run().getOrThrow()
        assertEquals(data.length.toLong(), result.bytes); assertEquals(1, result.checkpoint.segments.size)
        assertEquals(listOf("bytes=0-0", null), requests)
    }
    @Test fun verifiedResumeReadsOnlyTheMissingRanges() {
        val data = "abcdefghijklmnopqrstuvwx"; serve(data)
        val spec = spec(); val file = File(directory, "resume.part")
        file.writeText(data.take(5) + "?".repeat(7) + data.substring(12, 16))
        val cp = HukoriDownloadCheckpoint(downloadDigest(spec), spec.request.url, "\"v1\"", total = data.length.toLong(),
            segments = listOf(HukoriDownloadSegment(0, 11, 5), HukoriDownloadSegment(12, 23, 4)))
        assertTrue(run(spec, cp, file).isSuccess)
        assertEquals(data, file.readText())
        assertEquals(setOf("bytes=0-0", "bytes=5-11", "bytes=16-23"), requests.toSet())
    }
    @Test fun changedValidatorDiscardsOldOffsetsInsteadOfMixingVersions() {
        val data = "new-version"; serve(data, "\"new\"")
        val spec = spec(); val file = File(directory, "old.part"); file.writeText("old-version")
        val cp = HukoriDownloadCheckpoint(downloadDigest(spec), spec.request.url, "\"old\"", total = data.length.toLong(),
            segments = listOf(HukoriDownloadSegment(0, data.length - 1L, 5)))
        assertTrue(run(spec, cp, file).isSuccess); assertEquals(data, file.readText())
        assertEquals(listOf("bytes=0-0", null), requests)
    }
    @Test fun ignoredRangeWaitsForReadersAndCheckpointerThenRestartsOnce() {
        val data = "abcdefgh".repeat(262_145); serve(data, ignoreSegments = true)
        val snapshots = CopyOnWriteArrayList<HukoriDownloadProgress>()
        val result = run(progress = { snapshots.add(it) }).getOrThrow()
        assertEquals(data, File(directory, "owned.part").readText()); assertEquals(sha(data), result.sha256)
        assertEquals(1, requests.count { it == null }); assertEquals(1, result.checkpoint.segments.size)
        assertEquals(snapshots.map { it.sequence }.distinct().size, snapshots.size)
    }
    @Test fun malformedContentRangeFailsWithoutPublishingOrFullRetry() {
        serve("abcdefgh".repeat(262_145), wrongRange = true)
        val error = run().exceptionOrNull() as HukoriNetworkException
        assertEquals("CONTENT_RANGE", error.code); assertEquals(0, requests.count { it == null })
    }
    @Test fun empty416IsAValidEmptyResource() {
        serve("")
        val result = run().getOrThrow(); assertEquals(0L, result.bytes); assertEquals(sha(""), result.sha256)
        assertEquals(1, requests.size)
    }
    @Test fun checksumFailureDoesNotReportSuccess() {
        serve("not-the-expected-data")
        val error = run(spec().copy(expectedSha256 = "0".repeat(64))).exceptionOrNull() as HukoriNetworkException
        assertEquals("CHECKSUM_MISMATCH", error.code)
    }
    @Test fun cancelInterruptsBodyAndClosesTargetOnlyAfterWriterExit() {
        val length = 1024
        server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Range", "bytes 0-0/$length").addHeader("ETag", "\"v1\"").body("a").build())
        server.enqueue(MockResponse.Builder().addHeader("ETag", "\"v1\"").body("a".repeat(length)).bodyDelay(30, TimeUnit.SECONDS).build())
        val file = File(directory, "cancel.part"); val delegate = HukoriChannelTarget(FileChannel.open(file.toPath(), READ, WRITE, CREATE))
        val closed = AtomicInteger()
        val target = object : HukoriRandomAccessTarget by delegate {
            override fun write(offset: Long, bytes: ByteArray, count: Int) { check(closed.get() == 0); delegate.write(offset, bytes, count) }
            override fun close() { assertEquals(0, closed.getAndIncrement()); delegate.close() }
        }
        val result = CompletableFuture<Result<HukoriDownloadTransferResult>>()
        val handle = engine.transfer(spec(), "cancel", HukoriDownloadCheckpoint(), target, {}) { result.complete(it) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)); assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        handle.close(); assertTrue(result.get(5, TimeUnit.SECONDS).isFailure); assertEquals(1, closed.get())
    }
}
