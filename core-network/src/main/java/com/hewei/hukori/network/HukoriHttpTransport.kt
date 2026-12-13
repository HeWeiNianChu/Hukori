package com.hewei.hukori.network

import com.hewei.hukori.model.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*

/** Completed callback timings, not packet-level TTFB. Connect includes overlapping
 * Happy-Eyeballs attempts and TLS, so phase totals must not be added to elapsedMs. */
class HukoriHttpTrace(private val now:()->Long=System::nanoTime) : EventListener() {
    val started=now()
    private data class Attempt(val call:Call,val address:InetSocketAddress,val proxy:Proxy)
    private val connects=java.util.concurrent.ConcurrentHashMap<Attempt,Long>()
    private val dnsStart=AtomicLong(); private val tlsStart=AtomicLong()
    private val dns=AtomicLong(); private val connect=AtomicLong(); private val tls=AtomicLong()
    private val first=AtomicLong(-1); private val sent=AtomicLong(); private val received=AtomicLong(); private val connected=AtomicBoolean(); private val reused=AtomicBoolean()
    override fun dnsStart(call:Call,domainName:String) { dnsStart.set(now()) }
    override fun dnsEnd(call:Call,domainName:String,inetAddressList:List<InetAddress>) { dns.addAndGet(now()-dnsStart.get()) }
    override fun connectStart(call:Call,inetSocketAddress:InetSocketAddress,proxy:Proxy) {
        connected.set(true);connects[Attempt(call,inetSocketAddress,proxy)]=now()
    }
    private fun finishConnect(call:Call,address:InetSocketAddress,proxy:Proxy) {
        connects.remove(Attempt(call,address,proxy))?.let { connect.addAndGet((now()-it).coerceAtLeast(0)) }
    }
    override fun connectEnd(call:Call,inetSocketAddress:InetSocketAddress,proxy:Proxy,protocol:Protocol?)=finishConnect(call,inetSocketAddress,proxy)
    override fun connectFailed(call:Call,inetSocketAddress:InetSocketAddress,proxy:Proxy,protocol:Protocol?,ioe:IOException)=finishConnect(call,inetSocketAddress,proxy)
    private fun finishCall(call:Call) {
        // Failed/cancelled attempts can finish after the winning connection. Keep no Call
        // references after its terminal callback, and never double-count a late end.
        val at=now()
        connects.entries.forEach { (attempt,start) ->
            if(attempt.call===call && connects.remove(attempt,start))connect.addAndGet((at-start).coerceAtLeast(0))
        }
    }
    override fun callEnd(call:Call)=finishCall(call)
    override fun callFailed(call:Call,ioe:IOException)=finishCall(call)
    override fun secureConnectStart(call:Call) { tlsStart.set(now()) }
    override fun secureConnectEnd(call:Call,handshake:Handshake?) { tls.addAndGet(now()-tlsStart.get()) }
    override fun connectionAcquired(call:Call,connection:Connection) { if(!connected.get())reused.set(true) }
    // responseHeadersStart precedes the blocking header read; it is not the first byte.
    override fun responseHeadersEnd(call:Call,response:Response) { first.compareAndSet(-1,now()-started) }
    override fun requestBodyEnd(call:Call,byteCount:Long) { sent.addAndGet(byteCount) }
    override fun responseBodyEnd(call:Call,byteCount:Long) { received.addAndGet(byteCount) }
    fun snapshot()=HukoriHttpTiming(TimeUnit.NANOSECONDS.toMillis(now()-started),TimeUnit.NANOSECONDS.toMillis(dns.get()),TimeUnit.NANOSECONDS.toMillis(connect.get()),TimeUnit.NANOSECONDS.toMillis(tls.get()),first.get().takeIf { it>=0 }?.let(TimeUnit.NANOSECONDS::toMillis),sent.get(),received.get(),reused.get())
}

class HukoriHttpExchange internal constructor(val response:Response,val redirects:List<HukoriHttpRedirect>,val trace:HukoriHttpTrace,private val release:()->Unit) : Closeable {
    private val closed=AtomicBoolean()
    override fun close() { if(closed.compareAndSet(false,true))try { response.close() } finally { release() } }
}

/** Each handle owns the real Call and its response. No synchronous execute or status polling. */
class HukoriHttpTransport(private val clients:HukoriHttpClients) : Closeable {
    private val admission=Semaphore(32)
    private val active=java.util.concurrent.ConcurrentHashMap.newKeySet<Handle>()
    private val closed=AtomicBoolean()
    private class GuardedBody(val delegate:RequestBody):RequestBody() {
        val replayable=!delegate.isOneShot() && !delegate.isDuplex()
        override fun contentType()=delegate.contentType()
        override fun contentLength()=delegate.contentLength()
        override fun isOneShot()=true // Disable OkHttp's implicit 503/421 replay of submitted writes.
        override fun writeTo(sink:BufferedSink)=delegate.writeTo(sink)
    }
    private fun body(spec:HukoriHttpRequestSpec):RequestBody? = when(spec.body.kind) {
        HukoriHttpBodyKind.NONE -> if(spec.method.uppercase() !in setOf("GET","HEAD","OPTIONS","TRACE"))ByteArray(0).toRequestBody(null)else null
        HukoriHttpBodyKind.TEXT -> spec.body.text.toRequestBody(spec.body.contentType.toMediaType())
        HukoriHttpBodyKind.JSON -> { HukoriNetworkActions.checkJson(spec.body.text); Wire.json.parseToJsonElement(spec.body.text); spec.body.text.toRequestBody("application/json; charset=utf-8".toMediaType()) }
        HukoriHttpBodyKind.FORM -> FormBody.Builder().apply { spec.body.fields.filter { it.enabled }.forEach { add(it.name,it.value) } }.build()
        HukoriHttpBodyKind.MULTIPART -> MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            spec.body.parts.filter { it.enabled }.forEach { part ->
                if(!part.file)addFormDataPart(part.name,part.value)
                else addFormDataPart(part.name,part.fileName.ifBlank { "upload.bin" },object:RequestBody() {
                    override fun contentType()=part.contentType.toMediaTypeOrNull()
                    override fun isOneShot()=true // A path/provider can change; never silently replay a streamed upload.
                    override fun writeTo(sink:BufferedSink) { clients.openInput(part.value).source().use { sink.writeAll(it) } }
                })
            }
        }.build()
    }
    private fun request(spec:HukoriHttpRequestSpec,trace:HukoriHttpTrace):Request {
        val parsed=spec.url.toHttpUrl(); require(parsed.username.isEmpty() && parsed.password.isEmpty()) { "URL 中不能包含账号密码，请使用认证配置" }
        val url=parsed.newBuilder().apply { spec.query.filter { it.enabled }.forEach { addQueryParameter(it.name,it.value) } }.build()
        if(!url.isHttps && !clients.cleartextAllowed(url.host))throw HukoriNetworkException("CLEARTEXT_POLICY","所选宿主不允许对此主机使用明文 HTTP")
        return Request.Builder().url(url).method(spec.method.uppercase(),body(spec)?.let(::GuardedBody)).tag(HukoriHttpTrace::class.java,trace).apply {
            spec.headers.filter { it.enabled }.forEach { addHeader(it.name,it.value) }
            when(spec.auth.kind) {
                HukoriHttpAuthKind.BASIC -> header("Authorization",Credentials.basic(spec.auth.username,spec.auth.password))
                HukoriHttpAuthKind.BEARER -> header("Authorization","Bearer ${spec.auth.token}")
                HukoriHttpAuthKind.NONE -> Unit
            }
            when(spec.cache) { HukoriCacheMode.OFF -> cacheControl(CacheControl.FORCE_NETWORK); HukoriCacheMode.ONLY_CACHE -> cacheControl(CacheControl.FORCE_CACHE); else -> Unit }
        }.build()
    }
    fun open(spec:HukoriHttpRequestSpec,session:String,timeoutMs:Long=spec.timeouts.overallMs,complete:(Result<HukoriHttpExchange>)->Unit):Closeable {
        if(closed.get() || !admission.tryAcquire()) {
            complete(Result.failure(HukoriNetworkException("BUSY","网络服务已关闭或并发请求达到上限"))); return Closeable {}
        }
        val handle=Handle(spec,session,timeoutMs,complete); active+=handle
        if(closed.get())handle.close(); handle.start()
        return handle
    }
    fun execute(spec:HukoriHttpRequestSpec,session:String,complete:(HukoriHttpOutcome)->Unit):Closeable = open(spec,session) { result ->
        result.fold({ exchange ->
            var outcome:HukoriHttpOutcome?=null
            try {
                exchange.use { e ->
                    val response=e.response
                    outcome=HukoriHttpOutcome(spec.id,status=response.code,headers=response.headers.toMultimap(),finalUrl=response.request.url.toString(),protocol=response.protocol.toString(),redirects=e.redirects)
                    val body=response.body
                    if(body.contentLength()>spec.maximumBodyBytes)throw HukoriNetworkException("BODY_TOO_LARGE","响应超过正文预算，请使用下载文件动作")
                    val data=Buffer(); val source=body.source()
                    while(true) {
                        val n=source.read(data,minOf(65536,spec.maximumBodyBytes+1-data.size))
                        if(n<0)break
                        if(data.size>spec.maximumBodyBytes)throw HukoriNetworkException("BODY_TOO_LARGE","响应超过正文预算，请使用下载文件动作")
                    }
                    val size=data.size
                    val text=data.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
                    var json: kotlinx.serialization.json.JsonElement=kotlinx.serialization.json.JsonNull
                    var jsonState=HukoriJsonState.NOT_REQUESTED
                    var error=if(response.code !in HukoriNetworkActions.acceptedCodes(spec.successCodes))HukoriNetworkError("HTTP_STATUS","HTTP 状态码 ${response.code}")else null
                    val extractions=LinkedHashMap<String,HukoriJsonExtraction>()
                    if(spec.outputs.any { it.field in setOf(HukoriHttpOutputField.JSON,HukoriHttpOutputField.JSON_POINTER) }) {
                        try { HukoriNetworkActions.checkJson(text); json=Wire.json.parseToJsonElement(text); jsonState=HukoriJsonState.VALUE }
                        catch(_:Exception) { jsonState=HukoriJsonState.INVALID; if(spec.outputs.any { it.required && it.field in setOf(HukoriHttpOutputField.JSON,HukoriHttpOutputField.JSON_POINTER) })error=HukoriNetworkError("JSON_PARSE","响应不是有效且符合深度预算的 JSON") }
                        spec.outputs.filter { it.field==HukoriHttpOutputField.JSON_POINTER }.forEach { binding ->
                            val extraction=if(jsonState==HukoriJsonState.INVALID)HukoriJsonExtraction(HukoriJsonState.INVALID,error="JSON 解析失败")else HukoriNetworkActions.extract(json,binding.pointer)
                            extractions[binding.id]=extraction
                            if(binding.required && extraction.state!=HukoriJsonState.VALUE)error=HukoriNetworkError("JSON_EXTRACTION","JSON 提取失败：${binding.name}")
                        }
                    }
                    outcome=outcome!!.copy(body=text,bodyBytes=size,json=json,jsonState=jsonState,extractions=extractions,success=error==null,error=error,state=if(error==null)HukoriHttpState.COMPLETED else HukoriHttpState.FAILED)
                }
            } catch(t:Throwable) { outcome=(outcome ?: HukoriHttpOutcome(spec.id)).copy(state=HukoriHttpState.FAILED,error=networkError(t)) }
            complete(requireNotNull(outcome).copy(timing=exchange.trace.snapshot()))
        },{ error -> complete(HukoriHttpOutcome(spec.id,state=if(error is java.util.concurrent.CancellationException)HukoriHttpState.CANCELLED else HukoriHttpState.FAILED,error=networkError(error))) })
    }
    private inner class Handle(val spec:HukoriHttpRequestSpec,val session:String,val timeoutMs:Long,val complete:(Result<HukoriHttpExchange>)->Unit):Closeable {
        val trace=HukoriHttpTrace(); val end=if(timeoutMs==0L)Long.MAX_VALUE else trace.started+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val current=AtomicReference<Call?>(); val delivered=AtomicBoolean(); val released=AtomicBoolean(); val cancelled=AtomicBoolean()
        val response=AtomicReference<HukoriHttpExchange?>(); val lease=AtomicReference<HukoriHttpClients.Lease?>()
        val redirects=ArrayList<HukoriHttpRedirect>(); var retries=0
        fun start() {
            try { if(cancelled.get())throw java.util.concurrent.CancellationException(); HukoriNetworkActions.validate(spec); val next=clients.acquire(spec,session,trace); lease.set(next)
                if(cancelled.get()) { next.close(); fail(java.util.concurrent.CancellationException()); return }
                send(request(spec,trace))
            } catch(t:Throwable) { fail(t) }
        }
        fun send(request:Request) {
            try {
                if(cancelled.get())throw java.util.concurrent.CancellationException()
                val remaining=end-System.nanoTime(); if(remaining<=0)throw HukoriNetworkException("TIMEOUT","HTTP 总截止时间已到")
                val call=requireNotNull(lease.get()).client.newCall(request)
                call.timeout().timeout(if(timeoutMs==0L)0 else remaining,TimeUnit.NANOSECONDS); current.set(call)
                if(cancelled.get())call.cancel()
                call.enqueue(object:Callback {
                    override fun onFailure(call:Call,e:IOException) {
                        if(!cancelled.get() && request.method in setOf("GET","HEAD","OPTIONS","TRACE") && request.body==null && retries++<spec.safeRetries && System.nanoTime()<end && e !is javax.net.ssl.SSLException && e !is java.net.ProtocolException && e !is HukoriNetworkException)send(request)
                        else fail(if(cancelled.get())java.util.concurrent.CancellationException()else e)
                    }
                    override fun onResponse(call:Call,response:Response) {
                        try {
                            if(cancelled.get())throw java.util.concurrent.CancellationException()
                            val location=response.header("Location")
                            if(spec.redirects.follow && response.code in setOf(301,302,303,307,308) && location!=null) {
                                if(redirects.size>=spec.redirects.maximum)throw HukoriNetworkException("REDIRECT_LIMIT","重定向次数超过配置上限")
                                val target=response.request.url.resolve(location) ?: throw HukoriNetworkException("REDIRECT_URL","重定向地址无效")
                                if(target.username.isNotEmpty() || target.password.isNotEmpty())throw HukoriNetworkException("REDIRECT_CREDENTIALS","不接受携带账号密码的重定向地址")
                                if(request.url.isHttps && !target.isHttps && !spec.redirects.allowHttpsDowngrade)throw HukoriNetworkException("HTTPS_DOWNGRADE","禁止从 HTTPS 重定向到 HTTP")
                                if(!target.isHttps && !clients.cleartextAllowed(target.host))throw HukoriNetworkException("CLEARTEXT_POLICY","所选宿主不允许重定向目标的明文 HTTP")
                                val method=when { response.code==303 && request.method!="HEAD" -> "GET"; response.code in setOf(301,302) && request.method=="POST" -> "GET"; else -> request.method }
                                val nextBody=if(method!=request.method)null else request.body
                                if(nextBody!=null && ((nextBody is GuardedBody && !nextBody.replayable) || (nextBody !is GuardedBody && (nextBody.isOneShot() || nextBody.isDuplex()))))throw HukoriNetworkException("BODY_NOT_REPLAYABLE","重定向需要重放不可安全重放的请求体")
                                val next=request.newBuilder().url(target).method(method,nextBody)
                                if(nextBody==null && request.body!=null) { next.removeHeader("Content-Length");next.removeHeader("Content-Type");next.removeHeader("Transfer-Encoding") }
                                if(request.url.scheme!=target.scheme || request.url.host!=target.host || request.url.port!=target.port) {
                                    (listOf("Authorization","Cookie","Proxy-Authorization","Host")+spec.headers.filter { it.sensitive }.map { it.name }).forEach(next::removeHeader)
                                }
                                redirects+=HukoriHttpRedirect(response.code,request.url.toString(),target.toString(),method)
                                response.close(); send(next.build()); return
                            }
                            val exchange=HukoriHttpExchange(response,redirects.toList(),trace,::release)
                            this@Handle.response.set(exchange)
                            if(cancelled.get()) { exchange.close(); fail(java.util.concurrent.CancellationException()) }
                            else if(delivered.compareAndSet(false,true)) { try { complete(Result.success(exchange)) } catch(t:Throwable) { exchange.close(); throw t } }
                            else exchange.close()
                        } catch(t:Throwable) { response.close(); fail(t) }
                    }
                })
            } catch(t:Throwable) { fail(t) }
        }
        fun fail(error:Throwable) { release(); if(delivered.compareAndSet(false,true))runCatching { complete(Result.failure(error)) } }
        fun release() { if(released.compareAndSet(false,true)) { lease.getAndSet(null)?.close(); active-=this; admission.release() } }
        override fun close() { if(cancelled.compareAndSet(false,true)) { current.get()?.cancel() } }
    }
    override fun close() { if(closed.compareAndSet(false,true))active.toList().forEach(Handle::close) }
}
