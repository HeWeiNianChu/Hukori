package com.hewei.hukori.runtime

import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Lazy, bounded, per-capability workers. Timers/cancellation never run on a Binder worker. */
class ConnectivityExecutors : ConnectivityScheduler, AutoCloseable {
    private val sequence = AtomicInteger()
    private fun factory(name: String) = ThreadFactory { work -> Thread(work, "hukori-connectivity-$name-${sequence.incrementAndGet()}").apply { isDaemon = true } }
    private val lanes = ConnectivityLane.entries.associateWith { lane ->
        ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(128), factory(lane.name.lowercase())).apply { allowCoreThreadTimeOut(true) }
    }
    private val deadlines = ScheduledThreadPoolExecutor(1, factory("deadline")).apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(10, TimeUnit.SECONDS); allowCoreThreadTimeOut(true)
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    override fun execute(lane: ConnectivityLane, block: () -> Unit): AutoCloseable {
        val executor = lanes.getValue(lane)
        val task = FutureTask<Unit> { block(); Unit }
        executor.execute(task)
        return AutoCloseable { if(task.cancel(false)) executor.remove(task) }
    }
    override fun after(delayMillis: Long, block: () -> Unit): AutoCloseable {
        val future = deadlines.schedule(block, delayMillis, TimeUnit.MILLISECONDS)
        return AutoCloseable { future.cancel(false) }
    }
    val activeCount get() = lanes.values.sumOf { it.activeCount }
    val queuedCount get() = lanes.values.sumOf { it.queue.size }
    val timerCount get() = deadlines.queue.size
    override fun close() { lanes.values.forEach { it.shutdown() }; deadlines.shutdown() }
}
