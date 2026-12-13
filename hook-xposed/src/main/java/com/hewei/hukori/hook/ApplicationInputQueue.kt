package com.hewei.hukori.hook

import java.util.concurrent.*
import kotlin.coroutines.*

/** A request owns every queued or entered step until both its coroutine and reply have exited. */
internal interface ApplicationInputWork {
    fun check()
    suspend fun <T> onThread(post: (Runnable) -> Boolean, remove: (Runnable) -> Unit, work: () -> T): T
}

/** Bounded admission; suspended connection work never blocks the application's UI thread. */
internal class ApplicationInputQueue(private val post:(Runnable)->Boolean,private val remove:(Runnable)->Unit,
    private val coroutineContext: CoroutineContext = EmptyCoroutineContext) : AutoCloseable {
    private val requests=HashMap<String,Request>()
    private val retired=LinkedHashSet<String>()
    private val ready = java.util.ArrayDeque<Request>()
    private var active: Request? = null
    private val replies=InputReplyQueue()
    private val deadlines=ScheduledThreadPoolExecutor(1) { r -> Thread(r,"hukori-app-input-deadline").apply { isDaemon=true } }.apply {
        removeOnCancelPolicy=true;setKeepAliveTime(10,TimeUnit.SECONDS);allowCoreThreadTimeOut(true)
    }
    private var closed=false
    private var disposed=false
    private val drained=CompletableFuture<Unit>()
    private fun remember(id:String) { retired.add(id);while(retired.size>64)retired.remove(retired.first()) }
    fun submit(id:String,until:Long,work:(()->Unit)->String,reply:(Result<String>)->Unit) =
        submitSuspending(id, until, { work(it::check) }, reply)
    fun submitSuspending(id:String,until:Long,work:suspend (ApplicationInputWork)->String,reply:(Result<String>)->Unit) {
        require(id.length in 1..128)
        val request=Request(id,until,work,reply)
        val error=synchronized(requests) {
            // A duplicate of a running ID must not announce retirement of the original call.
            if(requests.containsKey(id))return
            when {
                closed -> IllegalStateException("应用输入已关闭")
                id in retired || requests.containsKey(id) -> IllegalStateException("输入请求已结束或重复")
                until<=System.nanoTime() -> TimeoutException("输入请求已过期")
                requests.size>=8 -> RejectedExecutionException("应用输入请求过多")
                else -> { requests[id]=request;null }
            }
        }
        // Accepted requests retain their admission slot until their reply actually exits. Reserve
        // those eight reply slots so a flood of rejected IDs cannot strand a completed editor call.
        if(error!=null) {
            val reject={ runCatching { reply(Result.failure(error)) };Unit }
            // A closed endpoint rejects from the incoming Binder thread. It must not restart an
            // old generation's worker merely because an already queued oneway call arrived late.
            if(synchronized(requests) { closed })reject()
            else try { replies.submit(reserved=8,block=reject) }
            catch(t:RejectedExecutionException) { if(synchronized(requests) { closed })reject() else throw t }
            return
        }
        request.start()
    }
    private inner class Request(val id:String,val until:Long,private var work:(suspend (ApplicationInputWork)->String)?,private var reply:((Result<String>)->Unit)?) : Runnable, ApplicationInputWork {
        var stage=0 // queued, running, finishing
        var cancelled:Throwable?=null
        var timer:ScheduledFuture<*>?=null
        var pending: ThreadCall<*>? = null
        fun start() {
            try {
                synchronized(requests) {
                    if(stage!=0)return
                    timer=deadlines.schedule({ cancel(id,TimeoutException("应用输入已过期")) },
                        (until-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS)
                    // Handler.post only enqueues. Holding this lock closes the cancel-before-post gap.
                    check(post(this)) { "应用主线程不可用" }
                }
            } catch(t:Throwable) { finish(Result.failure(t)) }
        }
        override fun check() {
            synchronized(requests) {
                cancelled?.let { throw it }
                check(!closed && stage==1 && System.nanoTime()<until) { "输入请求已结束" }
            }
        }
        override fun run() {
            synchronized(requests) {
                if(stage!=0)return
                if(active != null && active !== this) { ready.addLast(this); return }
                active=this;stage=1
            }
            try {
                check()
                requireNotNull(work).startCoroutine(this, object : Continuation<String> {
                    override val context = coroutineContext
                    override fun resumeWith(result: Result<String>) = finish(result)
                })
            } catch (error: Throwable) { finish(Result.failure(error)) }
        }
        override suspend fun <T> onThread(post: (Runnable) -> Boolean, remove: (Runnable) -> Unit,
                                         work: () -> T): T = suspendCoroutine { continuation ->
            ThreadCall(post, remove, work, continuation).start()
        }
        inner class ThreadCall<T>(private val postCall: (Runnable) -> Boolean,
            private val removeCall: (Runnable) -> Unit, private var call: (() -> T)?,
            private var continuation: Continuation<T>?) : Runnable {
            private var phase = 0 // queued, entered, finished
            fun start() {
                try {
                    synchronized(requests) {
                        check()
                        kotlin.check(pending == null) { "输入请求已有在途步骤" }
                        pending = this
                        // Ordinary Handler.post only enqueues; cancellation cannot overtake this post.
                        kotlin.check(postCall(this)) { "输入连接线程已退出；尚未提交" }
                    }
                } catch (error: Throwable) { complete(Result.failure(error)) }
            }
            override fun run() {
                synchronized(requests) { if (phase != 0) return; phase = 1 }
                complete(runCatching { check(); requireNotNull(call).invoke().also { check() } })
            }
            fun cancelQueued(error: Throwable) {
                synchronized(requests) { if (phase != 0) return; phase = -1 }
                runCatching { removeCall(this) }.exceptionOrNull()?.let { if (it !== error) error.addSuppressed(it) }
                complete(Result.failure(error))
            }
            private fun complete(result: Result<T>) {
                val resume = synchronized(requests) {
                    if (phase == 2) return
                    phase = 2
                    if (pending === this) pending = null
                    call = null
                    continuation.also { continuation = null }
                }
                // The intercepted continuation resumes on the UI dispatcher. Entered calls reach
                // here only after real return, including cancellation or endpoint shutdown.
                resume?.resumeWith(result)
            }
        }
        fun finish(value:Result<String>) {
            var rejected: Request? = null
            var schedulingFailure: Throwable? = null
            synchronized(requests) {
                if(stage==2)return
                stage=2;timer?.cancel(false);timer=null;work=null;remember(id);ready.remove(this)
                if(active === this) {
                    active=null
                    while(ready.isNotEmpty()) {
                        val next=ready.removeFirst()
                        if(next.stage!=0)continue
                        active=next
                        // Reserve ownership before posting so new requests cannot overtake it.
                        try { if(!post(next)) { rejected=next;schedulingFailure=IllegalStateException("应用主线程不可用") } }
                        catch(error:Throwable) { rejected=next;schedulingFailure=error }
                        break
                    }
                }
            }
            rejected?.finish(Result.failure(requireNotNull(schedulingFailure)))
            replies.submit {
                try { runCatching { reply?.invoke(value) } }
                finally {
                    synchronized(requests) { reply=null;requests.remove(id,this) }
                    disposeIfIdle()
                }
            }
        }
    }
    fun cancel(id:String,error:Throwable=CancellationException("应用输入已取消")) {
        val queued=synchronized(requests) {
            remember(id)
            requests[id]?.also { it.cancelled=error }?.takeIf { it.stage==0 }?.also {
                // Move out of QUEUED before removing the Runnable, even if the Looper already picked it.
                it.stage=-1
            }
        }
        val pending = synchronized(requests) { requests[id]?.pending }
        pending?.cancelQueued(error)
        if(queued!=null) {
            // Stage -1 makes a Runnable harmless even if removal fails or the Looper picked it up.
            val removal=runCatching { remove(queued) }.exceptionOrNull()
            if(removal!=null && removal!==error)error.addSuppressed(removal)
            queued.finish(Result.failure(error))
        }
    }
    fun isIdle()=synchronized(requests) { requests.isEmpty() } && replies.isIdle()
    /** Shutdown is now initiated; consumers must still await worker termination off these workers. */
    fun whenDrained(callback:()->Unit) { drained.thenRun(callback) }
    fun awaitClosed(timeoutMs:Long):Boolean {
        val until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        return replies.awaitClosed(timeoutMs) && deadlines.awaitTermination((until-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS)
    }
    private fun disposeIfIdle() {
        val dispose=synchronized(requests) {
            if(closed && requests.isEmpty() && !disposed) { disposed=true;retired.clear();true } else false
        }
        if(dispose) { deadlines.shutdown();replies.close();drained.complete(Unit) }
    }
    override fun close() {
        val ids=synchronized(requests) { closed=true;requests.keys.toList() }
        ids.forEach { cancel(it,CancellationException("应用输入已关闭")) }
        disposeIfIdle()
    }
}
