package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Debug
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.hewei.hukori.model.*
import com.hewei.hukori.network.*
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/** Real Android transport/storage in the app UID, exclusively owned files and loopback servers.
 * No runtime binding, SystemUI operations, VPN changes, user files or framework reloading. */
object NetworkDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation) = run(runner, null)
    @JvmStatic fun run(runner: Instrumentation, physicalArgs: Bundle?) {
        check(NetworkReleaseChecks.ownedPackage(runner.targetContext.packageName)) { "Direct engine checks require the owned unminified package" }
        val root = File(runner.targetContext.cacheDir, "hukori-network-check-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val context = object : ContextWrapper(runner.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(root, "private").apply { mkdirs() }
        }
        val evidence = JSONObject().put("scope", "Android app UID / loopback / owned storage")
            .put("uid", android.os.Process.myUid()).put("root", root.path)
        val cases = JSONArray(); evidence.put("cases", cases)
        val cleanup = JSONArray(); evidence.put("cleanup", cleanup)
        val ownedThreads = CopyOnWriteArrayList<Thread>()
        var failure: Throwable? = null
        val backgroundFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            backgroundFailure.compareAndSet(null, error)
            runCatching { java.nio.file.Files.write(File(root, "uncaught.txt").toPath(), android.util.Log.getStackTraceString(error).toByteArray(java.nio.charset.StandardCharsets.UTF_8)) }
        }
        fun case(name: String, work: () -> Unit) {
            val start = System.nanoTime()
            val row = JSONObject().put("name", name)
            try { work(); backgroundFailure.get()?.let { throw it }; row.put("passed", true) }
            catch (error: Throwable) { row.put("passed", false).put("error", android.util.Log.getStackTraceString(error)); throw error }
            finally { row.put("elapsedNs", System.nanoTime() - start); cases.put(row); runner.sendStatus(0, Bundle().apply { putString("networkCase", row.toString()) }) }
        }
        val admissionEvidence = JSONObject(); evidence.put("admission", admissionEvidence)
        val admission = OwnedNetworkAdmission(runner, admissionEvidence)
        try {
            admission.start()
            evidence.put("before", resources())
            okhttp3.OkHttp.initialize(context)
            Fixture("primary", cleanup, ownedThreads).use { server ->
                Fixture("redirect", cleanup, ownedThreads).use { other ->
                    server.redirect = other.url("/echo")
                    HukoriAndroidNetworkEnvironment(context, HukoriNetworkIdentity.APPLICATION).use { environment ->
                        HukoriCookieSessions().use { cookies ->
                            val clients = HukoriHttpClients(environment, cookies)
                            val transport = HukoriHttpTransport(clients)
                            val control = lane("hukori-network-check-control", 1, ownedThreads)
                            val io = lane("hukori-network-check-io", 4, ownedThreads)
                            val timers = ScheduledThreadPoolExecutor(1, { work ->
                                ownedThread(work, "hukori-network-check-deadline", ownedThreads)
                            }).apply { removeOnCancelPolicy = true }
                            var workFailure: Throwable? = null
                            try {
                                fun request(path: String) = HukoriHttpRequestSpec(url = server.url(path),
                                    network = HukoriNetworkProfile(proxy = HukoriProxySpec(HukoriProxyMode.NONE)),
                                    timeouts = HukoriHttpTimeouts(overallMs = 10_000), outputs = emptyList())
                                fun call(spec: HukoriHttpRequestSpec, session: String = "owned-check"): HukoriHttpOutcome {
                                    val result = CompletableFuture<HukoriHttpOutcome>()
                                    val handle = transport.execute(spec, session) { result.complete(it) }
                                    return try { result.get(15, TimeUnit.SECONDS) } finally { handle.close() }
                                }
                                if (physicalArgs != null && physicalArgs.getString("networkPhysicalPeer") == "https://example.com/") {
                                    // Fixed public read-only endpoint. No user payload, credentials,
                                    // proxy, adb reverse, policy change or private-network fallback.
                                    val direct = HukoriNetworkProfile(route = HukoriNetworkRoute.DIRECT,
                                        proxy = HukoriProxySpec(HukoriProxyMode.NONE))
                                    val binding = environment.route(direct)
                                    val handle = binding.key.substringBefore(':').toLong()
                                    val manager = context.getSystemService(ConnectivityManager::class.java)
                                    val selected = manager.allNetworks.single { it.networkHandle == handle }
                                    val caps = checkNotNull(manager.getNetworkCapabilities(selected))
                                    check(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                                    val links = checkNotNull(manager.getLinkProperties(selected))
                                    val localAddresses = links.linkAddresses.map { it.address.hostAddress }
                                    val physical = JSONObject().put("route", "DIRECT").put("identity", "APPLICATION")
                                        .put("publicPeer", true).put("peer", "https://example.com/")
                                        .put("handle", handle).put("interface", links.interfaceName)
                                        .put("addresses", JSONArray(localAddresses)).put("usesAdbReverse", false)
                                    evidence.put("physicalNetwork", physical)
                                    var addresses = emptyList<InetAddress>()
                                    case("selected_direct_network_dns") {
                                        val lookup = io.submit<List<InetAddress>> { binding.dns.lookup("example.com") }
                                        addresses = try { lookup.get(15, TimeUnit.SECONDS) } finally { lookup.cancel(true) }
                                        check(addresses.isNotEmpty() && addresses.size <= 32)
                                        check(addresses.none { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isSiteLocalAddress || it.isMulticastAddress })
                                        physical.put("dnsHost", "example.com").put("dnsAddresses", JSONArray(addresses.map { it.hostAddress }))
                                    }
                                    case("selected_direct_network_bound_socket") {
                                        val peer = addresses.first { it is Inet4Address }
                                        val socket = java.util.concurrent.atomic.AtomicReference<Socket?>()
                                        val connected = io.submit<JSONObject> {
                                            binding.sockets.createSocket().use { value ->
                                                socket.set(value)
                                                try {
                                                    check(!Thread.currentThread().isInterrupted)
                                                    value.connect(InetSocketAddress(peer, 443), 8_000)
                                                    val local = checkNotNull(value.localAddress.hostAddress)
                                                    check(local in localAddresses && !value.localAddress.isLoopbackAddress)
                                                    JSONObject().put("socketLocal", local).put("remote", peer.hostAddress)
                                                        .put("remotePort", 443).put("connected", value.isConnected)
                                                } finally { socket.compareAndSet(value, null) }
                                            }
                                        }
                                        val value = try { connected.get(12, TimeUnit.SECONDS) }
                                            finally { try { socket.getAndSet(null)?.close() } finally { connected.cancel(true) } }
                                        physical.put("boundSocket", value)
                                    }
                                    case("selected_direct_network_http_transport") {
                                        val value = call(request("/").copy(url = "https://example.com/", network = direct, maximumBodyBytes = 16_384))
                                        check(value.success && value.status == 200 && checkNotNull(value.body).contains("Example Domain")) { value.toString() }
                                        check(environment.route(direct).key.substringBefore(':').toLong() == handle)
                                        physical.put("http", JSONObject().put("status", value.status).put("success", value.success)
                                            .put("bodyBytes", value.bodyBytes).put("bodySha256", sha(checkNotNull(value.body).toByteArray(Charsets.UTF_8)))
                                            .put("finalUrl", value.finalUrl).put("protocol", value.protocol))
                                            .put("httpElapsedMs", value.timing.elapsedMs)
                                    }
                                } else if (physicalArgs != null) {
                                    val peer = URI(checkNotNull(physicalArgs.getString("networkPhysicalPeer")))
                                    check(peer.scheme == "http" && peer.userInfo == null && peer.query == null && peer.fragment == null)
                                    check(peer.host.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) && peer.port in 1024..65535)
                                    val peerAddress = InetAddress.getByName(peer.host)
                                    check(peerAddress.isSiteLocalAddress && !peerAddress.isLoopbackAddress)
                                    val nonce = peer.path.removePrefix("/hukori-network/")
                                    check(peer.path == "/hukori-network/$nonce" && UUID.fromString(nonce).toString() == nonce)
                                    val direct = HukoriNetworkProfile(route = HukoriNetworkRoute.DIRECT,
                                        proxy = HukoriProxySpec(HukoriProxyMode.NONE))
                                    val binding = environment.route(direct)
                                    val handle = binding.key.substringBefore(':').toLong()
                                    val manager = context.getSystemService(ConnectivityManager::class.java)
                                    val selected = manager.allNetworks.single { it.networkHandle == handle }
                                    val caps = checkNotNull(manager.getNetworkCapabilities(selected))
                                    check(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                                    val links = checkNotNull(manager.getLinkProperties(selected))
                                    val localAddresses = links.linkAddresses.map { it.address.hostAddress }
                                    val physical = JSONObject().put("route", "DIRECT").put("identity", "APPLICATION")
                                        .put("handle", handle).put("interface", links.interfaceName).put("addresses", JSONArray(localAddresses))
                                        .put("peer", peer.toASCIIString()).put("nonce", nonce).put("usesAdbReverse", false)
                                    evidence.put("physicalNetwork", physical)
                                    case("selected_direct_network_dns") {
                                        val lookup = io.submit<List<String>> { binding.dns.lookup("example.com").map { checkNotNull(it.hostAddress) } }
                                        val addresses = try { lookup.get(20, TimeUnit.SECONDS) } finally { lookup.cancel(true) }
                                        check(addresses.isNotEmpty() && addresses.size <= 32)
                                        physical.put("dnsHost", "example.com").put("dnsAddresses", JSONArray(addresses))
                                    }
                                    case("selected_direct_network_bound_socket") {
                                        val socket = java.util.concurrent.atomic.AtomicReference<Socket?>()
                                        val exchange = io.submit<JSONObject> {
                                            binding.sockets.createSocket().use { connected ->
                                                socket.set(connected)
                                                try {
                                                    check(!Thread.currentThread().isInterrupted)
                                                    connected.connect(InetSocketAddress(peerAddress, peer.port), 5_000)
                                                    connected.soTimeout = 5_000
                                                    val localAddress = checkNotNull(connected.localAddress.hostAddress)
                                                    check(localAddress in localAddresses)
                                                    connected.getOutputStream().apply {
                                                        write(("GET ${peer.rawPath} HTTP/1.1\r\nHost: ${peer.host}:${peer.port}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                                                        flush()
                                                    }
                                                    val received = ByteArrayOutputStream(); val buffer = ByteArray(1024)
                                                    val input = connected.getInputStream()
                                                    while (received.size() < 8192) {
                                                        val count = input.read(buffer, 0, minOf(buffer.size, 8192 - received.size()))
                                                        if (count <= 0) break
                                                        received.write(buffer, 0, count)
                                                    }
                                                    check(received.size() < 8192) { "Owned physical response exceeded budget" }
                                                    val response = received.toString("UTF-8")
                                                    check(response.startsWith("HTTP/1.1 200 ") && response.contains("\r\n\r\n"))
                                                    val body = JSONObject(response.substringAfter("\r\n\r\n"))
                                                    check(body.getString("nonce") == nonce && body.getString("peer") == localAddress)
                                                    body.put("socketLocal", localAddress)
                                                } finally { socket.compareAndSet(connected, null) }
                                            }
                                        }
                                        val response = try { exchange.get(15, TimeUnit.SECONDS) }
                                            finally { try { socket.getAndSet(null)?.close() } finally { exchange.cancel(true) } }
                                        physical.put("boundSocket", response)
                                    }
                                    case("selected_direct_network_http_transport") {
                                        val outcome = call(request("/").copy(url = peer.toASCIIString(), network = direct, maximumBodyBytes = 8192))
                                        check(outcome.success && outcome.status == 200) { outcome.toString() }
                                        val body = JSONObject(checkNotNull(outcome.body))
                                        check(body.getString("nonce") == nonce && body.getString("peer") in localAddresses)
                                        check(environment.route(direct).key.substringBefore(':').toLong() == handle)
                                        physical.put("http", body).put("httpElapsedMs", outcome.timing.elapsedMs)
                                    }
                                }
                                case("typed_outputs_duplicate_headers_json_null_missing") {
                                    val spec = request("/json").copy(outputs = listOf(
                                        HukoriHttpOutput(field = HukoriHttpOutputField.STATUS, name = "code"),
                                        HukoriHttpOutput(field = HukoriHttpOutputField.JSON_POINTER, name = "number", pointer = "/n"),
                                        HukoriHttpOutput(field = HukoriHttpOutputField.JSON_POINTER, name = "nothing", pointer = "/nil"),
                                        HukoriHttpOutput(field = HukoriHttpOutputField.JSON_POINTER, name = "missing", pointer = "/missing", required = false)))
                                    val result = call(spec); check(result.success) { result.toString() }
                                    val values = HukoriNetworkActions.outputs(spec, result)
                                    check(values["code"] == 200 && values["number"] == 7L && values.containsKey("nothing") && values["nothing"] == null)
                                    check(result.headers.entries.single { it.key.equals("X-Repeat", true) }.value == listOf("one", "two"))
                                    check(result.extractions.getValue(spec.outputs.last().id).state == HukoriJsonState.MISSING)
                                }
                                case("cross_origin_redirect_strips_sensitive_headers") {
                                    val result = call(request("/redirect").copy(cookies = HukoriCookieSpec(HukoriCookieMode.NONE),
                                        auth = HukoriHttpAuth(HukoriHttpAuthKind.BEARER, token = "owned-secret"),
                                        headers = listOf(HukoriHttpField(name = "Cookie", value = "private=owned"), HukoriHttpField(name = "X-Secret", value = "owned", sensitive = true))))
                                    check(result.success && result.redirects.size == 1)
                                    val seen = JSONObject(requireNotNull(result.body))
                                    check(!seen.has("authorization") && !seen.has("cookie") && !seen.has("x-secret"))
                                }
                                case("post_body_and_action_cookie_isolation") {
                                    val body = "owned-文本"
                                    val posted = call(request("/body").copy(method = "POST", body = HukoriHttpBody(kind = HukoriHttpBodyKind.TEXT, text = body)))
                                    check(posted.success && posted.body == body)
                                    check(call(request("/cookie"), "cookie-owner").success)
                                    check(JSONObject(call(request("/echo"), "cookie-owner").body!!).getString("cookie").contains("fixture=owned"))
                                    check(!JSONObject(call(request("/echo"), "other-owner").body!!).has("cookie"))
                                    cookies.endAction("cookie-owner"); cookies.endAction("other-owner")
                                }
                                case("body_budget_failure_is_not_truncated_success") {
                                    val result = call(request("/large").copy(maximumBodyBytes = 16))
                                    check(!result.success && result.error != null && result.body == null)
                                }
                                val port = object : HukoriHttpPort {
                                    override fun request(spec: HukoriHttpRequestSpec, session: String, complete: (HukoriHttpOutcome) -> Unit) = transport.execute(spec, session, complete)
                                    override fun endSession(session: String) = cookies.endAction(session)
                                }
                                fun batch(spec: HukoriHttpBatchSpec, resolve: (HukoriHttpRequestSpec, Map<String, Any?>) -> HukoriHttpRequestSpec): HukoriNetworkActionResult {
                                    val result = CompletableFuture<Result<HukoriNetworkActionResult>>()
                                    val handle = HukoriHttpBatchRunner(port, control).run(spec, resolve) { result.complete(it) }
                                    return try { result.get(20, TimeUnit.SECONDS).getOrThrow() } finally { handle.close() }
                                }
                                case("sequential_outputs_feed_next_real_request") {
                                    val first = request("/json").copy(outputs = listOf(HukoriHttpOutput(field = HukoriHttpOutputField.JSON_POINTER, name = "next", pointer = "/n")))
                                    val second = request("/body").copy(method = "POST", body = HukoriHttpBody(kind = HukoriHttpBodyKind.TEXT, text = "{next}"),
                                        outputs = listOf(HukoriHttpOutput(name = "echo")))
                                    val result = batch(HukoriHttpBatchSpec(requests = listOf(first, second))) { r, values ->
                                        HukoriNetworkActions.resolve(r, object : InputReferences.Source {
                                            override fun names(kind: InputReferences.Kind) = if (kind == InputReferences.Kind.CONTEXT) values.keys else emptySet()
                                            override fun get(kind: InputReferences.Kind, name: String) = if (kind == InputReferences.Kind.CONTEXT && values.containsKey(name)) InputReferences.Value(values[name]) else null
                                        })
                                    }
                                    check(result.values["next"] == 7L && result.values["echo"] == "7")
                                }
                                case("parallel_outputs_keep_configured_order") {
                                    val requests = (0..3).map { i -> request("/body").copy(method = "POST", body = HukoriHttpBody(kind = HukoriHttpBodyKind.TEXT, text = "$i"), outputs = listOf(HukoriHttpOutput(name = "v$i"))) }
                                    val result = batch(HukoriHttpBatchSpec(mode = HukoriHttpBatchMode.PARALLEL, concurrency = 4, requests = requests)) { r, values -> check(values.isEmpty()); r }
                                    check(result.values.keys.toList() == listOf("v0", "v1", "v2", "v3"))
                                    (0..3).forEach { check(result.values["v$it"] == "$it") }
                                }
                                case("cancel_real_call_waits_for_callback") {
                                    val result = CompletableFuture<HukoriHttpOutcome>()
                                    val handle = transport.execute(request("/hold"), "cancel-owner") { result.complete(it) }
                                    check(server.holdStarted.await(10, TimeUnit.SECONDS))
                                    handle.close()
                                    try { check(!result.get(10, TimeUnit.SECONDS).success) } finally { server.releaseHold.countDown() }
                                    cookies.endAction("cancel-owner")
                                }
                                case("connection_reuse_raw_android_samples") {
                                    val samples = JSONArray()
                                    repeat(12) {
                                        val result = call(request("/json")); check(result.success)
                                        samples.put(JSONObject().put("elapsedMs", result.timing.elapsedMs).put("reused", result.timing.connectionReused))
                                    }
                                    check((1 until samples.length()).any { samples.getJSONObject(it).getBoolean("reused") })
                                    evidence.put("httpSamples", samples)
                                }
                                val engine = HukoriDownloadEngine(transport, io, timers)
                                HukoriNetworkPrivateStore(context).use { store ->
                                    val backend = HukoriStorageBackend(context, HukoriNetworkIdentity.APPLICATION, store)
                                    fun spec(name: String, connections: Int = 4) = HukoriDownloadSpec(request = request("/file"), checksum = true,
                                        connections = connections, segmentThresholdBytes = 1024L * 1024,
                                        destination = HukoriDownloadDestination(directory = File(root, "downloads").path, fileName = name))
                                    fun transfer(config: HukoriDownloadSpec, id: String, opened: HukoriStorageBackend.Opened, previous: HukoriDownloadCheckpoint = HukoriDownloadCheckpoint()): HukoriDownloadTransferResult {
                                        val done = CompletableFuture<Result<HukoriDownloadTransferResult>>()
                                        val handle = engine.transfer(config, id, previous, HukoriDescriptorTarget(requireNotNull(opened.descriptor)), {}) { done.complete(it) }
                                        return try { done.get(30, TimeUnit.SECONDS).getOrThrow() } finally { handle.close() }
                                    }
                                    fun download(config: HukoriDownloadSpec): HukoriDownloadTransferResult {
                                        val id = UUID.randomUUID().toString(); val opened = backend.open(id, config)
                                        val result = transfer(config, id, opened)
                                        val saved = backend.commit(HukoriStorageCommit(id, opened.lease.token, result.bytes, result.sha256)) { false }
                                        check(saved.published && saved.uri != null && saved.path != null)
                                        check(java.nio.file.Files.readAllBytes(File(saved.path!!).toPath()).contentEquals(server.data))
                                        check(result.sha256 == sha(server.data))
                                        check(backend.open(id, config).descriptor == null)
                                        return result
                                    }
                                    case("android_descriptor_segments_hash_and_publish") {
                                        val result = download(spec("segmented.bin")); check(result.checkpoint.segments.size == 4)
                                    }
                                    case("descriptor_persisted_lease_reopen_and_resume") {
                                        val config = spec("resume.bin"); val id = UUID.randomUUID().toString()
                                        val first = backend.open(id, config)
                                        val half = server.data.size / 2
                                        HukoriDescriptorTarget(requireNotNull(first.descriptor)).use { target -> target.write(0, server.data, half); target.force() }
                                        val checkpoint = HukoriDownloadCheckpoint(first.lease.requestDigest, config.request.url, "\"owned-v1\"", total = server.data.size.toLong(),
                                            segments = listOf(HukoriDownloadSegment(0, server.data.size - 1L, half.toLong())))
                                        // A new backend must use persisted ownership; no in-memory lease is handed over.
                                        val reopened = HukoriStorageBackend(context, HukoriNetworkIdentity.APPLICATION, store).open(id, config)
                                        val before = server.ranges.size
                                        val result = transfer(config, id, reopened, checkpoint)
                                        check(server.ranges.drop(before).contains("bytes=$half-${server.data.size - 1}"))
                                        val saved = backend.commit(HukoriStorageCommit(id, reopened.lease.token, result.bytes, result.sha256)) { false }
                                        check(java.nio.file.Files.readAllBytes(File(saved.path!!).toPath()).contentEquals(server.data))
                                    }
                                    case("identity_mismatch_does_not_create_stage") {
                                        val mismatch = spec("forbidden.bin").copy(destination = spec("forbidden.bin").destination.copy(identity = HukoriNetworkIdentity.SYSTEM_UI))
                                        check(runCatching { backend.open(UUID.randomUUID().toString(), mismatch) }.isFailure)
                                        check(!File(root, "downloads/forbidden.bin").exists())
                                    }
                                    case("single_segment_android_comparison_samples") {
                                        val samples = JSONArray()
                                        repeat(3) { round ->
                                            listOf(1, 4).forEach { connections ->
                                                val cpu = android.os.Process.getElapsedCpuTime(); val start = System.nanoTime()
                                                val result = download(spec("sample-$round-$connections.bin", connections))
                                                samples.put(JSONObject().put("connections", connections).put("round", round).put("bytes", result.bytes)
                                                    .put("elapsedNs", System.nanoTime() - start).put("processCpuMs", android.os.Process.getElapsedCpuTime() - cpu))
                                            }
                                        }
                                        evidence.put("downloadSamples", samples).put("measurementLimit", "loopback HTTP/1.1, app process CPU includes owned server; not radio/VPN/SystemUI or HTTP/2 throughput")
                                    }
                                }
                            } catch (error: Throwable) {
                                workFailure = error
                                throw error
                            } finally {
                                // Failure in one owner must not skip cleanup of the other owned resources.
                                // Keep the original test failure, and record each actual termination separately.
                                var cleanupFailure: Throwable? = null
                                fun clean(name: String, block: () -> Unit) {
                                    val row = JSONObject().put("step", name)
                                    try { block(); row.put("passed", true) }
                                    catch (error: Throwable) {
                                        row.put("passed", false).put("error", android.util.Log.getStackTraceString(error))
                                        val first = workFailure ?: cleanupFailure
                                        if (first == null) cleanupFailure = error
                                        else if (first !== error) first.addSuppressed(error)
                                    } finally { cleanup.put(row) }
                                }
                                clean("transport-close") { transport.close() }
                                clean("clients-close") { clients.close() }
                                clean("clients-terminated") { clients.terminated.get(15, TimeUnit.SECONDS) }
                                clean("cookies-action") { cookies.endAction("owned-check") }
                                clean("control-shutdown") { control.shutdown() }
                                clean("io-shutdown") { io.shutdown() }
                                clean("timers-shutdown") { timers.shutdownNow() }
                                clean("control-terminated") { check(control.awaitTermination(10, TimeUnit.SECONDS)) }
                                clean("io-terminated") { check(io.awaitTermination(10, TimeUnit.SECONDS)) }
                                clean("timers-terminated") { check(timers.awaitTermination(10, TimeUnit.SECONDS)) }
                                cleanupFailure?.let { throw it }
                            }
                        }
                    }
                }
            }
            case("owned_workers_terminated") {
                // Executor termination is a task/pool barrier; its last worker may still
                // be returning from Thread.run. Join exactly our recorded threads too.
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                val exits = JSONArray(); evidence.put("ownedThreadExits", exits)
                ownedThreads.forEach { worker ->
                    check(worker !== Thread.currentThread()) { "Cannot join the fixture caller" }
                    val before = worker.state.name
                    val started = System.nanoTime()
                    val remaining = until - started
                    if (worker.isAlive && remaining > 0) TimeUnit.NANOSECONDS.timedJoin(worker, remaining)
                    exits.put(JSONObject().put("name", worker.name).put("stateBefore", before)
                        .put("stateAfter", worker.state.name).put("alive", worker.isAlive)
                        .put("joinElapsedNs", System.nanoTime() - started))
                    check(!worker.isAlive) { "Owned fixture thread did not exit: ${worker.name} / ${worker.state}" }
                }
                val unexpected = Thread.getAllStackTraces().keys.filter {
                    it.isAlive && it.name.startsWith("hukori-network-check-")
                }
                check(unexpected.isEmpty()) { "Unretired fixture threads: ${unexpected.map { it.name to it.state }}" }
            }
            evidence.put("after", resources())
        } catch (error: Throwable) { failure = error; evidence.put("error", android.util.Log.getStackTraceString(error)) }
        finally {
            val admissionCleanup = JSONObject().put("step", "owned-foreground-released")
            try { admission.close(); admissionCleanup.put("passed", true) }
            catch (error: Throwable) {
                admissionCleanup.put("passed", false).put("error", android.util.Log.getStackTraceString(error))
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
            cleanup.put(admissionCleanup)
            backgroundFailure.get()?.let { error ->
                val first = failure
                if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
            }
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            failure?.let { evidence.put("error", android.util.Log.getStackTraceString(it)) }
            evidence.put("passed", failure == null).put("testCount", cases.length())
            try { java.nio.file.Files.write(File(root, "result.json").toPath(), evidence.toString(2).toByteArray(java.nio.charset.StandardCharsets.UTF_8)) }
            catch (error: Throwable) {
                evidence.put("exportError", android.util.Log.getStackTraceString(error))
                if (failure == null) failure = error else failure!!.addSuppressed(error)
                evidence.put("passed", false)
            }
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", "HUKORI_NETWORK passed=${failure == null} cases=${cases.length()}\n${evidence}")
            })
        }
    }

    private fun resources() = JSONObject().put("pssKb", Debug.getPss()).put("nativeAllocatedBytes", Debug.getNativeHeapAllocatedSize())
        .put("fdCount", File("/proc/self/fd").list()?.size ?: -1).put("threads", Thread.getAllStackTraces().keys.count { it.isAlive })
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun ownedThread(work: Runnable, name: String, ownedThreads: MutableList<Thread>) =
        Thread(work, name).apply { isDaemon = true; ownedThreads.add(this) }
    private fun lane(name: String, threads: Int, ownedThreads: MutableList<Thread>) =
        ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32),
            { work -> ownedThread(work, name, ownedThreads) })

    private class Fixture(private val owner: String, private val cleanup: JSONArray,
                          private val ownedThreads: MutableList<Thread>) : Closeable {
        val data = ByteArray(2 * 1024 * 1024 + 17) { (it % 251).toByte() }
        var redirect = ""
        val ranges = CopyOnWriteArrayList<String>()
        val holdStarted = CountDownLatch(1); val releaseHold = CountDownLatch(1)
        private val closing = AtomicBoolean()
        private val sockets = ConcurrentHashMap.newKeySet<Socket>()
        private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val workers = lane("hukori-network-check-server", 8, ownedThreads)
        private val acceptor = ownedThread({
            try {
                while (!closing.get()) {
                    val socket = listener.accept(); sockets.add(socket)
                    if (closing.get()) { sockets.remove(socket); socket.close(); continue }
                    try { workers.execute { serve(socket) } } catch (error: Throwable) { sockets.remove(socket); socket.close(); throw error }
                }
            } catch (error: IOException) { if (!closing.get()) throw error }
        }, "hukori-network-check-accept", ownedThreads).apply { start() }
        fun url(path: String) = "http://127.0.0.1:${listener.localPort}$path"
        private fun line(input: InputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() <= 8192) {
                val byte = input.read(); if (byte < 0) return null
                if (byte == 10) return bytes.toString("ISO-8859-1").removeSuffix("\r")
                bytes.write(byte)
            }
            error("Owned HTTP fixture header exceeded budget")
        }
        private fun serve(socket: Socket) {
            try { socket.use {
                val input = BufferedInputStream(it.getInputStream()); val output = BufferedOutputStream(it.getOutputStream())
                while (!closing.get()) {
                    val first = line(input) ?: return
                    val path = first.split(' ')[1].substringBefore('?')
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val text = line(input) ?: return; if (text.isEmpty()) break
                        headers[text.substringBefore(':').lowercase()] = text.substringAfter(':').trim()
                        check(headers.size <= 128)
                    }
                    val length = headers["content-length"]?.toInt() ?: 0; check(length in 0..1_048_576)
                    val body = ByteArray(length); DataInputStream(input).readFully(body)
                    var code = 200; val extra = ArrayList<Pair<String, String>>()
                    val response = when (path) {
                        "/json" -> { extra += "X-Repeat" to "one"; extra += "X-Repeat" to "two"; "{\"n\":7,\"nil\":null}".toByteArray() }
                        "/redirect" -> { code = 302; extra += "Location" to redirect; ByteArray(0) }
                        "/echo" -> JSONObject(headers as Map<*, *>).toString().toByteArray()
                        "/cookie" -> { extra += "Set-Cookie" to "fixture=owned; Path=/"; "ok".toByteArray() }
                        "/body" -> body
                        "/large" -> ByteArray(64) { 65 }
                        "/hold" -> { holdStarted.countDown(); check(releaseHold.await(15, TimeUnit.SECONDS)); "released".toByteArray() }
                        "/file" -> {
                            extra += "ETag" to "\"owned-v1\""
                            val range = headers["range"]
                            if (range == null) data else {
                                ranges.add(range); val span = range.removePrefix("bytes=").split('-').map(String::toInt)
                                code = 206; extra += "Content-Range" to "bytes ${span[0]}-${span[1]}/${data.size}"
                                data.copyOfRange(span[0], span[1] + 1)
                            }
                        }
                        else -> { code = 404; ByteArray(0) }
                    }
                    val head = buildString {
                        append("HTTP/1.1 $code Fixture\r\nContent-Length: ${response.size}\r\nConnection: keep-alive\r\n")
                        extra.forEach { (name, value) -> append("$name: $value\r\n") }; append("\r\n")
                    }
                    output.write(head.toByteArray(Charsets.ISO_8859_1)); output.write(response); output.flush()
                }
            } } catch (_: IOException) { /* Client cancellation / fixture shutdown closes the owned socket. */ }
            finally { sockets.remove(socket) }
        }
        override fun close() {
            closing.set(true); releaseHold.countDown()
            var failure: Throwable? = null
            fun clean(name: String, block: () -> Unit) {
                val row = JSONObject().put("step", "server-$owner-$name")
                try { block(); row.put("passed", true) }
                catch (error: Throwable) {
                    row.put("passed", false).put("error", android.util.Log.getStackTraceString(error))
                    val first = failure
                    if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
                } finally { cleanup.put(row) }
            }
            clean("listener-close") { listener.close() }
            clean("acceptor-terminated") { acceptor.join(5000); check(!acceptor.isAlive) }
            clean("sockets-close") {
                var socketFailure: Throwable? = null
                for (socket in sockets.toList()) try { socket.close() }
                catch (error: Throwable) {
                    val first = socketFailure
                    if (first == null) socketFailure = error else if (first !== error) first.addSuppressed(error)
                }
                socketFailure?.let { throw it }
            }
            clean("workers-shutdown") { workers.shutdown() }
            clean("workers-terminated") { check(workers.awaitTermination(10, TimeUnit.SECONDS)) }
            failure?.let { throw it }
        }
    }
}
