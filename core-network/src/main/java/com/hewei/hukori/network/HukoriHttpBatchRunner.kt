package com.hewei.hukori.network

import com.hewei.hukori.model.*
import kotlinx.serialization.json.encodeToJsonElement
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.*

interface HukoriHttpPort {
    fun request(spec:HukoriHttpRequestSpec,session:String,complete:(HukoriHttpOutcome)->Unit):Closeable
    fun endSession(session:String)
}
/** State is confined to the supplied bounded control lane; network/body I/O never runs on it. */
class HukoriHttpBatchRunner(private val port:HukoriHttpPort,private val control:Executor) {
    fun run(spec:HukoriHttpBatchSpec,resolve:(HukoriHttpRequestSpec,Map<String,Any?>)->HukoriHttpRequestSpec,complete:(Result<HukoriNetworkActionResult>)->Unit):Closeable {
        HukoriNetworkActions.validate(spec,true)
        val run=Run(spec,resolve,complete)
        try { control.execute { run.start() } } catch(t:Throwable) { complete(Result.failure(t)) }
        return run
    }
    private inner class Run(val spec:HukoriHttpBatchSpec,val resolve:(HukoriHttpRequestSpec,Map<String,Any?>)->HukoriHttpRequestSpec,val complete:(Result<HukoriNetworkActionResult>)->Unit):Closeable {
        val session=UUID.randomUUID().toString(); val cancelled=AtomicBoolean(); val terminal=AtomicBoolean()
        val slots=java.util.concurrent.ConcurrentHashMap<Int,Slot>()
        val results=spec.requests.map { HukoriHttpOutcome(it.id,state=if(it.enabled)HukoriHttpState.NOT_STARTED else HukoriHttpState.DISABLED) }.toMutableList()
        val outputs=LinkedHashMap<String,Any?>(); var next=0; var stop=false; var bytes=0L
        var prepared:List<HukoriHttpRequestSpec>?=null
        inner class Slot { val done=AtomicBoolean(); val handle=AtomicReference<Closeable?>(); fun cancel() { handle.get()?.close() } }
        fun start() {
            try { if(spec.mode==HukoriHttpBatchMode.PARALLEL)prepared=spec.requests.map { if(it.enabled)resolve(it,emptyMap())else it }; pump() }
            catch(t:Throwable) { terminal.set(true); port.endSession(session); complete(Result.failure(t)) }
        }
        fun pump() {
            if(cancelled.get())stop=true
            val limit=if(spec.mode==HukoriHttpBatchMode.SEQUENTIAL)1 else spec.concurrency
            while(!stop && slots.size<limit && next<spec.requests.size) {
                val index=next++; val original=spec.requests[index]; if(!original.enabled)continue
                val slot=Slot(); slots[index]=slot
                try {
                    val request=prepared?.get(index) ?: resolve(original,outputs.toMap())
                    val handle=port.request(request,session) { outcome ->
                        if(slot.done.compareAndSet(false,true)) {
                            try { control.execute { receive(index,outcome) } }
                            catch(t:Throwable) { close(); if(terminal.compareAndSet(false,true))complete(Result.failure(t)) }
                        }
                    }
                    slot.handle.set(handle); if(cancelled.get() || stop)handle.close()
                } catch(t:Throwable) {
                    if(slot.done.compareAndSet(false,true)) { receive(index,HukoriHttpOutcome(original.id,state=HukoriHttpState.FAILED,error=networkError(t))); return }
                }
            }
            if(slots.isEmpty() && (stop || next>=spec.requests.size))finish()
        }
        fun receive(index:Int,result:HukoriHttpOutcome) {
            if(terminal.get())return
            slots.remove(index)
            bytes+=result.bodyBytes
            val value=if(bytes>HukoriNetworkActions.MAX_BATCH_BYTES)result.copy(state=HukoriHttpState.FAILED,success=false,body=null,json=kotlinx.serialization.json.JsonNull,extractions=emptyMap(),error=HukoriNetworkError("BATCH_TOO_LARGE","本批响应总量超过预算"))else result
            results[index]=value
            if(spec.mode==HukoriHttpBatchMode.SEQUENTIAL)outputs.putAll(HukoriNetworkActions.outputs(spec.requests[index],value))
            if(bytes>HukoriNetworkActions.MAX_BATCH_BYTES || (!value.success && spec.failureMode==HukoriHttpFailureMode.STOP)) { stop=true; slots.values.toList().forEach(Slot::cancel) }
            pump()
        }
        fun finish() {
            if(!terminal.compareAndSet(false,true))return
            port.endSession(session)
            if(cancelled.get()) { complete(Result.failure(java.util.concurrent.CancellationException())); return }
            // Configured order, not arrival order. Unstarted requests clear their declared outputs.
            val values=LinkedHashMap<String,Any?>()
            spec.requests.forEachIndexed { index,r -> if(r.enabled)values.putAll(HukoriNetworkActions.outputs(r,results[index])) }
            complete(Result.success(HukoriNetworkActionResult(values,results.map { HukoriNetworkActions.native(Wire.json.encodeToJsonElement(it)) },"httpResults")))
        }
        override fun close() { if(cancelled.compareAndSet(false,true)) { slots.values.toList().forEach(Slot::cancel); try { control.execute { pump() } } catch(_:java.util.concurrent.RejectedExecutionException) { if(terminal.compareAndSet(false,true)) { port.endSession(session); complete(Result.failure(java.util.concurrent.CancellationException())) } } } }
    }
}
