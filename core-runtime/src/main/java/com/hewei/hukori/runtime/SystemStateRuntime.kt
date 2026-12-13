package com.hewei.hukori.runtime

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

object SystemStateRuntime {
    /** The controller timer stays independent of blocked preparation/platform/cleanup lanes. */
    fun deadlineNanos(provider: String, inherited: Long, now: Long): Long =
        if(provider == com.hewei.hukori.model.SystemStateCapabilities.CONNECT ||
            provider == com.hewei.hukori.model.SystemStateCapabilities.DATA_SIM) {
            minOf(inherited, if(now > Long.MAX_VALUE - 30_000_000_000L) Long.MAX_VALUE else now + 30_000_000_000L)
        } else inherited

    data class Display(val rotation: Int, val width: Int, val height: Int)
    fun orientation(sample: Display, expected: String): Boolean {
        if(sample.rotation !in 0..3 || sample.width <= 0 || sample.height <= 0) throw CapabilityUnavailable("主屏方向无法确认")
        return when(expected) {
            "PORTRAIT", "LANDSCAPE" -> {
                if(sample.width == sample.height) throw CapabilityUnavailable("正方形显示区域无法确定横竖方向")
                (sample.width < sample.height) == (expected == "PORTRAIT")
            }
            else -> sample.rotation * 90 == expected.toInt()
        }
    }
    data class Focus(val uid: Int, val packageName: String, val gain: Int, val loss: Int)
    fun focus(top: Focus?, multi: List<Focus>, externalPolicy: Boolean, pkg: String, user: Int): Boolean {
        if(externalPolicy) throw CapabilityUnavailable("外部音频策略没有可确认的焦点授予快照")
        val snapshot = listOfNotNull(top) + multi
        if(snapshot.any { it.uid < 0 || it.packageName.isBlank() }) throw CapabilityUnavailable("音频焦点应用身份不完整")
        val owners = snapshot.filter { it.uid / 100000 == user && it.packageName == pkg }
        if(owners.any { it.gain !in 1..4 || it.loss !in -3..0 }) throw CapabilityUnavailable("音频焦点状态无法确认")
        return owners.any { it.loss == 0 }
    }
    data class Player(val uid: Int, val state: Int)
    fun playing(players: List<Player>, uid: Int, uniquePackage: Boolean): Boolean {
        if(players.any { it.uid < 0 }) throw CapabilityUnavailable("播放器身份已匿名化")
        val active = players.any { it.uid == uid && it.state == 2 }
        if(!active && players.any { it.uid == uid && it.state !in 0..4 }) throw CapabilityUnavailable("播放器状态尚未确认")
        if(active && !uniquePackage) throw CapabilityUnavailable("共享 UID 播放器无法唯一归属到指定应用")
        return active
    }
    fun <T> stopForeground(read: () -> T, validate: (T) -> Unit, check: () -> Unit, submit: (T) -> Unit): T {
        val before = read(); validate(before); check()
        if(read() != before) throw CapabilityUnavailable("前台应用已变化，未提交强行停止")
        check(); submit(before)
        return before
    }
    data class Process(val uid: Int, val packages: List<String>)
    fun running(processes: List<Process>, pkg: String, user: Int) = processes.any { it.uid / 100000 == user && pkg in it.packages }
    data class Sim(val id: Int, val slot: Int)
    fun selectSim(active: List<Sim>, current: Int, selection: String, slot: Int): Sim {
        if(active.size > 32 || active.any { it.id < 0 || it.slot < 0 } || active.map { it.id }.distinct().size != active.size)
            throw CapabilityUnavailable("可用 SIM 列表不完整")
        val ordered = active.sortedWith(compareBy<Sim> { it.slot }.thenBy { it.id })
        if(ordered.isEmpty()) throw CapabilityUnavailable("没有可用 SIM")
        val selected = if(selection == "NEXT") {
            val index = ordered.indexOfFirst { it.id == current }
            ordered[if(index < 0) 0 else (index + 1) % ordered.size]
        } else ordered.singleOrNull { it.slot == slot - 1 } ?: throw CapabilityUnavailable("指定槽位没有唯一可用 SIM")
        if(ordered.count { it.slot == selected.slot } != 1) throw CapabilityUnavailable("SIM 槽位存在多个活动订阅，无法唯一选择")
        return selected
    }
}

/** Per-operation listeners; the controller owns the independent deadline. Callbacks use its domain lane.
 * Cleanup failures retain handles in the binding so lifecycle close can retry them. */
class ControlObservation(private val dispatch: (() -> Unit) -> Unit, private val check: () -> Unit,
    private val retired: (ControlObservation) -> Unit, private val emergency: (() -> Unit) -> Unit = dispatch, initiallyReady: Boolean = true) : AutoCloseable {
    val future = CompletableFuture<Any?>()
    private val ended = AtomicBoolean()
    private var ready = initiallyReady
    private var terminalValue: Any? = null
    private var terminalError: Throwable? = null
    private var retiredOnce = false
    private val resources = ArrayList<AutoCloseable>() // Only the owning domain/cleanup lane touches it.
    val active get() = !ended.get()
    @Synchronized fun own(resource: AutoCloseable) { resources.add(resource); if(ended.get() && ready) close() }
    @Synchronized fun initialized() { ready = true; if(ended.get() && !future.isDone) settle() }
    fun event(work: () -> Unit) {
        if(ended.get()) return
        try { dispatch {
            if(!ended.get()) try { check(); work() } catch(t: Throwable) { fail(t) }
        } } catch(t: Throwable) {
            // Callback threads never run blocking unregister work or leak rejection into the host.
            try { emergency { fail(t) } } catch(cleanup: Throwable) {
                t.addSuppressed(cleanup); abandon(t)
                // Handles remain in the binding, whose quiescent=false blocks retirement until retried.
            }
        }
    }
    fun success(value: Any?) = finish(value, null)
    fun fail(error: Throwable) = finish(null, error)
    @Synchronized private fun abandon(error: Throwable) {
        if(ended.compareAndSet(false, true)) { terminalError = error; if(ready) future.completeExceptionally(error) }
    }
    @Synchronized private fun finish(value: Any?, error: Throwable?) {
        if(!ended.compareAndSet(false, true)) return
        terminalValue = value; terminalError = error
        if(ready) settle()
    }
    private fun settle() {
        var failure = terminalError
        try { close() } catch(t: Throwable) { if(failure == null) failure = t else failure.addSuppressed(t) }
        if(failure == null) future.complete(terminalValue) else future.completeExceptionally(failure)
        terminalValue = null; terminalError = null
    }
    @Synchronized override fun close() {
        var failure: Throwable? = null
        resources.toList().asReversed().forEach { resource ->
            try { resource.close(); resources.remove(resource) }
            catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
        }
        if(ready && resources.isEmpty() && !retiredOnce) { retiredOnce = true; retired(this) }
        failure?.let { throw it }
    }
    fun pending() = ControlPending(future) { event { fail(CancellationException("操作已取消；不回滚系统状态")) } }
}
