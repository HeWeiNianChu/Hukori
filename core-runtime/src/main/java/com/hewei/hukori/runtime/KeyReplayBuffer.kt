package com.hewei.hukori.runtime

import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture

/** Bounded FIFO with one-shot event deadlines and an explicit cancellation generation. */
class KeyReplayBuffer<E>(
    private val clock:()->Long,
    private val post:(Long,Runnable)->Unit,
    private val remove:(Runnable)->Unit,
    private val release:(E)->Unit,
    private val send:(KeyInputCapture.Frame<E>,Long,()->Boolean)->Unit,
    private val reset:()->Unit,
    private val streamHeld:()->Boolean,
    private val available:()->Unit,
    private val failure:(Throwable)->Unit,
    private val capacity:Int=1024,
    private val deviceOf:(E)->Int={0},
    private val resetDevice:(Int)->Unit={reset()},
) : AutoCloseable {
    private data class Item<E>(val frame:KeyInputCapture.Frame<E>,val due:Long,val offset:Long,val generation:Long,val device:Int,val deviceGeneration:Long)
    private val lock=Any()
    private val queue=ArrayDeque<Item<E>>()
    private var origin:Long?=null
    private var started=0L
    private var generation=0L
    private var scheduled=false
    private var running=false
    private var runningDevice:Int?=null
    private var held=false
    private var resetPending=false
    private var closed=false
    private var resetFailure:Throwable?=null
    private var idleWaiter:CompletableFuture<Unit>?=null
    private val deviceGenerations=HashMap<Int,Long>()
    private val resetDevices=LinkedHashSet<Int>()
    val terminated=CompletableFuture<Unit>()
    var rejected=0L;private set
    var peak=0;private set
    private val work=Runnable {drain()}
    fun offer(frames:List<KeyInputCapture.Frame<E>>):Boolean=synchronized(lock) {
        if(frames.isEmpty())return true
        if(closed || resetFailure!=null || queue.size+frames.size>capacity){rejected++;return false}
        val now=clock()
        if(origin==null){origin=frames.first().time;started=now}
        val offset=started-requireNotNull(origin)
        frames.forEach {frame->
            val due=maxOf(now,queue.peekLast()?.due ?: now,frame.time+offset)
            val device=deviceOf(frame.event)
            queue.addLast(Item(frame,due,offset,generation,device,deviceGenerations[device] ?: 0))
        }
        peak=maxOf(peak,queue.size)
        try { schedule() } catch(error:Throwable) {
            // Posting failure happens before ownership transfer. Remove only this offer and
            // leave its events with the caller; do not silently strand a scheduled flag.
            repeat(frames.size) { queue.removeLast() }
            scheduled=false
            if(queue.isEmpty() && !running && !held)origin=null
            rejected++;report(error);return false
        }
        true
    }
    fun pending()=synchronized(lock){queue.size+(if(running)1 else 0)}
    fun idle()=synchronized(lock){queue.isEmpty() && !running && !resetPending && resetDevices.isEmpty()}
    /** An explicit completion notification; waiting never polls the worker or event queue. */
    fun whenIdle():CompletableFuture<Unit> = synchronized(lock){
        if(idle())CompletableFuture<Unit>().also{waiter->resetFailure?.let(waiter::completeExceptionally) ?: waiter.complete(Unit)}
        else idleWaiter ?: CompletableFuture<Unit>().also{idleWaiter=it}
    }
    private fun schedule(){
        if(scheduled || running)return
        val due=if(resetPending || resetDevices.isNotEmpty())clock() else queue.peekFirst()?.due ?: return
        scheduled=true;post(due,work)
    }
    private fun drain(){
        var item:Item<E>?=null
        var resetting=false
        var resettingDevice:Int?=null
        synchronized(lock){
            scheduled=false
            if(running)return
            if(resetPending){resetPending=false;resetDevices.clear();resetting=true}
            else if(resetDevices.isNotEmpty()){resettingDevice=resetDevices.first();resetDevices.remove(resettingDevice);resetting=true}
            else {item=queue.pollFirst();if(item==null){complete();return}}
            running=true;runningDevice=item?.device
        }
        try {
            if(resetting)resettingDevice?.let(resetDevice) ?: reset()
            else requireNotNull(item).let { selected->send(selected.frame,selected.offset) {
                synchronized(lock){!closed && selected.generation==generation && selected.deviceGeneration==(deviceGenerations[selected.device] ?: 0)}
            } }
        } catch(error:Throwable){
            runCatching { failure(error) }
            // Unknown writes are never retried. Discard unsent input and balance only the
            // stream already submitted by this owner, once, on this same worker.
            synchronized(lock){
                invalidate()
                if(!resetting || resettingDevice!=null)resetPending=true
                if(resetting)resetFailure=error
            }
        } finally {
            item?.let{runCatching{release(it.frame.event)}.onFailure(::report)}
            val stillHeld=runCatching(streamHeld).getOrElse {report(it);true}
            synchronized(lock){
                running=false;runningDevice=null
                held=stillHeld
                deviceGenerations.keys.removeAll {device->device !in resetDevices && queue.none{it.device==device}}
                if(queue.isEmpty() && !held)origin=null
                try{schedule()}catch(error:Throwable){schedulingFailed(error)}
                complete()
            }
            if(!closed)runCatching(available).onFailure(::report)
        }
    }
    private fun invalidate(){
        generation++;runCatching{remove(work)}.onFailure(::report);scheduled=false
        while(queue.isNotEmpty())runCatching{release(queue.removeFirst().frame.event)}.onFailure(::report)
        deviceGenerations.clear();resetDevices.clear()
        origin=null
    }
    private fun report(error:Throwable){runCatching{failure(error)}}
    private fun schedulingFailed(error:Throwable){
        scheduled=false;resetFailure=error;report(error)
        // The worker is no longer available. Keep unsent events and held stream ownership
        // until explicit close; never run platform cancellation on the input callback thread.
        if(closed)terminated.completeExceptionally(error)
    }
    fun cancelDevice(device:Int)=synchronized(lock){if(!closed){
        // No work for this ID means there is no in-flight generation to fence. A bounded
        // cleanup command still balances a previously delivered DOWN for that device.
        if(resetDevices.size>=128){invalidate();resetPending=true;try{schedule()}catch(error:Throwable){schedulingFailed(error)};return@synchronized}
        deviceGenerations[device]=(deviceGenerations[device] ?: 0)+1
        val it=queue.iterator();while(it.hasNext()){val item=it.next();if(item.device==device){it.remove();runCatching{release(item.frame.event)}.onFailure(::report)}}
        resetDevices.add(device)
        if(scheduled){runCatching{remove(work)}.onFailure(::report);scheduled=false}
        try{schedule()}catch(error:Throwable){schedulingFailed(error)}
    }}
    fun cancel()=synchronized(lock){if(!closed){invalidate();resetPending=true;try{schedule()}catch(error:Throwable){schedulingFailed(error)}}}
    override fun close()=synchronized(lock){if(!closed){closed=true;invalidate();resetPending=true;try{schedule()}catch(error:Throwable){schedulingFailed(error)}};Unit}
    private fun complete(){if(!running && queue.isEmpty() && !resetPending && resetDevices.isEmpty()){
        idleWaiter?.let{waiter->resetFailure?.let(waiter::completeExceptionally) ?: waiter.complete(Unit)};idleWaiter=null
        if(closed)resetFailure?.let{terminated.completeExceptionally(it)} ?: terminated.complete(Unit)
    }}
}
