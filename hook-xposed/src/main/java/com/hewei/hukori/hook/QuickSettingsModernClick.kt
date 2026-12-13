package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Preparation and Hook ownership for modern tiles. No framework call runs under [lock].
 * Installation occurs on the RPC worker; original callbacks only dispatch owned identities.
 */
internal class QuickSettingsModernClick(
    members: SystemBarMembers,
    private val calls: QuickSettingsForeignCalls,
    retain: () -> AutoCloseable,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
    private val dispatch: (() -> Unit) -> Unit,
) : AutoCloseable {
    private val contracts = QuickSettingsClickContracts(members)
    private val jobs = QuickSettingsClickJobs(members)
    private val lock = Any()
    private val handles = ArrayList<AutoCloseable>()
    private var installation: CompletableFuture<Unit>? = null
    private var ready = false
    private var retiring = false
    private var retireQueued = false
    private var closed = false
    private var admissions = 0
    private var failure: Throwable? = null
    private var owner: NotificationCallbackOwner? = null
    private val drained = CompletableFuture<Unit>()
    private val suspensions = QuickSettingsClickSuspensions(members, retain, changed = ::queueRetirement)
    private val requests = QuickSettingsClickRequests(contracts, calls, jobs, retain, { work ->
        dispatch { work(); queueRetirement() }
    }, sourceCallbacksIdle = { owner?.idle != false })
    private val guard = QuickSettingsClickStageGuard(contracts, suspensions, requests::find, requests.source)
    private val verified = contracts.verify() // Preparation-only DEX boundary, before any install.

    class Plan(val execute: () -> Unit)
    /** Called on main after the host has selected the exact tile and checked its ready/actions. */
    fun capture(tile: Any, user: Int, beforeEmission: () -> Unit = {}): Plan {
        val model = requireNotNull(contracts.tileModel.get(tile))
        val flow = requireNotNull(contracts.inputs.get(model))
        val dispatcher = requireNotNull(contracts.background.get(model))
        val scope = requireNotNull(contracts.tileScope.get(model))
        val scopeJob = requireNotNull(contracts.contextJob.invoke(contracts.scopeContext.invoke(scope), contracts.jobKey))
        fun validate() {
            if (contracts.tileModel.get(tile) !== model || contracts.inputs.get(model) !== flow ||
                contracts.currentUser.invoke(model) != user || contracts.tileScope.get(model) !== scope ||
                contracts.jobActive.invoke(scopeJob) != true) throw CapabilityUnavailable("磁贴点击模型或用户已变化")
        }
        validate()
        return Plan { execute(model, user, flow, dispatcher, beforeEmission, ::validate) }
    }
    private fun execute(model: Any, user: Int, flow: Any, dispatcher: Any, beforeEmission: () -> Unit, validate: () -> Unit) {
        synchronized(lock) { check(!closed) { "磁贴点击入口已关闭" }; admissions++ }
        var demand: QuickSettingsClickDemand? = null
        var transferred = false
        try {
            prepareHooks()
            validate()
            val state = requireNotNull(contracts.state.get(model))
            demand = QuickSettingsClickDemand(calls, dispatcher, state, requireNotNull(contracts.subscriptionCount.invoke(flow)))
            demand.await()
            beforeEmission()
            validate()
            if (!contracts.supportsClick(contracts.stateValue.invoke(state)))
                throw CapabilityUnavailable("磁贴当前不支持点击")
            val request = requests.submit(model, user, flow, dispatcher, validate)
            val owned = demand
            request.exited.whenComplete { _, _ -> owned.close() }
            transferred = true
            request.await()
        } finally {
            if (!transferred) demand?.close()
            synchronized(lock) { admissions-- }
            queueRetirement()
        }
    }
    private fun prepareHooks() {
        var create = false
        val future = synchronized(lock) {
            check(!closed && !retiring) { "磁贴点击观察正在退出" }
            failure?.let { throw it }
            if (ready) return
            installation ?: CompletableFuture<Unit>().also { installation = it; create = true }
        }
        if (!create) {
            try { future.get(5, TimeUnit.SECONDS) } catch (error: ExecutionException) { throw (error.cause ?: error) }
            return
        }
        val callbacks = NotificationCallbackOwner { requests.sourceCallbackExited(); queueRetirement() }
        synchronized(lock) { owner = callbacks }
        try {
            contracts.stages.forEach { stage ->
                val handle = install(verified.getValue(stage.kind), "hukori.tile.click.${stage.kind.name.lowercase(java.util.Locale.ROOT)}",
                    XposedInterface.Hooker { chain ->
                        if (!callbacks.enter()) chain.proceed()
                        else try { guard.intercept(stage, chain) } finally { callbacks.leave() }
                    })
                synchronized(lock) { handles += handle }
            }
            synchronized(lock) { check(!closed); ready = true }
            future.complete(Unit)
        } catch (error: Throwable) {
            synchronized(lock) { failure = error }
            future.completeExceptionally(error)
            throw error
        } finally { queueRetirement() }
    }
    private fun queueRetirement() {
        val post = synchronized(lock) {
            if (retireQueued || retiring || admissions != 0 || handles.isEmpty() || installation?.isDone == false) false
            else { retireQueued = true; true }
        }
        if (!post) { completeDrain(); return }
        try { dispatch {
            val selected = synchronized(lock) {
                retireQueued = false
                if (admissions != 0 || retiring || !requests.idle || !suspensions.idle || owner?.stopIfIdle() == false) emptyList()
                else { ready = false; retiring = true; handles.toList().asReversed() }
            }
            if (selected.isNotEmpty()) {
                selected.forEach { handle ->
                    try { handle.close(); synchronized(lock) { handles.remove(handle) } }
                    catch (error: Throwable) { synchronized(lock) {
                        if (failure == null) failure = error else if (failure !== error && failure!!.suppressed.size < 8) failure!!.addSuppressed(error)
                    } }
                }
                synchronized(lock) {
                    retiring = false
                    if (handles.isEmpty()) { owner = null; installation = null }
                }
            } else synchronized(lock) { retiring = false }
            completeDrain()
        } } catch (error: Throwable) {
            synchronized(lock) { retireQueued = false; failure = error }
        }
    }
    private fun completeDrain() {
        if (closed && idle) drained.complete(Unit)
    }
    val idle: Boolean get() = synchronized(lock) {
        admissions == 0 && handles.isEmpty() && !retiring && !retireQueued && installation?.isDone != false &&
            owner?.idle != false && requests.idle && suspensions.idle
    }
    override fun close() {
        synchronized(lock) { closed = true }
        requests.close(); suspensions.close(); queueRetirement(); completeDrain()
    }
    fun awaitClosed(timeoutMs: Long): Boolean = try { drained.get(timeoutMs, TimeUnit.MILLISECONDS); true }
    catch (_: TimeoutException) { false }
}
