package com.hewei.hukori.hook

import android.content.Context
import android.os.*
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Private SystemUI endpoint. Preparation is off main; all view reads/writes are on main. */
internal class SystemBarUiHost(private val context: Context, loader: ClassLoader,
    private val gate: GenerationGate,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
) : IHukoriSystemBarHost.Stub(), AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val tasks = SystemBarTasks({ main.post(it) }, { main.removeCallbacks(it) })
    private val reports = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(64),
        { r -> Thread(r, "HukoriBarObservation").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val binding = lazy { SystemBarUiBindings(loader) }
    private val hooks = ArrayList<AutoCloseable>()
    private var hooksReady = false
    @Volatile private var hookCleanupFailure: Throwable? = null
    private val prepareLock = Any()
    @Volatile private var closed = false
    private var session = 0L
    private val slots = LinkedHashMap<Int, Slot>() // only main
    private val roots = IdentityHashMap<View, ViewTreeObserver.OnGlobalLayoutListener>()
    private val viewOwners = IdentityHashMap<View, Slot>()
    private val treeOwners = IdentityHashMap<View, Slot>()
    private var frameworkWriteDepth = 0
    private val eventsPending = AtomicReference<Any?>()
    private class Slot(val user: Int, val display: Int, val session: Long, val views: SystemBarUiViews,
        var controller: Any?, val observer: IHukoriSystemBarObserver, val death: IBinder.DeathRecipient) {
        var control: SystemBarUiControl? = null
        var sample: SystemBarUiState? = null
        var sequence = 0L
        var failure: String? = null
        val reportPending = AtomicBoolean()
        @Volatile var outbound: SystemBarUiState? = null
        @Volatile var releasing = false
        var deathLinked = true
    }
    private fun caller() { check(Binder.getCallingUid() == Process.SYSTEM_UID) { "系统栏通道仅供系统后端" }; check(!closed) }
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() === main.looper) return block()
        val task = tasks.submit(block)
        return try { task.future.get(5, TimeUnit.SECONDS) }
        catch (failure: ExecutionException) { throw (failure.cause ?: failure) }
        finally { task.cancelQueued() }
    }
    private fun ensurePrepared() = synchronized(prepareLock) {
        check(!closed)
        if (hooksReady) return@synchronized
        check(hooks.isEmpty()) { "系统栏旧 Hook 尚未退出" }
        val b = binding.value
        try {
            b.hooks.forEach { (id, method) ->
                hooks += install(method, "hukori.systemBars.ui.$id", XposedInterface.Hooker { chain -> intercept(id, chain) })
            }
            hooksReady = true
        } catch (failure: Throwable) {
            hooks.toList().asReversed().forEach { h -> try { h.close(); hooks.remove(h) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) } }
            throw failure
        }
    }
    override fun prepare(userId: Int, displayId: Int, observer: IHukoriSystemBarObserver): String = gate.withLease {
        caller(); require(userId >= 0 && displayId >= 0)
        synchronized(prepareLock) {
        ensurePrepared()
        val identity = Binder.clearCallingIdentity()
        try { onMain {
            check(!closed); check(slots.size < 16 || slots.containsKey(displayId)) { "系统栏显示屏数量达到上限" }
            slots[displayId]?.let { old ->
                if (!old.releasing && old.user == userId && old.observer.asBinder() == observer.asBinder()) return@onMain encode(sample(old))
                releaseSlot(old)
            }
            val selectedSession = ++session
            val death = IBinder.DeathRecipient { event {
                slots[displayId]?.takeIf { it.session == selectedSession }?.let(::releaseSlot)
            } }
            observer.asBinder().linkToDeath(death, 0)
            val slot = Slot(userId, displayId, selectedSession, SystemBarUiViews(binding.value, displayId), null, observer, death)
            slots[displayId] = slot
            try {
                check(observer.asBinder().isBinderAlive) { "系统栏后端已退出" }
                discover(); encode(sample(slot))
            } catch (failure: Throwable) {
                try { releaseSlot(slot) } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        } } catch (failure: Throwable) {
            // Failure before Slot publication (for example linkToDeath) must also retire the
            // hooks installed for this preparation. onMain serializes any timed-out work first.
            try { releaseUnusedHooks() } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        } finally { Binder.restoreCallingIdentity(identity) }
        }
    }
    override fun read(userId: Int, displayId: Int): String = gate.withLease {
        caller()
        val b = binding.value // prepare signatures outside the main thread; no hooks for a read
        onMain {
            val slot = slots[displayId]?.takeIf { it.user == userId }
            check(slot?.releasing != true) { "系统栏宿主仍在释放" }
            if (slot != null) return@onMain encode(sample(slot))
            val controllers = b.controllers().filter { b.root(it)?.display?.displayId == displayId }
            check(controllers.size <= 1) { "SystemUI 同屏状态来源不唯一" }
            val controller = controllers.singleOrNull()
            val scene = controller?.let(b::scenes)
            val views = SystemBarUiViews(b, displayId)
            try {
                views.updateRoots(b.roots(), controller?.let(b::root))
                views.configure(null, SystemBarScenes(false, scene?.first == true, scene?.second == true))
                val value = views.observe()
                encode(SystemBarUiState(userId, displayId, 0, 0, scene?.first == true, scene?.second == true,
                    value.first, value.second, false, value.third ?: if (scene == null) "SystemUI 状态来源尚不可读" else null))
            } finally { views.close() }
        }
    }
    override fun configure(control: String): String = gate.withLease {
        caller(); require(control.length <= 8192); DictionaryValues.checkJsonDepth(control, 8)
        val value = Wire.json.decodeFromString<SystemBarUiControl>(control)
        require(value.user >= 0 && value.display >= 0 && value.revision > 0)
        val identity = Binder.clearCallingIdentity()
        try { onMain {
            val slot = requireNotNull(slots[value.display]?.takeIf { !it.releasing && it.user == value.user && it.session == value.session }) { "系统栏宿主代次已失效" }
            check(value.revision >= (slot.control?.revision ?: 0)) { "系统栏请求已被替换" }
            slot.control = value; slot.failure = null
            apply(slot)
            sample(slot).also(::publish).let(::encode)
        } } finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun release(userId: Int, displayId: Int, session: Long) = gate.withLease {
        caller()
        onMain { slots[displayId]?.takeIf { it.user == userId && it.session == session }?.let(::releaseSlot); Unit }
        releaseUnusedHooks()
    }
    override fun abandon(userId: Int, displayId: Int, observer: IHukoriSystemBarObserver) = gate.withLease {
        caller()
        onMain { slots[displayId]?.takeIf { it.user == userId && it.observer.asBinder() == observer.asBinder() }
            ?.let(::releaseSlot); Unit }
        releaseUnusedHooks()
    }
    private fun discover() {
        val b = binding.value
        val currentRoots = b.roots().filter(View::isAttachedToWindow)
        val controllers = b.controllers()
        slots.values.filter { !it.releasing }.forEach { slot ->
            val candidates = controllers.filter { b.root(it)?.display?.displayId == slot.display }
            check(candidates.size <= 1) { "SystemUI 同屏状态来源不唯一" }
            slot.controller = candidates.singleOrNull()
            slot.views.updateRoots(currentRoots, slot.controller?.let(b::root))
            apply(slot)
        }
        reindex()
        roots.entries.toList().forEach { (root, listener) -> if (root !in currentRoots) {
            if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            roots.remove(root)
        } }
        currentRoots.filter { root -> slots.containsKey(root.display?.displayId) }.forEach { root ->
            if (!roots.containsKey(root)) {
                val listener = ViewTreeObserver.OnGlobalLayoutListener { changedOnMain() }
                root.viewTreeObserver.addOnGlobalLayoutListener(listener); roots[root] = listener
            }
        }
    }
    private fun reindex() {
        viewOwners.clear(); treeOwners.clear()
        slots.values.filter { !it.releasing }.forEach { slot ->
            slot.views.entryViews().forEach { viewOwners[it] = slot }
            slot.views.treeViews().forEach { treeOwners[it] = slot }
        }
    }
    private fun apply(slot: Slot) {
        val scenes = slot.controller?.let { binding.value.scenes(it) }
        slot.views.configure(slot.control, SystemBarScenes(slot.control?.keyboard == true, scenes?.first == true, scenes?.second == true))
    }
    private fun sample(slot: Slot): SystemBarUiState {
        if (slot.failure != null) return unavailable(slot, requireNotNull(slot.failure))
        val scene = slot.controller?.let { binding.value.scenes(it) }
        // Absence on secondary displays is not evidence that a ROM has no supplemental status UI.
        val observed = slot.views.observe()
        val error = slot.failure ?: observed.third ?: if (scene == null) "此显示屏的 SystemUI 实际状态来源尚不可读" else null
        val value = SystemBarUiState(slot.user, slot.display, slot.control?.revision ?: 0, 0,
            scene?.first == true, scene?.second == true, observed.first, observed.second, false, error, slot.session)
        val before = slot.sample
        if (before?.copy(sequence = 0) == value) return before
        return value.copy(sequence = ++slot.sequence).also { slot.sample = it }
    }
    private fun unavailable(slot: Slot, message: String): SystemBarUiState = SystemBarUiState(
        slot.user, slot.display, slot.control?.revision ?: 0, ++slot.sequence,
        slot.sample?.lockscreen ?: false, slot.sample?.notifications ?: false,
        null, null, false, message.take(512), slot.session).also { slot.sample = it }
    private fun failed(slot: Slot, failure: Throwable) {
        slot.failure = "SystemUI 系统栏处理失败：${failure.javaClass.simpleName}"
        // Restore independently. Keep any failed restore owned by the view entry.
        slot.control = null
        try { slot.views.configure(null, SystemBarScenes()) }
        catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
        // Diagnostics/notification are best effort here; never escape into Android's callback.
        try { publish(unavailable(slot, requireNotNull(slot.failure))) } catch (_: Throwable) { }
    }
    private fun publish(value: SystemBarUiState) {
        val slot = slots[value.display]?.takeIf { it.session == value.session && !it.releasing } ?: return
        slot.outbound = value
        if (!slot.reportPending.compareAndSet(false, true)) return
        try { reports.execute {
            var sent: SystemBarUiState? = null
            try { slot.outbound?.let { sent = it; if (!closed && !slot.releasing) slot.observer.changed(encode(it)) } }
            catch (_: Throwable) { event { slots[value.display]?.takeIf { it === slot }?.let(::releaseSlot) } }
            finally {
                slot.reportPending.set(false)
                // A single resubmission is driven by an actual new value that arrived in-flight.
                if (!closed && !slot.releasing && slot.outbound !== sent) event { slot.outbound?.let(::publish) }
            }
        } } catch (_: RejectedExecutionException) { slot.reportPending.set(false); slot.failure = "系统栏状态通知队列已满" }
    }
    private fun changedOnMain() {
        if (closed || !gate.accepting || frameworkWriteDepth != 0) return
        slots.values.filter { !it.releasing }.forEach { slot ->
            try {
                apply(slot)
                val previous = slot.sample
                val next = sample(slot)
                if (next !== previous) publish(next)
            } catch (failure: Throwable) { failed(slot, failure) }
        }
    }
    private fun event(finished: () -> Unit = {}, block: () -> Unit): Boolean {
        if (closed) { finished(); return false }
        try { tasks.submit { if (!closed && gate.enter()) try {
            try { block() } catch (failure: Throwable) { slots.values.toList().forEach { failed(it, failure) } }
        } finally { gate.leave() } }.future.whenComplete { _, _ -> finished() }
            return true
        } catch (_: RejectedExecutionException) { finished(); return false }
    }
    private fun rootsChanged() {
        val request = Any()
        if (!eventsPending.compareAndSet(null, request)) return
        event(finished = { eventsPending.compareAndSet(request, null) }) {
            eventsPending.compareAndSet(request, null)
            discover(); changedOnMain()
        }
    }
    private fun intercept(id: String, chain: XposedInterface.Chain): Any? {
        if (closed || !gate.accepting) return chain.proceed()
        if (id.startsWith("view")) {
            if (Looper.myLooper() !== main.looper) return chain.proceed()
            val view = chain.thisObject as? View ?: return chain.proceed()
            val owner = viewOwners[view] ?: return chain.proceed()
            if (owner.views.writing || frameworkWriteDepth != 0 || owner.releasing) return chain.proceed()
            val entry = owner.views.entry(view) ?: return chain.proceed()
            if (!entry.active) return chain.proceed()
            val args = chain.args.toTypedArray()
            try { owner.views.authored(entry, id, args) }
            catch (failure: Throwable) { failed(owner, failure); return chain.proceed() }
            return owner.views.frameworkSetter { chain.proceed(args) }
        }
        if (id == "childAdded" || id == "childRemoved") {
            if (Looper.myLooper() !== main.looper) return chain.proceed()
            val owner = treeOwners[chain.thisObject] ?: return chain.proceed()
            val result = chain.proceed()
            if (!owner.views.writing && !owner.releasing) rootsChanged()
            return result
        }
        val onMain = Looper.myLooper() === main.looper
        val resources = id == "containerResources" || id == "quickResources" || id == "qsResources" || id == "headerVisibility"
        if (resources && onMain) {
            if (frameworkWriteDepth++ == 0) slots.values.filter { !it.releasing }.forEach { slot ->
                try { slot.views.restoreForFramework() } catch (failure: Throwable) { failed(slot, failure) }
            }
        }
        return try { chain.proceed() } finally {
            // Our callbacks never replace an exception thrown by Android's original method.
            if (resources && onMain) frameworkWriteDepth--
            try {
                when (id) {
                    "rootAdded", "rootRemoved" -> rootsChanged()
                    else -> if (onMain) changedOnMain() else event(block = ::changedOnMain)
                }
            } catch (failure: Throwable) {
                if (onMain) slots.values.toList().forEach { failed(it, failure) }
            }
        }
    }
    private fun releaseSlot(slot: Slot) {
        slot.releasing = true; slot.outbound = null
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) { try { block() } catch (t: Throwable) {
            if (failure == null) failure = t else failure!!.addSuppressed(t)
        } }
        attempt { slot.views.close() }
        if (slot.deathLinked) attempt { slot.observer.asBinder().unlinkToDeath(slot.death, 0); slot.deathLinked = false }
        roots.entries.toList().forEach { (root, listener) -> if (root.display?.displayId == slot.display) {
            attempt {
                if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(listener)
                roots.remove(root)
            }
        } }
        if (failure == null) slots.remove(slot.display, slot)
        reindex()
        if (!closed && slots.isEmpty()) try { reports.execute {
            try { releaseUnusedHooks() } catch (cleanup: Throwable) { hookCleanupFailure = cleanup }
        } } catch (cleanup: RejectedExecutionException) { hookCleanupFailure = cleanup }
        failure?.let { throw it }
    }
    /** Last observer/request releases global View hooks too. Never unhook on SystemUI's main
     * callback, or race a preparation that has installed hooks but not published its slot yet. */
    private fun releaseUnusedHooks(): Unit = synchronized(prepareLock) {
        check(Looper.myLooper() !== main.looper) { "系统栏 Hook 释放不能阻塞主线程" }
        if (!onMain { slots.isEmpty() }) return@synchronized
        hooksReady = false
        var failure: Throwable? = null
        hooks.toList().asReversed().forEach { hook ->
            try { hook.close(); hooks.remove(hook) } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        hookCleanupFailure = failure
        failure?.let { throw it }
        Unit
    }
    private fun encode(value: SystemBarUiState) = Wire.json.encodeToString(value)
    val idle: Boolean get() = tasks.idle && reports.activeCount == 0 && reports.queue.isEmpty()
    override fun close() {
        closed = true
        var error: Throwable? = null
        try { onMain {
            var failure: Throwable? = null
            slots.values.toList().forEach { try { releaseSlot(it) } catch (t: Throwable) {
                if (failure == null) failure = t else failure!!.addSuppressed(t)
            } }
            failure?.let { throw it }
        } } catch (t: Throwable) { error = t }
        synchronized(prepareLock) {
            hooksReady = false
            hooks.toList().asReversed().forEach { hook ->
                try { hook.close(); hooks.remove(hook) } catch (failure: Throwable) { if (error == null) error = failure else error!!.addSuppressed(failure) }
            }
        }
        reports.shutdown()
        if (error == null) tasks.close()
        error?.let { throw it }
    }
    fun awaitClosed(timeoutMs: Long) = tasks.awaitClosed(timeoutMs) && reports.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
}
