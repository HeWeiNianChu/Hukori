package com.hewei.hukori.network

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Protocol
import okhttp3.tls.HeldCertificate
import okhttp3.tls.HandshakeCertificates
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.io.InputStream
import java.io.FilterInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.nio.file.Files
import java.util.concurrent.*

class HukoriHttpTransportTest {
    private lateinit var directory:File
    private lateinit var server:MockWebServer
    private lateinit var cookies:HukoriCookieSessions
    private lateinit var clients:HukoriHttpClients
    private lateinit var transport:HukoriHttpTransport
    private val openedInputs=AtomicInteger()
    private val closedInputs=AtomicInteger()
    private var inputFactory:(String)->InputStream={ File(it).inputStream() }
    @Before fun start() {
        directory=Files.createTempDirectory("hukori-http-test").toFile(); server=MockWebServer(); server.start()
        cookies=HukoriCookieSessions()
        clients=HukoriHttpClients(object:HukoriNetworkEnvironment {
            override val identity="test-owner"; override val cacheDirectory=directory
            override fun route(profile:HukoriNetworkProfile)=HukoriRouteBinding(profile.route.name,proxy=java.net.Proxy.NO_PROXY)
            override fun cleartextAllowed(host:String)=true
            override fun openInput(location:String):InputStream {
                val source=inputFactory(location);openedInputs.incrementAndGet()
                return object:FilterInputStream(source) {
                    private val closed=AtomicBoolean()
                    override fun close() { if(closed.compareAndSet(false,true))try { super.close() }finally { closedInputs.incrementAndGet() } }
                }
            }
        },cookies); transport=HukoriHttpTransport(clients)
    }
    @After fun stop() { transport.close(); clients.close(); clients.terminated.get(10,TimeUnit.SECONDS); cookies.close(); server.close(); directory.deleteRecursively() }
    private fun call(spec:HukoriHttpRequestSpec=HukoriHttpRequestSpec(url=server.url("/").toString()),session:String="test"):HukoriHttpOutcome {
        val result=CompletableFuture<HukoriHttpOutcome>(); transport.execute(spec,session) { result.complete(it) }; return result.get(10,TimeUnit.SECONDS)
    }
    @Test fun duplicateHeadersQueriesAndTypedJsonPointer() {
        server.enqueue(MockResponse.Builder().body("{\"data\":{\"n\":7,\"null\":null},\"a/b\":true}").addHeader("X-Test","one").addHeader("X-Test","two").build())
        val spec=HukoriHttpRequestSpec(url=server.url("/").toString(),query=listOf(HukoriHttpField(name="q",value="a b"),HukoriHttpField(name="q",value="二")),headers=listOf(HukoriHttpField(name="X-Repeat",value="1"),HukoriHttpField(name="X-Repeat",value="2")),outputs=listOf(HukoriHttpOutput(field=HukoriHttpOutputField.JSON_POINTER,name="number",pointer="/data/n"),HukoriHttpOutput(field=HukoriHttpOutputField.JSON_POINTER,name="empty",pointer="/data/null"),HukoriHttpOutput(field=HukoriHttpOutputField.JSON_POINTER,name="missing",pointer="/gone",required=false)))
        val result=call(spec); assertTrue(result.success); assertEquals(listOf("one","two"),result.headers.entries.first{it.key.equals("X-Test",true)}.value)
        val values=HukoriNetworkActions.outputs(spec,result); assertEquals(7L,values["number"]); assertTrue(values.containsKey("empty")); assertNull(values["empty"])
        assertEquals(HukoriJsonState.VALUE,result.extractions[spec.outputs[1].id]!!.state); assertEquals(HukoriJsonState.MISSING,result.extractions[spec.outputs[2].id]!!.state)
        val request=server.takeRequest(3,TimeUnit.SECONDS)!!; assertEquals(listOf("1","2"),request.headers.values("X-Repeat")); assertTrue(request.target.contains("q=a%20b"))
    }
    @Test fun crossOriginRedirectStripsAllSecrets() {
        MockWebServer().use { second -> second.start(); second.enqueue(MockResponse.Builder().body("ok").build())
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location",second.url("/target")).build())
            val result=call(HukoriHttpRequestSpec(url=server.url("/").toString(),auth=HukoriHttpAuth(HukoriHttpAuthKind.BEARER,token="private"),headers=listOf(HukoriHttpField(name="Cookie",value="manual=private"),HukoriHttpField(name="X-Secret",value="private",sensitive=true))))
            assertTrue(result.success); assertEquals(1,result.redirects.size)
            val actual=second.takeRequest(3,TimeUnit.SECONDS)!!; assertNull(actual.headers["Authorization"]); assertNull(actual.headers["Cookie"]); assertNull(actual.headers["X-Secret"])
        }
    }
    @Test fun redirect303DropsPostBodyBut307ReplaysBuffer() {
        server.enqueue(MockResponse.Builder().code(303).addHeader("Location","/next").build()); server.enqueue(MockResponse.Builder().body("ok").build())
        val post=HukoriHttpRequestSpec(url=server.url("/").toString(),method="POST",body=HukoriHttpBody(HukoriHttpBodyKind.TEXT,text="body"))
        assertTrue(call(post).success); assertEquals("POST",server.takeRequest().method); assertEquals("GET",server.takeRequest().method)
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location","/next").build()); server.enqueue(MockResponse.Builder().body("ok").build())
        assertTrue(call(post).success); assertEquals("body",server.takeRequest().body!!.utf8()); assertEquals("body",server.takeRequest().body!!.utf8())
    }
    @Test fun submittedWriteDoesNotReplayOn503RetryAfterZero() {
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After","0").body("no").build()); server.enqueue(MockResponse.Builder().body("must not be used").build())
        val result=call(HukoriHttpRequestSpec(url=server.url("/").toString(),method="POST",body=HukoriHttpBody(HukoriHttpBodyKind.TEXT,text="write")))
        assertEquals(503,result.status); assertEquals(1,server.requestCount)
    }
    @Test fun errorsPreserveStatusAndBodyWithoutSilentTruncation() {
        server.enqueue(MockResponse.Builder().code(401).body("denied").build())
        val denied=call(); assertFalse(denied.success); assertEquals(401,denied.status); assertEquals("denied",denied.body)
        server.enqueue(MockResponse.Builder().body("12345").build())
        val large=call(HukoriHttpRequestSpec(url=server.url("/").toString(),maximumBodyBytes=4)); assertEquals("BODY_TOO_LARGE",large.error?.code); assertNull(large.body); assertEquals(200,large.status)
    }
    @Test fun cookiesAreActionScopedAndReleased() {
        server.enqueue(MockResponse.Builder().addHeader("Set-Cookie","token=secret; Path=/").body("ok").build()); call(session="a"); server.takeRequest()
        server.enqueue(MockResponse.Builder().body("ok").build()); call(session="a"); assertEquals("token=secret",server.takeRequest().headers["Cookie"])
        server.enqueue(MockResponse.Builder().body("ok").build()); call(session="b"); assertNull(server.takeRequest().headers["Cookie"])
        cookies.endAction("a"); server.enqueue(MockResponse.Builder().body("ok").build()); call(session="a"); assertNull(server.takeRequest().headers["Cookie"])
    }
    @Test fun formRetainsDuplicateFieldsAndEncodesOnce() {
        server.enqueue(MockResponse.Builder().body("ok").build())
        call(HukoriHttpRequestSpec(url=server.url("/").toString(),method="POST",body=HukoriHttpBody(HukoriHttpBodyKind.FORM,fields=listOf(HukoriHttpField(name="x",value="a+b"),HukoriHttpField(name="x",value="二")))))
        assertEquals("x=a%2Bb&x=%E4%BA%8C",server.takeRequest().body!!.utf8())
    }
    private fun upload(parts:List<HukoriHttpPart>)=HukoriHttpRequestSpec(url=server.url("/upload").toString(),method="POST",
        body=HukoriHttpBody(HukoriHttpBodyKind.MULTIPART,parts=parts))
    @Test fun multipartPreservesBinaryDuplicateFieldsAndClosesOnlyOpenedSources() {
        val bytes=byteArrayOf(0,1,10,13,127,-128,-1,42)
        val file=File(directory,"owned-upload.bin").apply { writeBytes(bytes) }
        server.enqueue(MockResponse.Builder().body("accepted").build())
        val result=call(upload(listOf(
            HukoriHttpPart(name="tag",value="first"),HukoriHttpPart(name="tag",value="second"),
            HukoriHttpPart(name="payload",value=file.path,file=true,fileName="owned.bin"),
            HukoriHttpPart(name="ignored",value=File(directory,"must-not-open").path,file=true,enabled=false))))
        assertTrue(result.toString(),result.success)
        val received=server.takeRequest(3,TimeUnit.SECONDS)!!
        val type=received.headers["Content-Type"]!!;assertTrue(type.startsWith("multipart/form-data; boundary="))
        val boundary=type.substringAfter("boundary=")
        val raw=received.body!!.toByteArray().toString(Charsets.ISO_8859_1)
        val parts=raw.split("--$boundary").drop(1).dropLast(1)
        assertEquals(3,parts.size)
        assertTrue(parts[0].contains("name=\"tag\""));assertTrue(parts[0].endsWith("\r\n\r\nfirst\r\n"))
        assertTrue(parts[1].contains("name=\"tag\""));assertTrue(parts[1].endsWith("\r\n\r\nsecond\r\n"))
        assertTrue(parts[2].contains("name=\"payload\"; filename=\"owned.bin\""))
        assertTrue(parts[2].contains("Content-Type: application/octet-stream"))
        assertArrayEquals(bytes,parts[2].substringAfter("\r\n\r\n").removeSuffix("\r\n").toByteArray(Charsets.ISO_8859_1))
        assertEquals(1,openedInputs.get());assertEquals(1,closedInputs.get())
    }
    @Test fun streamedMultipartDoesNotReplayAfter307() {
        val file=File(directory,"one-shot.bin").apply { writeText("owned upload") }
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location","/must-not-replay").build())
        server.enqueue(MockResponse.Builder().body("must not be reached").build())
        val result=call(upload(listOf(HukoriHttpPart(name="payload",value=file.path,file=true))))
        assertFalse(result.success);assertEquals("BODY_NOT_REPLAYABLE",result.error?.code)
        assertEquals(1,server.requestCount);assertEquals(1,openedInputs.get());assertEquals(1,closedInputs.get())
    }
    @Test fun multipartReadFailureClosesSourceAndNeverRetriesSubmittedPost() {
        inputFactory={ object:InputStream() { override fun read():Int=throw IOException("owned upload read failure") } }
        server.enqueue(MockResponse.Builder().body("must not be accepted").build())
        val result=call(upload(listOf(HukoriHttpPart(name="payload",value="owned:failing",file=true))))
        assertFalse(result.success);assertNotNull(result.error)
        assertEquals(1,openedInputs.get());assertEquals(1,closedInputs.get())
    }
    @Test fun uploadCancellationWaitsForInputToExitAndClosesIt() {
        val reading=CountDownLatch(1);val release=CountDownLatch(1)
        inputFactory={ object:ByteArrayInputStream(ByteArray(128*1024) { 42 }) {
            override fun read(bytes:ByteArray,offset:Int,length:Int):Int {
                reading.countDown();check(release.await(5,TimeUnit.SECONDS)) { "Owned upload barrier expired" }
                return super.read(bytes,offset,length)
            }
        } }
        server.enqueue(MockResponse.Builder().body("must not complete").build())
        val done=CompletableFuture<HukoriHttpOutcome>()
        val handle=transport.execute(upload(listOf(HukoriHttpPart(name="payload",value="owned:held",file=true))),"cancel-upload") { done.complete(it) }
        try {
            assertTrue(reading.await(3,TimeUnit.SECONDS));handle.close()
            assertFalse("Cancellation must retain the in-flight source",done.isDone)
            assertEquals(0,closedInputs.get())
        }finally { release.countDown();handle.close() }
        val result=done.get(5,TimeUnit.SECONDS)
        assertEquals(HukoriHttpState.CANCELLED,result.state)
        assertEquals(1,openedInputs.get());assertEquals(1,closedInputs.get())
    }
    @Test fun cancellationStopsBodyAndCompletes() {
        server.enqueue(MockResponse.Builder().body("slow").bodyDelay(30,TimeUnit.SECONDS).build())
        val result=CompletableFuture<HukoriHttpOutcome>(); val handle=transport.execute(HukoriHttpRequestSpec(url=server.url("/").toString()),"cancel") { result.complete(it) }
        assertNotNull(server.takeRequest(3,TimeUnit.SECONDS)); handle.close(); assertFalse(result.get(3,TimeUnit.SECONDS).success)
    }
    @Test fun redirectLimitIsExplicit() {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location","/again").build())
        val result=call(HukoriHttpRequestSpec(url=server.url("/").toString(),redirects=HukoriRedirectSpec(maximum=0)))
        assertEquals("REDIRECT_LIMIT",result.error?.code); assertEquals(1,server.requestCount)
    }
    @Test fun invalidJsonAndJsonNullAreDifferent() {
        val spec=HukoriHttpRequestSpec(url=server.url("/").toString(),outputs=listOf(HukoriHttpOutput(field=HukoriHttpOutputField.JSON,name="json")))
        server.enqueue(MockResponse.Builder().body("null").build()); val valid=call(spec); assertTrue(valid.success); assertEquals(HukoriJsonState.VALUE,valid.jsonState)
        server.enqueue(MockResponse.Builder().body("{broken").build()); val invalid=call(spec); assertFalse(invalid.success); assertEquals(HukoriJsonState.INVALID,invalid.jsonState)
    }
    @Test fun http2UsesStrictCustomCaAndReusesConnection() {
        val cert=HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val tls=HandshakeCertificates.Builder().heldCertificate(cert).build()
        MockWebServer().use { secure -> secure.useHttps(tls.sslSocketFactory()); secure.protocols=listOf(Protocol.HTTP_2,Protocol.HTTP_1_1); secure.start()
            val spec=HukoriHttpRequestSpec(url=secure.url("/").toString(),network=HukoriNetworkProfile(tls=HukoriTlsSpec(caPem=cert.certificatePem())))
            secure.enqueue(MockResponse.Builder().body("first").build()); secure.enqueue(MockResponse.Builder().body("second").build())
            val first=call(spec); val second=call(spec); assertTrue(first.success); assertEquals("h2",second.protocol); assertTrue(second.timing.connectionReused)
        }
    }
    private fun routedFixture(proxy:java.net.Proxy=java.net.Proxy.NO_PROXY):Pair<MutableList<String>,java.util.concurrent.atomic.AtomicInteger> {
        transport.close();clients.close();clients.terminated.get(5,TimeUnit.SECONDS)
        val names=java.util.Collections.synchronizedList(ArrayList<String>())
        val sockets=java.util.concurrent.atomic.AtomicInteger()
        val factory=object:javax.net.SocketFactory() {
            override fun createSocket()=java.net.Socket().also { sockets.incrementAndGet() }
            override fun createSocket(host:String,port:Int)=error("unbound socket overload")
            override fun createSocket(host:String,port:Int,local:java.net.InetAddress,localPort:Int)=error("unbound socket overload")
            override fun createSocket(host:java.net.InetAddress,port:Int)=error("unbound socket overload")
            override fun createSocket(host:java.net.InetAddress,port:Int,local:java.net.InetAddress,localPort:Int)=error("unbound socket overload")
        }
        clients=HukoriHttpClients(object:HukoriNetworkEnvironment {
            override val identity="owned-route-fixture";override val cacheDirectory=directory
            override fun route(profile:HukoriNetworkProfile)=HukoriRouteBinding(profile.route.name,factory,
                okhttp3.Dns { host -> names.add(host);listOf(java.net.InetAddress.getByName("127.0.0.1")) },proxy)
            override fun cleartextAllowed(host:String)=true
            override fun openInput(location:String)=File(location).inputStream()
        },cookies)
        transport=HukoriHttpTransport(clients)
        return names to sockets
    }
    @Test fun explicitProxyResolvesTheProxyThroughTheSelectedRoutesDnsAndSocketFactory() {
        val (names,sockets)=routedFixture()
        server.enqueue(MockResponse.Builder().body("proxied").build())
        val result=call(HukoriHttpRequestSpec(url="http://origin.fixture/file",network=HukoriNetworkProfile(route=HukoriNetworkRoute.VPN,
            proxy=HukoriProxySpec(HukoriProxyMode.HTTP,"proxy.fixture",server.port))))
        assertTrue(result.success);assertEquals(listOf("proxy.fixture"),names);assertTrue(sockets.get()>0)
        assertEquals("origin.fixture",server.takeRequest().headers["Host"])
    }
    @Test fun noHttpProxyStillUsesTheExplicitRoutesDnsAndSockets() {
        val (names,sockets)=routedFixture(java.net.Proxy(java.net.Proxy.Type.HTTP,java.net.InetSocketAddress.createUnresolved("do-not-use.fixture",1)))
        server.enqueue(MockResponse.Builder().body("same-route").build())
        val result=call(HukoriHttpRequestSpec(url="http://origin.fixture:${server.port}/file",network=HukoriNetworkProfile(route=HukoriNetworkRoute.VPN,
            proxy=HukoriProxySpec(HukoriProxyMode.NONE))))
        assertTrue(result.success);assertEquals(listOf("origin.fixture"),names);assertTrue(sockets.get()>0)
    }
    @Test fun plaintextProxyCredentialsDoNotRequireReplayingASubmittedWrite() {
        routedFixture();server.enqueue(MockResponse.Builder().body("accepted").build())
        val result=call(HukoriHttpRequestSpec(url="http://origin.fixture/write",method="POST",body=HukoriHttpBody(HukoriHttpBodyKind.TEXT,text="once"),
            network=HukoriNetworkProfile(proxy=HukoriProxySpec(HukoriProxyMode.HTTP,"proxy.fixture",server.port,"user","password"))))
        assertTrue(result.success);assertEquals(1,server.requestCount)
        assertEquals(okhttp3.Credentials.basic("user","password"),server.takeRequest().headers["Proxy-Authorization"])
    }
    @Test fun safeReadMayUseOkHttp503ProtocolFollowupButNeverLoops() {
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After","0").body("retry").build())
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After","0").body("stop").build())
        val result=call();assertEquals(503,result.status);assertEquals(2,server.requestCount)
    }
    @Test fun trustedCertificateStillRequiresTheCorrectHostname() {
        val cert=HeldCertificate.Builder().addSubjectAlternativeName("not-localhost.fixture").build()
        val tls=HandshakeCertificates.Builder().heldCertificate(cert).build()
        // Exercise one local route. Other localhost addresses can fail to connect
        // and mask the certificate error with a later connection failure.
        val (names, _) = routedFixture()
        MockWebServer().use { secure ->
            secure.useHttps(tls.sslSocketFactory())
            secure.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val result = call(HukoriHttpRequestSpec(
                url = "https://localhost:${secure.port}/",
                network = HukoriNetworkProfile(tls = HukoriTlsSpec(caPem = cert.certificatePem())),
            ))
            assertEquals(listOf("localhost"), names)
            assertFalse(result.success)
            assertEquals("TLS", result.error?.code)
            assertEquals(0, secure.requestCount)
        }
    }

}
