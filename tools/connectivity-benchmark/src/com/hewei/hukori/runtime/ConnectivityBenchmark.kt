package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.legacy.ConnectivityController as OldController
import com.hewei.hukori.runtime.legacy.ConnectivityAccess as OldAccess
import com.hewei.hukori.runtime.legacy.ConnectivityPort as OldPort
import com.hewei.hukori.runtime.legacy.ConnectivityScheduler as OldScheduler
import com.hewei.hukori.runtime.legacy.ConnectivitySnapshot as OldSnapshot
import com.hewei.hukori.runtime.legacy.RunToken as OldToken

/** Opt-in controller benchmark. Equal synchronous fixture, no real hardware/Binder latency. */
class ConnectivityBenchmark {
    private class Queue : ConnectivityScheduler, OldScheduler {
        val work = ArrayDeque<() -> Unit>(); val timers = LinkedHashSet<() -> Unit>(); var enqueues = 0
        override fun execute(block: () -> Unit) { enqueues++; work += block }
        override fun execute(lane: ConnectivityLane, block: () -> Unit): AutoCloseable { execute(block); return AutoCloseable { work.remove(block) } }
        override fun after(delayMillis: Long, block: () -> Unit): AutoCloseable { timers += block; return AutoCloseable { timers -= block } }
        fun drain() { while(work.isNotEmpty()) work.removeFirst()() }
    }
    private class Counts { var binds = 0; var reads = 0; var listens = 0; var writes = 0; var closes = 0 }
    private class NewRun(val plan: ConnectivityPlan) : AutoCloseable {
        val q = Queue(); val counts = Counts(); var state = false; var submittedNs = 0L
        var callback: ((ConnectivitySnapshot) -> Unit)? = null
        val sources = ConnectivitySources(ConnectivityBackend { _, _, _ -> counts.binds++; object : ConnectivityBinding {
            override val key = "fixture"
            override fun start(publish: (ConnectivitySnapshot) -> Unit) { counts.listens++; counts.reads++; callback = publish; publish(sample()) }
            override fun write(enabled: Boolean) { submittedNs = System.nanoTime(); counts.writes++; state = enabled; callback?.invoke(sample()) }
            override fun close() { counts.closes++; callback = null }
        } }, q)
        fun sample(): ConnectivitySnapshot = if(plan.provider == ConnectivityCapabilities.BLUETOOTH_CONNECTION)
            ConnectivitySnapshot.Peers(listOf(ConnectivitySnapshot.Peer("fixture", "00:11:22:33:44:55"))) else ConnectivitySnapshot.Switch(state)
        val c = ConnectivityController(sources, q, { 0 }); val p = c.prepare(plan); val predicate = ConnectivityPredicate(plan)
        init { q.drain() }
        fun run() { val v = c.execute(p, RunToken(), predicate = predicate); q.drain(); if(v is PendingAction) v.future.join() }
        override fun close() { p.close(); c.close(); q.drain() }
    }
    private class OldRun(val plan: ConnectivityPlan) : AutoCloseable {
        val q = Queue(); val counts = Counts(); var state = false; var submittedNs = 0L
        val c = OldController(OldPort { _, _, _ -> counts.binds++; object : OldAccess {
            override val key = "fixture"
            private var changed: (() -> Unit)? = null
            override fun read(): OldSnapshot { counts.reads++; return if(plan.provider == ConnectivityCapabilities.BLUETOOTH_CONNECTION)
                OldSnapshot.Peers(listOf(OldSnapshot.Peer("fixture", "00:11:22:33:44:55"))) else OldSnapshot.Switch(state) }
            override fun observe(changed: () -> Unit): AutoCloseable { counts.listens++; this.changed = changed; return AutoCloseable { this.changed = null } }
            override fun write(enabled: Boolean) { submittedNs = System.nanoTime(); counts.writes++; state = enabled; changed?.invoke() }
            override fun close() { counts.closes++ }
        } }, q, { 0 })
        init { c.prepare(plan) }
        fun run() { val v = c.execute(plan, OldToken()); q.drain(); v.future.join() }
        override fun close() { c.close(); q.drain() }
    }
    fun run(cpu: () -> Long, allocated: () -> Long, output: (String) -> Unit) {
        fun measure(name: String, round: Int, count: Counts, q: Queue, submit: () -> Long, work: () -> Unit) {
            val n = 4000; val times = LongArray(n); val submitted = LongArray(n)
            val calls = intArrayOf(count.binds, count.reads, count.listens, count.writes, count.closes, q.enqueues)
            val allocation = allocated(); val cpuStart = cpu()
            repeat(n) { i -> val start = System.nanoTime(); work(); times[i] = System.nanoTime() - start; submitted[i] = (submit() - start).coerceAtLeast(0) }
            val cpuNs = cpu() - cpuStart; val bytes = allocated() - allocation
            times.sort(); submitted.sort()
            val now = intArrayOf(count.binds, count.reads, count.listens, count.writes, count.closes, q.enqueues)
            val delta = now.indices.joinToString(",") { (now[it] - calls[it]).toString() }
            output("CONNECTIVITY_BENCHMARK {\"case\":\"$name\",\"round\":$round,\"n\":$n,\"p50_ns\":${times[n/2]},\"p95_ns\":${times[n*95/100]},\"p99_ns\":${times[n*99/100]},\"submit_p50_ns\":${submitted[n/2]},\"submit_p95_ns\":${submitted[n*95/100]},\"submit_p99_ns\":${submitted[n*99/100]},\"cpu_ns_per_op\":${cpuNs/n},\"bytes_per_op\":${bytes/n},\"bind_read_listen_write_close_enqueue\":[$delta]}")
        }
        val plans = linkedMapOf(
            "torch_condition" to ConnectivityPlan(ConnectivityCapabilities.match(ConnectivitySwitch.TORCH), ConnectivitySwitch.TORCH),
            "bluetooth_condition" to ConnectivityPlan(ConnectivityCapabilities.BLUETOOTH_CONNECTION),
            "torch_toggle_submit" to ConnectivityPlan(ConnectivityCapabilities.control(ConnectivitySwitch.TORCH), ConnectivitySwitch.TORCH, ConnectivityOperation.TOGGLE))
        plans.forEach { (name, plan) -> NewRun(plan).use { newer -> OldRun(plan).use { old ->
            repeat(6000) { newer.run(); old.run() }
            repeat(7) { round ->
                if(round % 2 == 0) { measure("old_$name", round, old.counts, old.q, { old.submittedNs }, old::run); measure("new_$name", round, newer.counts, newer.q, { newer.submittedNs }, newer::run) }
                else { measure("new_$name", round, newer.counts, newer.q, { newer.submittedNs }, newer::run); measure("old_$name", round, old.counts, old.q, { old.submittedNs }, old::run) }
            }
        } } }
        // Cold ownership and final cleanup include their real controller work and the same fixture.
        val plan = plans.getValue("torch_condition")
        for(round in 0..6) {
            fun cold(newer: Boolean) {
                val times = LongArray(200)
                repeat(times.size) { i -> val start = System.nanoTime(); if(newer) NewRun(plan).use { it.run() } else OldRun(plan).use { it.run() }; times[i] = System.nanoTime() - start }
                times.sort(); output("CONNECTIVITY_BENCHMARK {\"case\":\"${if(newer) "new" else "old"}_cold_and_cleanup\",\"round\":$round,\"n\":200,\"p50_ns\":${times[100]},\"p95_ns\":${times[190]},\"p99_ns\":${times[198]}}")
            }
            cold(round % 2 == 0); cold(round % 2 != 0)
        }
    }
}
