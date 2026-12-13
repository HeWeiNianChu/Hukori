package com.hewei.hukori.hook

import kotlinx.coroutines.CompletableDeferred
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A random generation once, then cheap monotonic IDs; IDs are routing keys, never credentials. */
internal class InputRequestIds {
    private val generation=UUID.randomUUID().toString()+":"
    private val next=AtomicLong()
    fun next():String {
        val value=next.incrementAndGet()
        check(value>0) { "输入请求序号已耗尽" }
        return generation+value.toString(36)
    }
}

/** Only one sending call per peer may occupy a worker; other peers get independent workers. */
internal class InputSendQueue(name:String, workers:Int) : AutoCloseable {
    private val lock=Any()
    private val lanes=HashMap<Any,ArrayDeque<Ticket>>()
    private val runningHere=ThreadLocal<Boolean>()
    private val executor=ThreadPoolExecutor(workers,workers,10,TimeUnit.SECONDS,ArrayBlockingQueue(64),
        { r -> Thread({ runningHere.set(true);try { r.run() } finally { runningHere.remove() } },name).apply { isDaemon=true } }).apply { allowCoreThreadTimeOut(true) }
    private var closed=false
    private var count=0
    inner class Ticket internal constructor(private val key:Any, private val block:()->Unit) : Runnable {
        private var state=0 // queued, entered, exited
        override fun run() {
            val enter=synchronized(lock) { if(state!=0)false else { state=1;true } }
            if(!enter)return
            try { block() } finally { synchronized(lock) { state=2;remove() } }
        }
        /** True proves block never entered. Running work is not interrupted or declared retired. */
        fun cancel():Boolean=synchronized(lock) {
            if(state!=0)return@synchronized false
            state=2;executor.remove(this);remove();true
        }
        private fun remove() {
            val queue=lanes[key] ?: return
            val head=queue.peekFirst()===this
            if(!queue.remove(this))return
            count--
            if(queue.isEmpty())lanes.remove(key)
            else if(head)executor.execute(queue.peekFirst())
            if(closed && count==0)executor.shutdown()
        }
    }
    fun submit(key:Any,reserved:Int=0,block:()->Unit):Ticket=synchronized(lock) {
        if(closed || count>=64-reserved)throw RejectedExecutionException("输入发送队列已满或关闭")
        val ticket=Ticket(key,block)
        val lane=lanes.getOrPut(key) { ArrayDeque() }
        lane.addLast(ticket);count++
        if(lane.size==1)try { executor.execute(ticket) } catch(t:Throwable) {
            lane.removeLast();lanes.remove(key);count--;throw t
        }
        ticket
    }
    fun isIdle()=synchronized(lock) { count==0 } && executor.activeCount==0 && executor.queue.isEmpty()
    fun awaitClosed(timeoutMs:Long):Boolean {
        if(runningHere.get()==true)return false
        runningHere.remove()
        return executor.awaitTermination(timeoutMs.coerceAtLeast(0),TimeUnit.MILLISECONDS)
    }
    override fun close() { synchronized(lock) { closed=true;if(count==0)executor.shutdown() } }
}

/** The Android adapter authenticates callbacks before entering this platform-independent lifecycle. */
internal interface InputPeerEndpoint {
    val alive:Boolean
    fun execute(id:String,payload:String,callback:InputPeerCallback)
    fun cancel(id:String)
    /** Drop the local callback routing entry after both the remote and sending calls exited. */
    fun release(id:String) {}
}
internal interface InputPeerCallback {
    fun live():Boolean
    fun complete(payload:String)
    fun retired()
    fun finished(payload:String) { complete(payload);retired() }
}
internal class InputEndpointUnavailable(message:String,cause:Throwable?=null):IllegalStateException(message,cause)

/** An action owns outstanding calls, including probes abandoned by timeout or cancellation. */
internal class InputRequestScope : AutoCloseable {
    private val requests=HashSet<InputPeerRequests.Request>()
    private var empty=CompletableDeferred(Unit)
    private var closed=false
    fun own(request:InputPeerRequests.Request)=synchronized(this) {
        check(!closed) { "输入会话已关闭" }
        if(requests.isEmpty())empty=CompletableDeferred()
        requests.add(request);Unit
    }
    fun release(request:InputPeerRequests.Request) {
        val signal=synchronized(this) { requests.remove(request);if(requests.isEmpty())empty else null }
        signal?.complete(Unit)
    }
    suspend fun awaitRetired() { synchronized(this) { empty }.await() }
    override fun close() {
        val active=synchronized(this) { closed=true;requests.toList() }
        active.forEach { if(!it.result.isCompleted)it.cancel(CancellationException("输入会话已结束")) }
    }
}

/** Logical completion and physical retirement have independent owners and deadlines. */
internal class InputPeerRequests : AutoCloseable {
    private val ids=InputRequestIds()
    private val requests=HashSet<Request>()
    private val retirements=HashMap<InputPeerEndpoint,MutableList<()->Unit>>()
    private val sends=InputSendQueue("hukori-input-send",4)
    private val controls=InputSendQueue("hukori-input-control",2)
    private val deadlines=ScheduledThreadPoolExecutor(1) { r -> Thread(r,"hukori-input-peer-deadline").apply { isDaemon=true } }.apply {
        removeOnCancelPolicy=true;setKeepAliveTime(10,TimeUnit.SECONDS);allowCoreThreadTimeOut(true)
    }
    private var closed=false
    private val disposed=AtomicBoolean()
    suspend fun execute(peer:InputPeerEndpoint,owner:InputRequestScope,payload:String,until:Long):String {
        require(payload.length<=256*1024)
        check(System.nanoTime()<until) { "输入请求已过期" }
        val request=Request(peer,owner,payload,until)
        synchronized(requests) {
            check(!closed && requests.size<32 && requests.count { it.peer===peer }<8) { "应用输入请求队列已满或关闭" }
            // Publish only after the action owns the request. Invalidation/close can then never
            // retire a request that has not yet been registered with its action.
            owner.own(request)
            requests.add(request)
        }
        request.start()
        return try { request.result.await() } catch(t:Throwable) { request.cancel(t);throw t }
    }
    inner class Request internal constructor(val peer:InputPeerEndpoint,private val owner:InputRequestScope,
        private var payload:String,private val until:Long) : InputPeerCallback {
        val id=ids.next()
        val result=CompletableDeferred<String>()
        private var sendExited=false
        private var remoteExited=false
        private var released=false
        private var cancelled=false
        private var cancelSent=false
        private var controlExited=true
        private var ticket:InputSendQueue.Ticket?=null
        private var timer:ScheduledFuture<*>?=null
        fun start() {
            try {
                val timeout=deadlines.schedule({ cancel(TimeoutException("应用输入请求超时，提交结果可能未知")) },
                    (until-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS)
                synchronized(this) { timer=timeout;if(released)timeout.cancel(false) }
                val queued=sends.submit(peer) {
                    try {
                        if(live())peer.execute(id,payload,this)
                        else synchronized(this) { remoteExited=true }
                    } catch(t:Throwable) {
                        result.completeExceptionally(t)
                        if(t is InputEndpointUnavailable || !peer.alive)synchronized(this) { remoteExited=true }
                        else sendCancel()
                    } finally {
                        synchronized(this) { payload="";sendExited=true }
                        if(synchronized(this) { cancelled })sendCancel()
                        advance()
                    }
                }
                val shouldCancel=synchronized(this) { ticket=queued;cancelled }
                if(shouldCancel && queued.cancel()) { synchronized(this) { sendExited=true;remoteExited=true };advance() }
            } catch(t:Throwable) {
                result.completeExceptionally(t)
                synchronized(this) { sendExited=true;remoteExited=true };advance()
            }
        }
        override fun live()=synchronized(this) { !cancelled && !released && !result.isCompleted && System.nanoTime()<until }
        override fun complete(payload:String) {
            if(payload.length>256*1024)result.completeExceptionally(IllegalArgumentException("输入回执超过预算"))
            else result.complete(payload)
            advance()
        }
        override fun retired() { synchronized(this) { remoteExited=true };advance() }
        override fun finished(payload:String) { synchronized(this) { remoteExited=true };complete(payload) }
        fun cancel(error:Throwable) {
            val queued=synchronized(this) { cancelled=true;ticket }
            result.completeExceptionally(error)
            if(queued?.cancel()==true) synchronized(this) { sendExited=true;remoteExited=true;payload="" }
            else sendCancel()
            advance()
        }
        private fun sendCancel() {
            val send=synchronized(this) { if(cancelSent || remoteExited || released)false else { cancelSent=true;controlExited=false;true } }
            if(send)try { controls.submit(peer) {
                try { runCatching { peer.cancel(id) };if(!peer.alive)retired() }
                finally { synchronized(this) { controlExited=true };advance() }
            } } catch(_:RejectedExecutionException) { synchronized(this) { controlExited=true };advance() }
        }
        fun disconnected() {
            synchronized(this) { remoteExited=true }
            cancel(CancellationException("应用输入端点已退出"))
        }
        private fun advance() {
            val done=synchronized(this) {
                if(released || !sendExited || !controlExited || !remoteExited || !result.isCompleted)false
                else { released=true;timer?.cancel(false);timer=null;ticket=null;payload="";true }
            }
            if(done) {
                peer.release(id)
                val listeners=synchronized(requests) {
                    requests.remove(this)
                    if(requests.none { it.peer===peer })retirements.remove(peer).orEmpty() else emptyList()
                }
                owner.release(this)
                listeners.forEach { runCatching(it) }
                disposeIfIdle()
            }
        }
    }
    /** Replacement cancels old work; only verified Binder death proves remote retirement. */
    fun invalidate(peer:InputPeerEndpoint,dead:Boolean) {
        val active=synchronized(requests) { requests.filter { it.peer===peer } }
        active.forEach { if(dead)it.disconnected() else it.cancel(CancellationException("应用输入端点已更换")) }
    }
    fun whenRetired(peer:InputPeerEndpoint,callback:()->Unit) {
        val now=synchronized(requests) {
            if(requests.none { it.peer===peer })true
            else { retirements.getOrPut(peer) { ArrayList() }.add(callback);false }
        }
        if(now)callback()
    }
    fun isIdle()=synchronized(requests) { requests.isEmpty() } && sends.isIdle() && controls.isIdle()
    fun awaitClosed(timeoutMs:Long):Boolean {
        val until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        fun remaining()=TimeUnit.NANOSECONDS.toMillis((until-System.nanoTime()).coerceAtLeast(0))
        return sends.awaitClosed(remaining()) && controls.awaitClosed(remaining()) && deadlines.awaitTermination(remaining(),TimeUnit.MILLISECONDS)
    }
    private fun disposeIfIdle() {
        if(synchronized(requests) { closed && requests.isEmpty() } && disposed.compareAndSet(false,true)) {
            sends.close();controls.close();deadlines.shutdown()
        }
    }
    override fun close() {
        val active=synchronized(requests) { closed=true;requests.toList() }
        active.forEach { it.cancel(CancellationException("输入通道已关闭")) }
        disposeIfIdle()
    }
}
