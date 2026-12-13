package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.runtime.ControlBindingFailure
import com.hewei.hukori.runtime.HukoriMethodContracts
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface HukoriInteractivePort {
    val profile: HukoriWakefulnessProfile
    fun target(): Pair<Method, Any>
    fun snapshot(publish: (Int?, Boolean?) -> Unit)
    fun singleState(): Int
    fun interactive(wakefulness: Int): Boolean
    fun commitThread(): Boolean
    fun subscribeTopology(changed: () -> Unit): AutoCloseable
}

/** One active owner. The platform boundary is also exercised with controlled commit/cleanup races. */
internal class HukoriInteractiveSource(
    private val port: HukoriInteractivePort,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
    private val enqueue: (() -> Unit) -> Unit,
    event: (Boolean?) -> Unit,
) : AutoCloseable {
    private val state = HukoriInteractiveState(event)
    private val handles = SourceResources()
    private val callbacks = GenerationGate()
    private val drained = CompletableFuture<Unit>()
    private val refreshQueued = AtomicBoolean()
    fun snapshot() = state.snapshot()
    private fun leave() { callbacks.leave(); if (!callbacks.accepting && callbacks.active == 0L) drained.complete(Unit) }
    private fun refresh() {
        if (!callbacks.accepting) return
        val ticket = state.ticket()
        try { port.snapshot { group, interactive -> state.mapped(ticket, group, interactive) } }
        catch (_: Throwable) { state.invalidate() }
    }
    private fun requestRefresh() {
        if (!callbacks.accepting || !refreshQueued.compareAndSet(false, true)) return
        try { enqueue { refreshQueued.set(false); refresh() } }
        catch (_: Throwable) { refreshQueued.set(false); state.invalidate() }
    }
    // A failed observation may still have changed system state. Read once on the owner lane.
    private fun lost() { state.invalidate(); requestRefresh() }
    private fun committed(group: Int, wakefulness: Int) {
        check(port.commitThread()) { "wakefulness_commit_lock_missing" }
        state.committed(group, port.interactive(wakefulness))
        if (state.snapshot() == null) requestRefresh()
    }
    fun start(): HukoriInteractiveSource {
        try {
            val (target, receiver) = port.target()
            check(target.declaringClass.isInstance(receiver) && target.declaringClass.classLoader === receiver.javaClass.classLoader) { "wakefulness_receiver_loader_mismatch" }
            handles.handles += install(target, "hukori.screen.awake.${port.profile.name.lowercase()}", XposedInterface.Hooker { chain ->
                if (chain.thisObject !== receiver || !callbacks.enter()) chain.proceed()
                else try {
                    // PowerGroup has already committed before invoking its listener. Capture at
                    // entry so nested transitions and a later original exception retain that fact.
                    if (port.profile == HukoriWakefulnessProfile.GROUP) {
                        try { committed(chain.getArg(0) as Int, chain.getArg(1) as Int) } catch (_: Throwable) { lost() }
                    }
                    var result: Any? = null
                    var failure: Throwable? = null
                    try { result = chain.proceed(); result }
                    catch (error: Throwable) { failure = error; throw error }
                    finally {
                        if (callbacks.accepting && port.profile != HukoriWakefulnessProfile.GROUP) {
                            try {
                                when {
                                    failure != null -> lost()
                                    port.profile == HukoriWakefulnessProfile.MAPPER && result == true -> committed(chain.getArg(0) as Int, chain.getArg(1) as Int)
                                    port.profile == HukoriWakefulnessProfile.SINGLE -> committed(0, port.singleState())
                                }
                            } catch (_: Throwable) { lost() }
                        }
                    }
                } finally { leave() }
            })
            if (port.profile != HukoriWakefulnessProfile.SINGLE) handles.handles += port.subscribeTopology {
                if (callbacks.enter()) try { state.invalidate(); requestRefresh() } finally { leave() }
            }
            refresh()
            return this
        } catch (failure: Throwable) {
            if (failure is ControlBindingFailure) handles.handles += failure.retained
            val cause = if (failure is ControlBindingFailure) failure.cause ?: failure else failure
            try { close() } catch (cleanup: Throwable) { cause.addSuppressed(cleanup); throw ControlBindingFailure(this, cause) }
            throw cause
        }
    }
    override fun close() {
        callbacks.pause(); state.close()
        if (callbacks.active == 0L) drained.complete(Unit)
        // Called only from the awake lane. No PMS/display/manager lock is held while draining.
        SourceResources.closeAll(handles, AutoCloseable { drained.get(2, TimeUnit.SECONDS) })
    }
}

/** Framework objects are borrowed; reflection/DEX work happens only during owner preparation. */
internal class HukoriAndroidInteractivePort(mainPower: MainDisplayPower, private val methods: SystemSourceMethods) : HukoriInteractivePort {
    private val local = mainPower.local
    override val profile get() = local.profile
    override fun target(): Pair<Method, Any> {
        val query = HukoriWakefulnessContracts.queries(profile)
        val resolved = methods.services(query)
        val receiver = when (profile) {
            HukoriWakefulnessProfile.GROUP -> local.listener()
            HukoriWakefulnessProfile.MAPPER -> requireNotNull(local.mapper)
            HukoriWakefulnessProfile.SINGLE -> local.owner
        }
        return resolved.getValue(query.first()) to receiver
    }
    override fun snapshot(publish: (Int?, Boolean?) -> Unit) {
        val group = local.mainGroup()
        // Only final state/publication holds PMS.mLock. DMI is read before taking it.
        local.withState(group) { wakefulness -> publish(group, wakefulness?.let(local::isInteractive)) }
    }
    override fun singleState(): Int {
        check(commitThread())
        return requireNotNull(local.stateField).getInt(local.owner)
    }
    override fun interactive(wakefulness: Int) = local.isInteractive(wakefulness)
    override fun commitThread() = Thread.holdsLock(local.monitor)
    override fun subscribeTopology(changed: () -> Unit): AutoCloseable {
        val type = Class.forName("android.hardware.display.DisplayManagerInternal\$DisplayGroupListener", false, local.displayType.classLoader)
        check(type.isInterface) { "display_group_listener_not_interface" }
        val callbacks = setOf("onDisplayGroupAdded", "onDisplayGroupRemoved", "onDisplayGroupChanged").map { name ->
            requireNotNull(HukoriMethodContracts.optional(type, name, Void.TYPE, Integer.TYPE))
        }.toSet()
        val add = requireNotNull(HukoriMethodContracts.optional(local.displayType, "registerDisplayGroupListener", Void.TYPE, type))
        val remove = requireNotNull(HukoriMethodContracts.optional(local.displayType, "unregisterDisplayGroupListener", Void.TYPE, type))
        val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { receiver, method, args ->
            when {
                method.name == "hashCode" && method.parameterCount == 0 -> System.identityHashCode(receiver)
                method.name == "equals" && method.parameterCount == 1 -> receiver === args?.get(0)
                method.name == "toString" && method.parameterCount == 0 -> "HukoriDisplayGroupListener"
                method in callbacks -> { changed(); null }
                else -> null
            }
        }
        val release = AutoCloseable { HukoriMethodContracts.invoke(remove, local.displays, proxy) }
        try { HukoriMethodContracts.invoke(add, local.displays, proxy); return release }
        catch (failure: Throwable) {
            try { release.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup); throw ControlBindingFailure(release, failure) }
            throw failure
        }
    }
}
