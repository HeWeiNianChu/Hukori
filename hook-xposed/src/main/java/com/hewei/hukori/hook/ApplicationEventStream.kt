package com.hewei.hukori.hook

import com.hewei.hukori.model.ApplicationTriggers as A
import com.hewei.hukori.model.Providers
import com.hewei.hukori.hook.ApplicationObservations as O
import com.hewei.hukori.runtime.OccurrenceQueue
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Production state/queue boundary. Callers capture immutable values under the source's real lock. */
internal class ApplicationEventStream(
    private val user: () -> Int, private val revision: () -> Long,
    private val emit: (String, Int, Map<String,JsonElement>, Boolean, Long, Long) -> Unit,
    private val problem: (String,String?) -> Unit,
    private val postForTest: (((() -> Unit)) -> Boolean)? = null,
    budgetLimit: Int = 4_194_304,
    private val acceptsUser: (Int, String) -> Boolean = { id, _ -> id == user() },
) : AutoCloseable {
    companion object {
        private val sequence=AtomicLong()
        fun dependencies(id: String): Set<String> = when(id) {
            A.ACTIVITY, A.VISIBILITY -> setOf(A.ACTIVITY)
            A.PROCESS, A.RUNNING -> setOf(A.PROCESS)
            A.PLAYBACK -> setOf(A.PROCESS,A.PLAYBACK)
            A.PACKAGE -> setOf(A.PACKAGE)
            else -> setOf(id)
        }
    }
    data class Stamp(val group: String,val generation: Long,val revision: Long,val nanos: Long,val user: Int)
    @Volatile var selected=emptySet<String>(); private set
    @Volatile private var closed=false
    private val generations=ConcurrentHashMap<String,Long>()
    private val failures=ConcurrentHashMap<String,String>()
    private val model=O()
    private val received=AtomicLong();private val stale=AtomicLong();private val overflow=AtomicLong();private val failed=AtomicLong()
    private val budget=SnapshotBudget(budgetLimit)
    private val admission=Any()
    private var queue: OccurrenceQueue<() -> Unit>? = null
    val needsReset get() = failures.isNotEmpty()
    fun failure(group: String): String? = dependencies(group).firstNotNullOfOrNull { failures[it] }
    fun healthy(group: String) = !closed && failure(group) == null
    fun configure(providers: Set<String>) { check(!closed);selected=providers.intersect(A.ids) }
    fun begin(group: String) = synchronized(admission) {
        check(!closed)
        // Start only during preparation. A late callback cannot create a worker after close.
        if(queue==null && postForTest==null)queue=OccurrenceQueue(256) { it() }
        generations[group]=sequence.incrementAndGet()
    }
    fun retire(group: String) {
        generations[group]=sequence.incrementAndGet()
        // The reset stays ordered with queued observations and a later source's seed. It
        // must run even if that later generation is installed before this worker drains.
        val cleanup: () -> Unit = { model.retire(group) }
        val accepted = synchronized(admission) { !closed && (postForTest?.invoke(cleanup) ?: (queue?.offer(cleanup)==true)) }
        if (!accepted && !closed) invalid(group, "应用来源退出队列已满，不能保留旧基线")
    }
    fun stamp(group: String) = Stamp(group,generations.getValue(group),revision(),System.nanoTime(),user())
    fun owns(stamp: Stamp) = healthy(stamp.group) && stamp.user==user() && stamp.generation==generations[stamp.group]
    fun invalid(group: String, message: String) {
        if(closed)return
        failures[group]=message
        selected.filter { group in dependencies(it) }.forEach {problem(it,message)}
    }
    fun captureFailed(group: String, message: String) { failed.incrementAndGet();invalid(group,message) }
    fun send(stamp: Stamp, cost: Int = 0, action: O.() -> List<O.Event>) {
        if(!healthy(stamp.group))return
        if(!budget.reserve(cost)) {overflow.incrementAndGet();invalid(stamp.group,"应用事件快照缓存已满，请重新加载规则建立基线");return}
        val work = {
            try {
                if(!owns(stamp)) stale.incrementAndGet()
                else try {
                    val events=model.action()
                    // Keep capture identity. The consumer rejects new ordinary rules while
                    // allowing pre-existing wait owners to consume this occurrence.
                    events.filter {it.provider in selected && healthy(it.provider) && acceptsUser(it.owner.userId, it.provider)}.forEach {event ->
                        emit(event.provider,event.owner.userId,event.values,event.truncated,stamp.nanos,stamp.revision)
                    }
                } catch(t: Throwable) {captureFailed(stamp.group,"应用事件状态更新失败：${t.javaClass.simpleName}，请重新加载规则")}
            } finally {budget.release(cost)}
            Unit
        }
        val accepted=synchronized(admission) { !closed && (postForTest?.invoke(work) ?: (queue?.offer(work)==true)) }
        if(accepted)received.incrementAndGet()
        else {budget.release(cost);overflow.incrementAndGet();invalid(stamp.group,"应用事件队列已满，请重新加载规则建立基线")}
    }
    fun diagnostics() = mapOf("应用采集已接收" to received.get(),"过期应用事件" to stale.get(),"应用采集队列溢出" to overflow.get(),"应用采集失败" to failed.get())
    override fun close() {
        val worker=synchronized(admission) { closed=true;selected=emptySet();queue?.also {it.close()} }
        check(worker?.awaitClosed(2000)!=false) { "应用事件线程尚未退出" }
        model.clear();generations.clear()
        synchronized(admission) {queue=null}
    }
}
