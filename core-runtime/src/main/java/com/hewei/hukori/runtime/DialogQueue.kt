package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.ArrayDeque
import java.util.UUID

/** Serial presentation with per-request ownership. All callbacks may arrive synchronously. */
class DialogQueue(private val presenter: (String,DialogSpec,(Result<DialogReply>)->Unit)->AutoCloseable, private val capacity: Int = 32) : AutoCloseable {
    private class Entry(val id: String,val spec: DialogSpec,val callback:(Result<DialogReply>)->Unit) {
        var handle: AutoCloseable?=null
        var done=false
        var cancelled=false
        var closeRequested=false
        var notified=false
    }
    private val queue=ArrayDeque<Entry>()
    private var active: Entry?=null
    // A synchronous callback/teardown may finish active before presenter transfers its handle.
    private var creating: Entry?=null
    private var closed=false
    private val releasing=LinkedHashMap<String,AutoCloseable>()
    private val failedCleanup=LinkedHashMap<String,Pair<AutoCloseable,Throwable>>()

    fun submit(spec: DialogSpec,callback:(Result<DialogReply>)->Unit):AutoCloseable {
        val e=Entry(UUID.randomUUID().toString(),spec,callback)
        synchronized(this) {
            check(!closed) { "对话框宿主已关闭" }
            require(size()<capacity) { "对话框队列已满" }
            queue.addLast(e)
        }
        advance()
        return AutoCloseable {
            val handle=synchronized(this) {
                if(e.done || e.cancelled) return@AutoCloseable
                e.cancelled=true
                e.closeRequested=true
                if(active !== e) { queue.remove(e);e.done=true }
                takeHandle(e)
            }
            dispose(e,handle)
        }
    }
    private fun advance() {
        while(true) {
            val e=synchronized(this) {
                if(closed || active!=null || creating!=null || queue.isEmpty())return
                queue.removeFirst().also { active=it;creating=it }
            }
            try {
                val handle=presenter(e.id,e.spec) { finish(e,it) }
                val release=synchronized(this) {
                    if(e.done || e.closeRequested) { releasing[e.id]=handle;true } else { e.handle=handle;false }
                }
                if(release) dispose(e,handle)
            } catch(t:Throwable) { finish(e,Result.failure(t)) }
            finally { synchronized(this) { if(creating===e)creating=null } }
            // Handles synchronous completion without recursively starting another presenter.
        }
    }
    private fun finish(e:Entry,outcome:Result<DialogReply>) {
        val notify:Boolean
        synchronized(this) {
            if(e.done)return
            e.done=true
            if(active===e)active=null
            // Completion acknowledges that the presenter has finished/dismissed its resource.
            // An assigned cancellation handle can be dropped without a redundant remote dismiss.
            e.handle=null
            notify=!e.cancelled && !e.notified
            e.notified=true
        }
        try { if(notify)e.callback(outcome) } finally { advance() }
    }
    /** Report a failed cleanup without acknowledging retirement or advancing the next window. */
    fun presentationFailed(id: String, error: Throwable) {
        val entry=synchronized(this) {
            active?.takeIf { it.id==id && !it.done && !it.cancelled && !it.notified }?.also { it.notified=true }
        } ?: return
        entry.callback(Result.failure(error))
    }
    // Called under the state lock, before removing the last visible owner.
    private fun takeHandle(e:Entry):AutoCloseable? = e.handle.also { handle ->
        e.handle=null
        if(handle!=null)releasing[e.id]=handle
    }
    private fun dispose(e:Entry,handle:AutoCloseable?) = dispose(e.id,handle)
    private fun dispose(id:String,handle:AutoCloseable?) {
        if(handle==null)return
        try { handle.close() }
        catch(t:Throwable) {
            // Retain both ownership and evidence. No periodic retry and no false idle report.
            synchronized(this) { failedCleanup[id]=handle to t }
        } finally { synchronized(this) { releasing.remove(id) } }
    }
    /** Explicit recovery only; successful handles are never retried. */
    fun retryCleanup() {
        val retry=synchronized(this) {
            failedCleanup.filterKeys { it !in releasing }.mapValues { it.value.first }.also { pending ->
                pending.forEach { (id,handle) -> failedCleanup.remove(id);releasing[id]=handle }
            }
        }
        retry.forEach { (id,handle) -> dispose(id,handle) }
    }
    fun cleanupFailures():Map<String,Throwable> = synchronized(this) { failedCleanup.mapValues { it.value.second } }
    fun size():Int=synchronized(this) {
        queue.size + (listOfNotNull(active?.id,creating?.id) + releasing.keys + failedCleanup.keys).distinct().size
    }
    fun failAll(error: Throwable) {
        val entries=synchronized(this) {
            (listOfNotNull(active)+queue).map { e ->
                // Reset/close can report failure immediately, but an active presenter still
                // owns its window until its completion callback acknowledges actual retirement.
                if(e!==active)e.done=true
                e.closeRequested=true
                Triple(e,takeHandle(e),!e.cancelled && !e.notified).also { e.notified=true }
            }.also { queue.clear() }
        }
        entries.forEach { (e,handle,notify) ->
            dispose(e,handle)
            if(notify)runCatching { e.callback(Result.failure(error)) }
        }
    }
    override fun close() {
        synchronized(this) { closed=true }
        failAll(CapabilityUnavailable("对话框宿主已关闭"))
    }
}

/** Monotonic deadline; updating idle time does not allocate or schedule a task for every touch. */
class DialogDeadline(private val mode: DialogTimeoutMode,private val duration: Long) {
    private var shown:Long?=null;private var last=0L
    fun show(now:Long) { if(shown==null) { shown=now;last=now } }
    fun activity(now:Long) { if(shown!=null && mode==DialogTimeoutMode.IDLE)last=maxOf(last,now) }
    fun remaining(now:Long):Long? {
        val start=shown ?: return null
        if(mode==DialogTimeoutMode.OFF || duration==0L)return null
        return (duration-(now-if(mode==DialogTimeoutMode.IDLE)last else start)).coerceAtLeast(0)
    }
}
