@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package com.hewei.hukori.validation

import android.app.Service
import android.content.Intent
import android.os.*
import com.hewei.hukori.hook.ApplicationInputQueue
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.Wire
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Two exclusively owned service processes; no platform input injection, windows or hooks. */
open class InputPeerFixture : Service() {
    private val main=Handler(Looper.getMainLooper())
    private val gate=CountDownLatch(1)
    private val count=AtomicInteger()
    private lateinit var queue:ApplicationInputQueue
    // Admission/retirement body from 837ca5d ApplicationInputConnection.execute. The editor work
    // below is shared by both protocols; the baseline must include its original bookkeeping too.
    private val legacyPending=AtomicInteger()
    private val legacyToken=Any()
    private val legacyRequests=ConcurrentHashMap<String,CompletableFuture<String>>()
    private val legacyRetired=LinkedHashSet<String>()
    private fun retireLegacy(id:String)=synchronized(legacyRetired) {
        legacyRetired.add(id);while(legacyRetired.size>64)legacyRetired.remove(legacyRetired.first());Unit
    }
    private fun caller() {
        check(packageName=="com.hewei.hukori.inputpipeline.editorcheck")
        check(Binder.getCallingUid()==Process.myUid())
    }
    override fun onCreate() {
        Thread.setDefaultUncaughtExceptionHandler { _,error ->
            runCatching { File(cacheDir,"input-fixture-uncaught.txt").writeText(android.util.Log.getStackTraceString(error)) }
            Runtime.getRuntime().halt(2)
        }
        super.onCreate()
        queue=ApplicationInputQueue({ main.post(it) },{ main.removeCallbacks(it) })
    }
    private fun submit(id:String,payload:String,reply:(Result<String>)->Unit) {
        val request=if(payload.startsWith("{"))Wire.json.parseToJsonElement(payload).jsonObject else null
        queue.submit(id,System.nanoTime()+TimeUnit.SECONDS.toNanos(3),{ live -> work(payload,request,live) },reply)
    }
    private fun work(payload:String,request:JsonObject?,live:()->Unit):String {
        val command=request?.get("command")?.jsonPrimitive?.content ?: payload
        if(command=="hold") { check(gate.await(2,TimeUnit.SECONDS));live() }
        return if(command=="probe") {
            if(request==null)"probe" else {
                val expected=if(this is InputPeerFixtureOne)"one" else "two"
                "{\"available\":${request["target"]?.jsonObject?.get("nodeId")?.jsonPrimitive?.content==expected}}"
            }
        } else { count.incrementAndGet();if(request==null)"edited" else "{\"accepted\":true}" }
    }
    private val input=object:IHukoriInputPeer.Stub() {
        override fun execute(id:String,payload:String,callback:IHukoriInputResult) {
            caller();submit(id,payload) { value ->
                callback.finished(id,value.getOrElse { "error:${it.javaClass.simpleName}" })
            }
        }
        override fun cancel(id:String) { caller();queue.cancel(id);gate.countDown() }
    }
    private val screen=object:IHukoriScreenPeer.Stub() {
        override fun configure(configuration:String) { caller() }
        override fun capture(query:String):String { caller();return when(query) {
            "pid" -> Process.myPid().toString()
            "idle" -> queue.isIdle().toString()
            "resources" -> "${Process.getElapsedCpuTime()},${Debug.getRuntimeStat("art.gc.bytes-allocated")},${Debug.getRuntimeStat("art.gc.gc-count")}"
            else -> count.get().toString()
        } }
        override fun read(handle:String,offset:Int)=byteArrayOf()
        override fun release(handle:String) { caller() }
        override fun input(request:String):String {
            caller();require(request.length<=256*1024)
            val parsed=if(request.startsWith("{"))Wire.json.parseToJsonElement(request).jsonObject else null
            val requestId=parsed?.get("requestId")?.jsonPrimitive?.content ?: java.util.UUID.randomUUID().toString()
            require(requestId.length<=128)
            if(parsed?.get("command")?.jsonPrimitive?.content=="cancel") {
                synchronized(legacyRetired) { retireLegacy(requestId);legacyRequests[requestId]?.cancel(false) }
                return "{\"accepted\":true}"
            }
            val until=minOf(parsed?.get("deadlineNanos")?.jsonPrimitive?.long ?: Long.MAX_VALUE,System.nanoTime()+TimeUnit.SECONDS.toNanos(3))
            check(until>System.nanoTime())
            check(legacyPending.incrementAndGet()<=8) { legacyPending.decrementAndGet();"too_many_requests" }
            val result=CompletableFuture<String>()
            synchronized(legacyRetired) {
                if(requestId in legacyRetired || legacyRequests.putIfAbsent(requestId,result)!=null) { legacyPending.decrementAndGet();error("duplicate") }
            }
            fun live() { check(!result.isDone && System.nanoTime()<until) }
            val task=Runnable {
                try { live();result.complete(work(request,parsed,::live)) }
                catch(t:Throwable) { result.completeExceptionally(t) }
                finally { legacyRequests.remove(requestId,result);retireLegacy(requestId);legacyPending.decrementAndGet() }
            }
            if(!main.postAtTime(task,legacyToken,SystemClock.uptimeMillis())) { legacyRequests.remove(requestId,result);retireLegacy(requestId);legacyPending.decrementAndGet();error("main_unavailable") }
            return try { result.get((until-System.nanoTime()).coerceAtLeast(1),TimeUnit.NANOSECONDS) }
            finally { result.cancel(false) }
        }
        override fun getInputPeer()=input
    }
    override fun onBind(intent:Intent):IBinder=screen
    override fun onDestroy() { gate.countDown();queue.close();super.onDestroy() }
}
class InputPeerFixtureOne:InputPeerFixture()
class InputPeerFixtureTwo:InputPeerFixture()
