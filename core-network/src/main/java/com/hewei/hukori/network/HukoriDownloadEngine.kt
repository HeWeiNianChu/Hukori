package com.hewei.hukori.network

import com.hewei.hukori.model.*
import kotlinx.serialization.Serializable
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.*
import java.util.concurrent.atomic.*

interface HukoriRandomAccessTarget : Closeable {
    fun size():Long
    fun truncate(length:Long)
    fun write(offset:Long,bytes:ByteArray,count:Int)
    fun read(offset:Long,bytes:ByteArray):Int
    fun force()
}
class HukoriChannelTarget(private val channel:FileChannel):HukoriRandomAccessTarget {
    override fun size()=channel.size()
    override fun truncate(length:Long) { channel.truncate(length) }
    override fun write(offset:Long,bytes:ByteArray,count:Int) { val b=ByteBuffer.wrap(bytes,0,count); var pos=offset; while(b.hasRemaining()) { val n=channel.write(b,pos); if(n<=0)throw IOException("Target made no progress"); pos+=n } }
    override fun read(offset:Long,bytes:ByteArray)=channel.read(ByteBuffer.wrap(bytes),offset)
    override fun force() { channel.force(true) }
    override fun close()=channel.close()
}
@Serializable data class HukoriDownloadProgress(val state:HukoriDownloadState,val bytes:Long,val checkpoint:HukoriDownloadCheckpoint,val sequence:Long=0)
@Serializable data class HukoriDownloadTransferResult(val bytes:Long,val sha256:String?,val checkpoint:HukoriDownloadCheckpoint)

/** Streams into a seekable owned staging descriptor. Publication belongs to the saving identity. */
class HukoriDownloadEngine(private val transport:HukoriHttpTransport,private val io:Executor,private val deadlines:ScheduledExecutorService) {
    fun transfer(spec:HukoriDownloadSpec,taskId:String,checkpoint:HukoriDownloadCheckpoint,target:HukoriRandomAccessTarget,
                 progress:(HukoriDownloadProgress)->Unit,complete:(Result<HukoriDownloadTransferResult>)->Unit):Closeable {
        val protectedTarget=object:HukoriRandomAccessTarget {
            fun <T> storage(block:()->T):T=try { block() } catch(e:Throwable) {
                if(e is HukoriNetworkException || e is CancellationException)throw e
                throw HukoriNetworkException(if(e is SecurityException)"DIRECTORY_PERMISSION" else "STORAGE_IO","暂存文件读写失败（${e.javaClass.simpleName.take(64)}）")
            }
            override fun size()=storage { target.size() }
            override fun truncate(length:Long)=storage { target.truncate(length) }
            override fun write(offset:Long,bytes:ByteArray,count:Int)=storage { target.write(offset,bytes,count) }
            override fun read(offset:Long,bytes:ByteArray)=storage { target.read(offset,bytes) }
            override fun force()=storage { target.force() }
            override fun close()=storage { target.close() }
        }
        val run=Transfer(spec,taskId,checkpoint,protectedTarget,progress,complete)
        try { io.execute { run.start() } } catch(t:Throwable) { runCatching { protectedTarget.close() }; complete(Result.failure(t)) }
        return run
    }
    private data class Probe(val url:String,val total:Long,val etag:String,val modified:String,val range:Boolean)
    private inner class Transfer(val spec:HukoriDownloadSpec,val id:String,val previous:HukoriDownloadCheckpoint,val target:HukoriRandomAccessTarget,
                                 val progress:(HukoriDownloadProgress)->Unit,val complete:(Result<HukoriDownloadTransferResult>)->Unit):Closeable {
        val stop=AtomicReference<Throwable?>(); val closed=AtomicBoolean(); val calls=ConcurrentHashMap.newKeySet<Slot>()
        val checkpointLock=Any(); val metadataLock=Any(); var finishing=false; var current=HukoriDownloadCheckpoint(); var positions=LongArray(0)
        var lastCheckpointBytes=0L; var lastCheckpointTime=0L
        private val progressSequence=AtomicLong()
        private fun emit(value:HukoriDownloadProgress) { progress(value.copy(sequence=progressSequence.incrementAndGet())) }
        val pendingCheckpoint=AtomicReference<HukoriDownloadCheckpoint?>(); val writingCheckpoint=AtomicBoolean()
        val checkpointTail=AtomicReference(CompletableFuture.completedFuture(Unit)); var deadline:ScheduledFuture<*>?=null
        val session="download:$id"; val requestDigest=downloadDigest(spec)
        inner class Slot { val handle=AtomicReference<Closeable?>(); val finished=AtomicBoolean(); fun cancel()=handle.get()?.close() }
        fun check() { stop.get()?.let { throw it } }
        fun exchange(request:HukoriHttpRequestSpec):CompletableFuture<HukoriHttpExchange> {
            val future=CompletableFuture<HukoriHttpExchange>(); val slot=Slot(); calls+=slot
            try {
                check()
                val handle=transport.open(request,session,0) { result ->
                    slot.finished.set(true)
                    result.fold({ e ->
                        if(stop.get()!=null) { e.close(); calls-=slot; future.completeExceptionally(requireNotNull(stop.get())) }
                        else future.complete(e)
                    },{ e -> calls-=slot; future.completeExceptionally(e) })
                }
                slot.handle.set(handle); if(stop.get()!=null)handle.close()
                // Keep this slot until its response is consumed, so pause also interrupts body reads.
                future.whenComplete { _,error -> if(error!=null)calls-=slot }
            } catch(t:Throwable) { calls-=slot; future.completeExceptionally(t) }
            return future
        }
        fun base(range:String?=null,validator:String=""):HukoriHttpRequestSpec {
            val filtered=spec.request.headers.filterNot { it.name.lowercase() in setOf("range","if-range","if-match","accept-encoding") }
            return spec.request.copy(cache=HukoriCacheMode.OFF,safeRetries=spec.request.safeRetries,headers=filtered+
                HukoriHttpField(name="Accept-Encoding",value="identity")+listOfNotNull(range?.let { HukoriHttpField(name="Range",value=it) },validator.takeIf { it.isNotEmpty() }?.let { HukoriHttpField(name="If-Match",value=it) }))
        }
        fun start() {
            try {
                HukoriNetworkActions.validate(spec); check()
                if(spec.transferTimeoutMs>0)deadline=deadlines.schedule({ cancel(HukoriNetworkException("TIMEOUT","下载超过整体截止时间")) },spec.transferTimeoutMs,TimeUnit.MILLISECONDS)
                exchange(base("bytes=0-0")).whenComplete { e,error ->
                    if(error!=null)finish(Result.failure(unwrap(error))) else try {
                        val probe=e.use { parseProbe(it) }; calls.removeIf { it.finished.get() }
                        check(); initialise(probe)
                        streamAll(false).whenComplete { _,failure ->
                            val cause=failure?.let(::unwrap)
                            if(cause is HukoriNetworkException && cause.code=="RANGE_UNSUPPORTED" && stop.get()==null) {
                                restartSingleStream()
                            } else afterStreams(failure)
                        }
                    } catch(t:Throwable) { e.close(); finish(Result.failure(t)) }
                }
            } catch(t:Throwable) { finish(Result.failure(t)) }
        }
        private fun restartSingleStream() {
            // Freeze metadata scheduling, then wait for the actual writer and all old readers.
            // Otherwise an old checkpoint can be acknowledged after the staging file was reset.
            val tail=synchronized(metadataLock) { finishing=true; pendingCheckpoint.set(null); checkpointTail.get() }
            tail.whenComplete { _,error ->
                if(error!=null) { afterStreams(error); return@whenComplete }
                try { io.execute {
                    try {
                        check(); target.truncate(0)
                        synchronized(checkpointLock) {
                            current=current.copy(segments=listOf(HukoriDownloadSegment(0,current.total-1)))
                            positions=longArrayOf(0); lastCheckpointBytes=0; lastCheckpointTime=System.nanoTime()
                        }
                        target.force()
                        emit(HukoriDownloadProgress(HukoriDownloadState.RUNNING,0,current))
                        synchronized(metadataLock) { finishing=false }
                        calls.removeIf { it.finished.get() }
                        streamAll(true).whenComplete { _,failure -> afterStreams(failure) }
                    } catch(t:Throwable) { afterStreams(t) }
                } } catch(t:Throwable) { afterStreams(t) }
            }
        }
        fun parseProbe(e:HukoriHttpExchange):Probe {
            val r=e.response
            if(r.code==416 && r.header("Content-Range")=="bytes */0")return Probe(r.request.url.toString(),0,strong(r.header("ETag")),r.header("Last-Modified").orEmpty(),true)
            if(r.code !in setOf(200,206))throw HukoriNetworkException("HTTP_STATUS","下载探测返回 HTTP ${r.code}")
            requireIdentityEncoding(r.header("Content-Encoding"))
            val range=r.header("Content-Range")?.let(::parseRange)
            val valid=r.code==206 && range!=null && range.first==0L && range.second==0L && range.third>0
            if(r.code==206 && !valid)throw HukoriNetworkException("CONTENT_RANGE","下载探测的 Content-Range 无效")
            if(valid) { val source=r.body.source(); val bytes=source.readByteArray(1); if(bytes.size!=1 || !source.exhausted())throw HukoriNetworkException("CONTENT_RANGE","下载探测长度不匹配") }
            return Probe(r.request.url.toString(),if(valid)range!!.third else r.body.contentLength(),strong(r.header("ETag")),r.header("Last-Modified").orEmpty(),valid)
        }
        fun initialise(p:Probe) {
            val reusable=spec.resume && p.range && p.etag.isNotEmpty() && previous.requestDigest==requestDigest && previous.finalUrl==p.url && previous.etag==p.etag && previous.total==p.total && validSegments(previous.segments,p.total) && previous.segments.all { it.completed<=it.end-it.start+1 && (it.completed==0L || target.size()>=it.start+it.completed) }
            val segments=if(reusable)previous.segments else {
                target.truncate(0)
                val count=if(p.range && p.etag.isNotEmpty() && p.total>=spec.segmentThresholdBytes)spec.connections else 1
                splitSegments(p.total,count)
            }
            synchronized(checkpointLock) { current=HukoriDownloadCheckpoint(requestDigest,p.url,p.etag,p.modified,p.total,segments); positions=segments.map{it.completed}.toLongArray() }
            target.force(); emit(HukoriDownloadProgress(HukoriDownloadState.RUNNING,positions.sum(),current))
        }
        fun streamAll(forceFull:Boolean):CompletableFuture<Void> {
            val segments=synchronized(checkpointLock) { current.segments.toList() }
            val firstFailure=AtomicReference<Throwable?>()
            val futures=segments.mapIndexed { index,segment ->
                if(segment.end>=0 && segment.completed==segment.end-segment.start+1)return@mapIndexed CompletableFuture.completedFuture(Unit)
                val useRange=!forceFull && current.etag.isNotEmpty() && current.total>0 && (segments.size>1 || segment.completed>0)
                val start=segment.start+segment.completed
                val future=CompletableFuture<Unit>()
                exchange(base(if(useRange)"bytes=$start-${segment.end}" else null,current.etag)).whenComplete { e,error ->
                    if(error!=null)future.completeExceptionally(unwrap(error)) else try {
                        e.use { stream ->
                            check(); val r=stream.response
                            requireIdentityEncoding(r.header("Content-Encoding"))
                            if(current.etag.isNotEmpty() && r.header("ETag")!=current.etag)throw HukoriNetworkException("RESOURCE_CHANGED","下载资源校验标识已改变，未拼接不同版本")
                            if(r.request.url.toString()!=current.finalUrl && useRange)throw HukoriNetworkException("RESOURCE_CHANGED","分段下载目标发生改变")
                            if(r.code==412)throw HukoriNetworkException("RESOURCE_CHANGED","服务器拒绝原资源版本")
                            if(useRange) {
                                if(r.code==200)throw HukoriNetworkException("RANGE_UNSUPPORTED","服务器未执行 Range，改用单流重新下载")
                                val range=r.header("Content-Range")?.let(::parseRange)
                                if(r.code!=206 || range!=Triple(start,segment.end,current.total))throw HukoriNetworkException("CONTENT_RANGE","分段状态码或 Content-Range 不匹配")
                            } else if(r.code!=200)throw HukoriNetworkException("HTTP_STATUS","单流下载返回 HTTP ${r.code}")
                            val expected=if(segment.end>=0)segment.end-start+1 else r.body.contentLength()
                            if(expected>=0 && r.body.contentLength()>=0 && r.body.contentLength()!=expected)throw HukoriNetworkException("CONTENT_LENGTH","下载长度与资源元数据不一致")
                            val buffer=ByteArray(65536); val source=r.body.source(); var written=0L
                            while(true) {
                                check(); val read=source.read(buffer); if(read<0)break
                                if(expected>=0 && written+read>expected)throw HukoriNetworkException("CONTENT_LENGTH","下载正文超出声明长度")
                                target.write(start+written,buffer,read); written+=read
                                synchronized(checkpointLock) { positions[index]=segment.completed+written }
                                checkpoint(false)
                            }
                            if(expected>=0 && written!=expected)throw HukoriNetworkException("INCOMPLETE","下载正文提前结束")
                            check()
                        }
                        future.complete(Unit)
                    } catch(t:Throwable) { future.completeExceptionally(t) }
                }
                future.whenComplete { _,error ->
                    if(error!=null) { firstFailure.compareAndSet(null,unwrap(error)); // Cancel other readers, but do not mark user-cancelled: allOf still waits for their actual exit.
                        calls.toList().forEach(Slot::cancel)
                    }
                }
                future
            }
            return CompletableFuture.allOf(*futures.toTypedArray()).handle { _,error ->
                if(error!=null)throw CompletionException(firstFailure.get() ?: unwrap(error)); null
            }
        }
        fun snapshot():HukoriDownloadCheckpoint=synchronized(checkpointLock) { current.copy(segments=current.segments.mapIndexed { i,s -> s.copy(completed=positions[i]) }) }
        fun checkpoint(force:Boolean) {
            if(synchronized(metadataLock){finishing})return
            val now=System.nanoTime()
            synchronized(checkpointLock) {
                val count=positions.sum()
                if(!force && count-lastCheckpointBytes<4L*1024*1024 && now-lastCheckpointTime<TimeUnit.SECONDS.toNanos(1))return
                // Byte callbacks need no segment copies until a durable checkpoint is due.
                val cp=current.copy(segments=current.segments.mapIndexed { i,s -> s.copy(completed=positions[i]) })
                lastCheckpointBytes=count; lastCheckpointTime=now
                // Keep publication ordered with the snapshot: an older writer must not
                // replace a newer pending checkpoint after releasing checkpointLock.
                synchronized(metadataLock) { if(finishing)return; pendingCheckpoint.set(cp) }
            }
            flushCheckpoint()
        }
        fun flushCheckpoint() {
            val barrier=synchronized(metadataLock) {
                if(finishing || !writingCheckpoint.compareAndSet(false,true))return
                CompletableFuture<Unit>().also { checkpointTail.set(it) }
            }
            try { io.execute {
                var failure:Throwable?=null
                try {
                    val cp=pendingCheckpoint.getAndSet(null)
                    if(cp!=null) { target.force(); emit(HukoriDownloadProgress(HukoriDownloadState.RUNNING,cp.segments.sumOf{it.completed},cp)) }
                } catch(t:Throwable) { failure=t; cancel(t) }
                finally {
                    synchronized(metadataLock) { writingCheckpoint.set(false) }
                    if(failure==null)barrier.complete(Unit)else barrier.completeExceptionally(failure)
                    if(pendingCheckpoint.get()!=null && !closed.get())flushCheckpoint()
                }
            } } catch(t:Throwable) { synchronized(metadataLock) { writingCheckpoint.set(false) }; barrier.completeExceptionally(t); cancel(t) }
        }
        fun afterStreams(error:Throwable?) {
            // No reader remains. Queue final flushing/hash after the last metadata writer.
            val tail=synchronized(metadataLock) { finishing=true; pendingCheckpoint.set(null); checkpointTail.get() }
            tail.whenComplete { _,checkpointError ->
                try { io.execute {
                    val failure=error?.let(::unwrap) ?: checkpointError?.let(::unwrap) ?: stop.get()
                    if(failure!=null) {
                        // Preserve only offsets acknowledged after fsync, even on cancellation.
                        runCatching { val cp=snapshot(); target.force(); emit(HukoriDownloadProgress(HukoriDownloadState.RUNNING,cp.segments.sumOf { it.completed },cp)) }
                        finish(Result.failure(failure)); return@execute
                    }
                    try {
                        check(); val cp=snapshot(); val size=cp.segments.sumOf{it.completed}
                        target.truncate(size); target.force()
                        emit(HukoriDownloadProgress(HukoriDownloadState.VERIFYING,size,cp))
                        val hash=if(spec.checksum || spec.expectedSha256.isNotBlank()) {
                            val digest=MessageDigest.getInstance("SHA-256"); val buffer=ByteArray(65536); var offset=0L
                            while(offset<size) { check(); val n=target.read(offset,buffer); if(n<=0 || n>size-offset)throw HukoriNetworkException("CHECKSUM_READ","无法完整读取已下载文件进行校验"); digest.update(buffer,0,n); offset+=n }
                            digest.digest().joinToString("") { "%02x".format(it) }
                        }else null
                        if(spec.expectedSha256.isNotBlank() && !spec.expectedSha256.equals(hash,true))throw HukoriNetworkException("CHECKSUM_MISMATCH","SHA-256 校验不匹配，文件未发布")
                        check(); finish(Result.success(HukoriDownloadTransferResult(size,hash,cp)))
                    } catch(t:Throwable) { finish(Result.failure(t)) }
                } } catch(t:Throwable) { finish(Result.failure(t)) }
            }
        }
        fun finish(result:Result<HukoriDownloadTransferResult>) {
            if(!closed.compareAndSet(false,true))return
            deadline?.cancel(false); calls.clear()
            var actual=result
            try { target.close() } catch(t:Throwable) { if(result.isSuccess)actual=Result.failure(t) }
            runCatching { complete(actual) }
        }
        fun cancel(error:Throwable) { if(stop.compareAndSet(null,error))calls.toList().forEach(Slot::cancel) }
        override fun close()=cancel(java.util.concurrent.CancellationException("下载已暂停或取消"))
    }
    companion object {
        internal fun splitSegments(total:Long,connections:Int):List<HukoriDownloadSegment> {
            require(total>=-1 && connections in 1..8)
            if(total==0L)return emptyList()
            if(total<0)return listOf(HukoriDownloadSegment(0,-1))
            val count=minOf(total,connections.toLong()).toInt()
            val quotient=total/count; val remainder=total%count
            // Equivalent to total * index / count, without overflowing a server-supplied Long.
            fun boundary(index:Int)=quotient*index+remainder*index/count
            return (0 until count).map { n -> HukoriDownloadSegment(boundary(n),boundary(n+1)-1) }
        }
        internal fun strong(etag:String?):String=etag?.takeIf { it.startsWith('"') && it.endsWith('"') && it.length<=1024 }.orEmpty()
        internal fun parseRange(text:String):Triple<Long,Long,Long>? {
            val match=Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(text) ?: return null
            val start=match.groupValues[1].toLongOrNull() ?: return null; val end=match.groupValues[2].toLongOrNull() ?: return null; val total=match.groupValues[3].toLongOrNull() ?: return null
            return if(start<=end && end<total)Triple(start,end,total)else null
        }
        internal fun validSegments(values:List<HukoriDownloadSegment>,total:Long):Boolean {
            if(total==0L)return values.isEmpty()
            if(total<0 || values.size !in 1..8)return false
            var end=-1L
            for(s in values) { if(s.start!=end+1 || s.end<s.start || s.end>=total || s.completed !in 0..(s.end-s.start+1))return false; end=s.end }
            return end==total-1
        }
        private fun requireIdentityEncoding(value:String?) { if(value!=null && !value.equals("identity",true))throw HukoriNetworkException("ENCODING","下载分段不接受压缩传输编码") }
        private fun unwrap(error:Throwable):Throwable=if(error is CompletionException || error is ExecutionException)error.cause ?: error else error
    }
}
