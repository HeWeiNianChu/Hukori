package com.hewei.hukori.hook

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.WindowManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/**
 * The module owns requests; nodes only borrow this controller. All WMS values are accessed under
 * its real lock. DEX, IPC and Hook installation are confined to preparation/cleanup lanes.
 */
internal class SystemBarWindows(
    loader: ClassLoader,
    private val user: () -> Int,
    private val ui: SystemBarUiConnection,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
    private val cleanup: (() -> Unit) -> Unit,
) : AutoCloseable {
    private val b = SystemBarWindowBindings(loader)
    private val manager = b.manager()
    private val lock = b.lock(manager)
    private val handler: Handler = b.handler(manager)
    private val requests = SystemBarRequests()
    private val hooks = ArrayList<AutoCloseable>()
    private val epoch = AtomicLong()
    private val tasks = SystemBarTasks({ handler.post(it) }, { handler.removeCallbacks(it) })
    private val imeFactory = { SystemBarIme(loader, install) }
    @Volatile private var imeInstance: SystemBarIme? = null
    private val ime get() = imeInstance ?: imeFactory().also { imeInstance = it }
    private var hooksReady = false
    @Volatile private var closing = false
    private val writing = ThreadLocal.withInitial { false }
    private val adjustingSource = ThreadLocal<Boolean>()
    private val legacyDisplay = ThreadLocal<Any?>()
    private val nativeInsets = ThreadLocal.withInitial { false }
    private val slots = HashMap<Int, Slot>()
    private var restoreTask: SystemBarTasks.Task<Unit>? = null
    private var restoringSlots: List<Slot>? = null
    @Volatile private var closed = false
    private class AnimationOwner(val slot: Slot, val provider: Any, val bar: SystemBar, val leash: Any, val edge: Int) {
        val frame = AtomicReference<AnimationFrame?>()
    }
    private data class AnimationFrame(val leash: Any, val visible: Boolean?)
    @Volatile private var animationOwners: List<AnimationOwner> = emptyList()
    private class Slot(val user: Int, val dc: Any, var ui: SystemBarUiState) {
        val originalWindows = IdentityHashMap<Any, Boolean>()
        val targets = HashMap<SystemBar, Any>()
        val applied = IdentityHashMap<Any, Boolean>()
        var control: SystemBarUiControl? = null
        var revision = 0L
        var failure: String? = null
        var recoveryQueued = false
        val leashPending = HashSet<SystemBar>()
        val restorations = SystemBarRestorations()
        var retirementFailure: Throwable? = null
        var uses = 0
        var retiring = false
        var nativeTarget: SystemBarNativeTarget.Instance? = null
        var nativeRetirement: CompletableFuture<Unit>? = null
        val hidingAnimation = HashSet<SystemBar>()
    }
    data class Sample(val status: SystemBarObservation, val navigation: SystemBarObservation)
    val idle: Boolean get() = tasks.idle && ui.idle && imeInstance?.idle != false

    private fun slot(dc: Any): Slot? = slots[b.id(dc)]?.takeIf { !closed && !it.retiring && it.dc === dc && it.user == user() && !closing }
    private fun dcOfWindow(win: Any?): Any? = win?.let { b.windowDisplay.invoke(it) }
    private fun barOfWindow(dc: Any, win: Any?): SystemBar? = when {
        win == null -> null
        b.window(dc, SystemBar.STATUS) === win -> SystemBar.STATUS
        b.window(dc, SystemBar.NAVIGATION) === win -> SystemBar.NAVIGATION
        else -> null
    }
    private fun scenes(s: Slot): SystemBarScenes {
        val ime = b.imeWindow(s.dc)
        val keyboard = ime != null && b.visible.invoke(ime) == true
        val policy = b.policy(s.dc)
        val keyguard = b.isKeyguard?.invoke(policy) as? Boolean
        val occluded = b.isOccluded?.invoke(policy) as? Boolean
        return SystemBarScenes(keyboard, if (keyguard != null && occluded != null) keyguard && !occluded else s.ui.lockscreen,
            s.ui.notifications)
    }
    private fun request(s: Slot, bar: SystemBar) = requests.get(s.user, b.id(s.dc), bar)?.request
    private fun effective(s: Slot, bar: SystemBar): SystemBarMode? =
        if (s.failure != null || s.ui.error != null) null else request(s, bar)?.effective(scenes(s))
    private fun hidden(s: Slot, bar: SystemBar) = effective(s, bar) == SystemBarMode.HIDE
    private fun extend(s: Slot) = hidden(s, SystemBar.STATUS) && request(s, SystemBar.STATUS)?.spec?.cutout == SystemBarCutout.EXTEND
    private fun actualWindowMode(s: Slot, bar: SystemBar): Boolean? = when (effective(s, bar)) {
        SystemBarMode.SHOW -> true
        SystemBarMode.HIDE -> transient(s, bar)
        null -> null
    }
    private fun transient(s: Slot, bar: SystemBar) = b.transient(s.dc, bar) || bar in s.hidingAnimation
    private inline fun <T> writing(block: () -> T): T {
        val previous = writing.get()
        writing.set(true)
        return try { block() } finally { if (previous) writing.set(true) else writing.remove() }
    }
    private fun problem(s: Slot?, failure: Throwable) {
        if (s == null) return
        s.failure = "系统栏控制不可用：${failure.javaClass.simpleName}".take(512)
        if (s.recoveryQueued || closing || closed) return
        s.recoveryQueued = true
        // One recovery caused by this failure, never a periodic retry or a task that retries itself.
        try { tasks.submit {
            try { synchronized(lock) {
                if (slots[b.id(s.dc)] !== s) return@synchronized
                s.restorations.restore()?.let { throw it }
                writing { syncWindows(s); refreshPolicy(s); invalidateGeometry(s) }
                publishChanged(s)
            } } finally { synchronized(lock) { s.recoveryQueued = false } }
        }.future.whenComplete { _, error -> if (error != null) synchronized(lock) {
            s.failure = "系统栏恢复尚未完成：${error.javaClass.simpleName}"
        } } } catch (_: Throwable) { s.recoveryQueued = false }
    }
    private fun prepare(selected: Int, display: Int): Slot {
        check(!closed && !closing && selected == user()) { "系统栏用户已切换" }
        synchronized(lock) {
            val dc = b.display(manager, display) ?: throw CapabilityUnavailable("显示屏 $display 不存在")
            slots[display]?.let { existing ->
                check(!existing.retiring) { "系统栏宿主仍在释放" }
                if (existing.user == selected && existing.dc === dc && existing.ui.error == null) {
                    existing.uses++
                    return existing
                }
                check(existing.user == selected && existing.dc === dc) { "旧显示屏的系统栏资源尚未释放" }
            }
            check(slots.size < 16 || slots.containsKey(display)) { "系统栏显示屏数量达到上限" }
        }
        val initial = ui.prepare(selected, display)
        try {
            initial.error?.let { throw CapabilityUnavailable(it) }
            return synchronized(lock) {
                check(!closed && !closing && selected == user())
                val dc = b.display(manager, display) ?: throw CapabilityUnavailable("显示屏 $display 不存在")
                val old = slots[display]
                if (old != null && old.user == selected && old.dc === dc) {
                    check(!old.retiring)
                    old.ui = initial; old.control = null; old.uses++; old
                } else Slot(selected, dc, initial).also { it.uses++; slots[display] = it }
            }
        } catch (failure: Throwable) {
            try { ui.release(selected, display) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    private fun releaseUse(s: Slot) {
        val mayRelease = synchronized(lock) {
            check(s.uses > 0)
            --s.uses == 0 && SystemBar.entries.all { request(s, it) == null }
        }
        if (!mayRelease) return
        try { cleanup {
            val retire = synchronized(lock) {
                (slots[b.id(s.dc)] === s && s.uses == 0 && SystemBar.entries.all { request(s, it) == null })
                    .also { if (it) s.retiring = true }
            }
            if (retire) {
                var error: Throwable? = null
                fun attempt(work: () -> Unit) { try { work() } catch (failure: Throwable) {
                    if (error == null) error = failure else if (error !== failure) error!!.addSuppressed(failure)
                } }
                // Preparation can create a native target before a request is committed. Retire
                // it on WMS even when the action was cancelled and there is no window to restore.
                attempt { tasks.submit { synchronized(lock) {
                        check(s.restorations.empty && s.originalWindows.isEmpty()) { "系统栏窗口恢复尚未完成" }
                        animationOwners = animationOwners.filter { it.slot !== s }
                        s.nativeTarget?.let { s.nativeRetirement = b.nativeTarget!!.close(it) }
                    } }.future.get(3, TimeUnit.SECONDS) }
                attempt { ui.release(s.user, b.id(s.dc)) }
                attempt { s.nativeRetirement?.get(3, TimeUnit.SECONDS) }
                if (error == null) {
                    synchronized(lock) { s.nativeTarget = null; s.targets.clear(); slots.remove(b.id(s.dc), s) }
                    releaseUnusedHooks()
                } else {
                    synchronized(lock) { s.retirementFailure = error }
                    throw requireNotNull(error)
                }
            }
        } } catch (failure: Throwable) { synchronized(lock) { s.retirementFailure = failure } }
    }
    /** Runs on the same BARS lane as preparation, never from a hooked WMS/UI callback. */
    private fun releaseUnusedHooks() {
        if (synchronized(lock) { slots.isNotEmpty() }) return
        hooksReady = false
        var failure: Throwable? = null
        hooks.toList().asReversed().forEach { hook -> try { hook.close(); hooks.remove(hook) }
            catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
        try { imeInstance?.close(); imeInstance = null }
        catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) }
        failure?.let { throw it }
    }
    fun observe(selected: Int, display: Int): AutoCloseable {
        val s = prepare(selected, display)
        try {
            ensureHooks()
            synchronized(lock) { updateAnimationOwners(s, b.providers(s.dc)) }
        } catch (failure: Throwable) { releaseUse(s); throw failure }
        val released = AtomicBoolean()
        return AutoCloseable { if (released.compareAndSet(false, true)) releaseUse(s) }
    }
    fun read(selected: Int, display: Int, bar: SystemBar, token: RunToken): Sample {
        token.check()
        val generation = epoch.get()
        val prepared = prepare(selected, display)
        var reading: SystemBarTasks.Task<Sample>? = null
        try {
        ensureHooks()
        synchronized(lock) { updateAnimationOwners(prepared, b.providers(prepared.dc)) }
        val state = ui.read(selected, display)
        val currentIme = if (bar == SystemBar.NAVIGATION) synchronized(lock) { b.display(manager, display)?.let { dc -> b.imeWindow(dc)?.takeIf { b.surfaceVisible(it) } } } else null
        val imeState = if (currentIme != null) ime.read(selected, display) else SystemBarObservation(false, false)
        token.check()
        // InsetsController callbacks are serialized by WMS's looper, but do not all take the
        // global lock themselves. Sample on that looper instead of racing its animation list.
        val task = tasks.submit { synchronized(lock) {
            token.check()
            check(!closed && !closing && selected == user() && generation == epoch.get())
            val dc = b.display(manager, display) ?: throw CapabilityUnavailable("显示屏已移除")
            if (bar == SystemBar.NAVIGATION) check(b.imeWindow(dc)?.takeIf { b.surfaceVisible(it) } === currentIme) { "输入法在判断期间已变化" }
            val s = slot(dc)
            check(s === prepared && state.session == prepared.ui.session && state.revision >= prepared.revision &&
                state.sequence >= prepared.ui.sequence) { "系统栏在判断期间已变化" }
            val raw = b.raw(dc)
            val delivered = b.deliveredInsets(dc)
            fun observe(bar: SystemBar): SystemBarObservation {
                val window = b.window(dc, bar)
                val source = b.insets.observed(raw, bar)
                if (window == null || source == null) return SystemBarObservation(null, null, "系统栏窗口或 Insets 来源尚不可读")
                // Native transient sources are hidden in client Insets even while the leash is shown.
                val transient = transient(prepared, bar)
                val surface = b.surfaceVisible(window)
                val owners = animationOwners.filter { it.slot === s && it.bar == bar }
                val frames = owners.map { it.frame.get() }
                val animationVisible = if (frames.isEmpty()) null else triAny(*frames.map { it?.visible }.toTypedArray())
                val nativeStable = if (b.nativeTarget != null && b.animation != null && owners.isNotEmpty())
                    triAny(*owners.map { owner ->
                        val native = prepared.nativeTarget
                        if (native != null && prepared.targets.values.any { it === b.target(owner.provider) })
                            b.nativeTarget.stableController(native.controller, bar) { b.animation.same(owner.leash, it) }
                        else b.nativeTarget.stable(b.target(owner.provider), bar) { b.animation.same(owner.leash, it) }
                    }.toTypedArray()) else null
                val localVisible: Boolean? = when {
                    !surface -> false
                    b.hasUnobservedParentAnimation(window) -> null
                    b.clientAnimating(dc, bar) -> null
                    transient -> if (b.animation == null) true else animationVisible ?: nativeStable
                    frames.any { it != null } && animationVisible == null -> null
                    else -> nativeStable ?: (source.first && (animationVisible ?: true))
                }
                val supplementalVisible = if (bar == SystemBar.STATUS) state.statusVisible else state.navigationVisible
                val stable = b.stableReservation(dc, bar, preserveCutout = !extend(prepared))
                val cutoutReserved=bar==SystemBar.STATUS && extend(prepared) &&
                    b.insets.safeInsets(delivered)?.let{it.left>0 || it.top>0 || it.right>0 || it.bottom>0}==true
                val reserve = b.insets.reserve(delivered, bar) || stable == true || cutoutReserved ||
                    (bar == SystemBar.STATUS && state.statusReserved == true) || (bar == SystemBar.NAVIGATION && imeState.reserved == true)
                val visible = triAny(localVisible, supplementalVisible, if (bar == SystemBar.NAVIGATION) imeState.visible else false)
                return SystemBarObservation(visible,
                    if (reserve) true else if (stable == null || bar == SystemBar.STATUS && state.statusReserved == null ||
                        bar == SystemBar.NAVIGATION && imeState.reserved == null) null else false,
                    s?.failure ?: state.error ?: if (visible == null && bar == SystemBar.NAVIGATION) imeState.failure else null)
            }
            val unused = SystemBarObservation(null, null, "此栏未在本次判断中读取")
            if (bar == SystemBar.STATUS) Sample(observe(bar), unused) else Sample(unused, observe(bar))
        } }
        reading = task
        return try { task.future.get(3, TimeUnit.SECONDS) }
        finally { task.cancelQueued() }
        } finally {
            val submitted = reading
            if (submitted == null) releaseUse(prepared)
            else releaseAfter(prepared, submitted.future)
        }
    }
    private fun releaseAfter(s: Slot, completion: CompletableFuture<*>) {
        // A timeout only ends the caller's wait. A running WMS read retains this slot until its
        // actual result arrives; queued cancellation is also delivered by the task's future.
        completion.whenComplete { _, _ -> releaseUse(s) }
    }
    private fun triAny(vararg values: Boolean?): Boolean? = if (values.any { it == true }) true else if (values.any { it == null }) null else false
    fun execute(selected: Int, plan: SystemControlPlan, token: RunToken): ControlPending {
        token.check()
        val generation = epoch.get()
        val spec = SystemBars.spec(plan)
        val display = spec.display()
        val bar = SystemBars.bar(plan.provider)
        val mode = SystemBars.mode(plan.provider)
        val s = prepare(selected, display)
        // Install all required contracts before any persistent request or window mutation.
        try {
            if (bar == SystemBar.NAVIGATION) ime.prepare()
            ensureHooks()
            if (mode == SystemBarMode.HIDE && b.controlTarget != null && b.hidingTarget == null) {
                val target = hiddenTarget(s, bar)
                synchronized(lock) { s.targets.putIfAbsent(bar, target) }
            }
            token.check()
        } catch (failure: Throwable) {
            releaseUse(s)
            throw failure
        }
        val cancelled = AtomicBoolean()
        val future = CompletableFuture<Any?>()
        val task = try { tasks.submit {
            var submitted = false
            var control: SystemBarUiControl? = null
            try {
                synchronized(lock) {
                    token.check()
                    check(!cancelled.get() && !closed && generation == epoch.get() && selected == user()) { "系统栏请求已失效" }
                    check(slot(s.dc) === s && b.display(manager, display) === s.dc) { "显示屏已移除" }
                    s.ui.error?.let { throw CapabilityUnavailable(it) }
                    if (bar == SystemBar.STATUS && spec.cutout == SystemBarCutout.EXTEND && !b.insets.canExtend() && b.legacy == null)
                        throw CapabilityUnavailable("当前布局尚未确认摄像头延伸契约")
                    val window = b.window(s.dc, bar) ?: throw CapabilityUnavailable("显示屏 $display 没有该系统栏窗口")
                    val providers = b.providers(s.dc)
                    check(providers.any { b.insets.bar(b.providerSource.get(it)) == bar }) { "系统栏 Insets 来源缺失" }
                    requests.checkCapacity(selected, display, bar)
                    if (mode == SystemBarMode.HIDE && b.hidingTarget == null && b.nativeTarget?.available == true && s.nativeTarget == null)
                        s.nativeTarget = b.nativeTarget.create(s.dc)
                    s.originalWindows.putIfAbsent(window, b.policyVisible.invoke(window) as Boolean)
                    requests.put(selected, display, bar, mode, spec)
                    submitted = true
                    s.failure = null
                    // From this point cancellation never undoes or retries the submitted intent.
                    writing {
                        if (mode == SystemBarMode.SHOW && transient(s, bar))
                            b.insetsPolicy(s.dc)?.let { b.abortTransient!!.invoke(it) }
                        syncWindows(s)
                        refreshPolicy(s)
                        providers.forEach { b.providerPostLayout.invoke(it); adjustSource(s, it) }
                        invalidateGeometry(s)
                        s.failure?.let { throw CapabilityUnavailable(it) }
                        control = uiControl(s)
                    }
                }
                val selectedControl = requireNotNull(control)
                val imeSubmit = synchronized(lock) { configureIme(s, selectedControl) }
                CompletableFuture.allOf(ui.submit(selectedControl), imeSubmit).whenComplete { _, failure ->
                    if (failure != null) {
                        synchronized(lock) { if (slots[display] === s) problem(s, failure) }
                        future.completeExceptionally(CapabilityUnavailable("窗口控制已提交，SystemUI 提交结果未知", failure))
                    }
                    else future.complete(mapOf("status" to "SUBMITTED", "displayId" to display, "bar" to bar.name, "mode" to mode.name))
                }
            } catch (failure: Throwable) {
                if (submitted) synchronized(lock) { problem(s, failure) }
                future.completeExceptionally(if (submitted) CapabilityUnavailable("系统栏控制已部分提交，结果未知", failure) else failure)
            }
        } } catch (failure: Throwable) { releaseUse(s); throw failure }
        task.future.whenComplete { _, failure -> if (failure != null) {
            future.completeExceptionally(failure)
        } }
        // Count both queued/executing work and its asynchronous acknowledgements. One cancellation
        // cannot retire a session another same-display action is preparing or submitting.
        CompletableFuture.allOf(task.future, future).whenComplete { _, _ -> releaseUse(s) }
        return ControlPending(future) { cancelled.set(true); task.cancelQueued() }
    }
    private fun syncWindows(s: Slot) {
        val liveWindows = SystemBar.entries.mapNotNull { b.window(s.dc, it) }
        s.originalWindows.entries.toList().forEach { (old, visible) -> if (liveWindows.none { it === old }) {
            if (b.attached(old)) b.windowVisibility(old, visible)
            s.originalWindows.remove(old)
        } }
        s.applied.keys.removeAll { old -> liveWindows.none { it === old } }
        val providers = b.providers(s.dc)
        for (bar in SystemBar.entries) {
            val win = b.window(s.dc, bar) ?: continue
            val requested = actualWindowMode(s, bar)
            if (requested != null) {
                s.originalWindows.putIfAbsent(win, b.policyVisible.invoke(win) as Boolean)
                if (s.applied[win] != requested || b.policyVisible.invoke(win) != requested) {
                    b.windowVisibility(win, requested); s.applied[win] = requested
                }
            } else s.originalWindows[win]?.let {
                b.windowVisibility(win, it); s.originalWindows.remove(win); s.applied.remove(win)
            }
        }
        // A provider's nested setter hook need not be the last writer in a layout pass.
        // Reconcile the completed native state at the existing outer layout/policy boundaries.
        providers.forEach { adjustSource(s, it) }
        updateAnimationOwners(s, providers)
    }
    private fun updateAnimationOwners(s: Slot, providers: List<Any>) {
        if (b.animation == null) return
        val next = ArrayList<AnimationOwner>()
        providers.forEach { provider ->
            val bar = b.insets.bar(requireNotNull(b.providerSource.get(provider))) ?: return@forEach
            val control = b.providerControl!!.get(provider) ?: return@forEach
            val leash = b.getLeash!!.invoke(control) ?: return@forEach
            val frame = b.insets.frame(requireNotNull(b.providerSource.get(provider)))
            val edge = if (bar == SystemBar.STATUS) 1 else if (frame.width() >= frame.height()) 3
                else if (frame.left <= 0) 0 else 2
            next += animationOwners.firstOrNull { it.slot === s && it.provider === provider && it.leash === leash && it.edge == edge }
                ?: AnimationOwner(s, provider, bar, leash, edge)
        }
        animationOwners = animationOwners.filter { it.slot !== s } + next
    }
    private fun refreshPolicy(s: Slot) {
        b.attributes.invoke(b.policy(s.dc))
        b.insetsPolicy(s.dc)?.let { b.updateTargets!!.invoke(it, b.focusWindow.get(s.dc)) }
    }
    private fun invalidateGeometry(s: Slot) {
        b.decor?.get(b.policy(s.dc))?.let { b.invalidateDecor!!.invoke(it) }
        b.layoutNeeded.invoke(s.dc)
        b.traversal.invoke(manager)
        b.notifyInsets.invoke(b.controller(s.dc))
        b.configuration.invoke(s.dc)
    }
    private fun adjustSource(s: Slot, provider: Any) {
        val source = requireNotNull(b.providerSource.get(provider))
        val bar = b.insets.bar(source)
        if (bar == null && b.insets.type(source) and (16 or 32) == 0) return
        val win = b.providerWindow.get(provider) ?: return
        val owner = barOfWindow(s.dc, win) ?: return
        if ((bar != null && bar != owner) || !hidden(s, owner)) return
        val available = b.available.invoke(win) == true
        val frame = b.insets.frame(source)
        adjustingSource.set(true)
        try {
            // Use Android's setter to maintain INVALID flags, source visibility and side hints.
            // Policy hiding alone must not invalidate an otherwise usable gesture host, while a
            // missing surface, parent/exit or destruction must keep its native unavailable state.
            val changed = b.providerServer.getBoolean(provider) != available
            if (changed) b.setServerVisible.invoke(provider, available)
            if (available) {
                // Older providers compute geometry directly from the current window/frame callback.
                // Recompute only after recovering availability; never revive cached rotation data.
                if (changed && b.providerSourceFrame == null && b.updateSourceFrame?.parameterCount == 0)
                    b.updateSourceFrame.invoke(provider)
                // A current empty native frame is authoritative; never resurrect an old layout.
                val native = b.providerSourceFrame?.get(provider) as? Rect
                if (native != null && frame != native) {
                    if (b.frameVisibility != null) b.frameVisibility.invoke(provider)
                    else b.insets.restoreFrame(source, native)
                }
                // Gesture sources retain their real client visibility. Only bar sources are hidden;
                // layout/dispatch/metrics still clear bar reservation on private Insets copies.
                if (bar != null && !transient(s, bar)) {
                    if (b.insets.visible(source)) b.insets.visibility(source, false)
                } else if (b.insets.visible(source) != b.providerClient.getBoolean(provider)) b.updateVisibility.invoke(provider)
            }
        } finally {
            adjustingSource.remove()
        }
    }
    private fun uiControl(s: Slot): SystemBarUiControl {
        val healthy = s.failure == null && s.ui.error == null
        val status = if (healthy) request(s, SystemBar.STATUS) else null
        val nav = if (healthy) request(s, SystemBar.NAVIGATION) else null
        val value = SystemBarUiControl(s.user, b.id(s.dc), 0, status?.mode, nav?.mode,
            status?.spec ?: SystemBarSpec(), nav?.spec ?: SystemBarSpec(), scenes(s).keyboard,
            transient(s, SystemBar.STATUS), transient(s, SystemBar.NAVIGATION), s.ui.session)
        if (s.control?.copy(revision = 0) == value) return requireNotNull(s.control)
        return value.copy(revision = ++s.revision).also { s.control = it }
    }
    private fun publishChanged(s: Slot) {
        if (s.control == null && SystemBar.entries.all { request(s, it) == null }) return
        val before = s.control
        val after = uiControl(s)
        if (after != before) CompletableFuture.allOf(ui.submit(after), configureIme(s, after)).whenComplete { _, failure ->
            if (failure != null) synchronized(lock) { if (slot(s.dc) === s) problem(s, failure) }
        }
    }
    private fun configureIme(s: Slot, control: SystemBarUiControl): CompletableFuture<Unit> =
        if (imeInstance != null) ime.configure(control.user, control.display, imeControlled(s, control))
        else CompletableFuture.completedFuture(Unit)
    private fun imeControlled(s: Slot, control: SystemBarUiControl): Boolean = control.navigation?.let {
        SystemBarRequest(it, control.navigationSpec).effective(SystemBarScenes(control.keyboard,
            s.ui.lockscreen, s.ui.notifications)) != null
    } == true
    fun uiChanged(state: SystemBarUiState?) {
        enqueue {
            synchronized(lock) {
                if (closed || closing) return@synchronized
                val affected = if (state == null) slots.values.toList() else listOfNotNull(slots[state.display])
                affected.forEach { s ->
                    val previous = s.ui
                    if (s.retiring) return@forEach
                    if (state == null) s.ui = s.ui.copy(error = "SystemUI 系统栏连接已断开")
                    else if (state.user != s.user || state.session != s.ui.session || state.sequence < s.ui.sequence) return@forEach
                    else s.ui = state
                    if (previous.lockscreen != s.ui.lockscreen || previous.notifications != s.ui.notifications || previous.error != s.ui.error) {
                        writing { syncWindows(s); refreshPolicy(s); invalidateGeometry(s) }
                        publishChanged(s)
                    }
                }
            }
        }
    }
    /** Called on the isolated BARS preparation lane after an authenticated host reconnects. */
    fun reconnect() {
        val targets = synchronized(lock) { slots.values.map { it.user to b.id(it.dc) } }
        targets.forEach { (selected, display) ->
            try {
                val s = prepare(selected, display)
                try { enqueue { synchronized(lock) { if (slot(s.dc) === s) {
                    writing { syncWindows(s); refreshPolicy(s); invalidateGeometry(s) }; publishChanged(s)
                } } } } finally { releaseUse(s) }
            } catch (failure: Throwable) { synchronized(lock) { slots[display]?.let { problem(it, failure) } } }
        }
    }
    private fun ensureHooks() {
        if (hooksReady) return
        check(hooks.isEmpty()) { "系统栏部分 Hook 尚未退出" }
        try {
            b.hooks.forEach { (id, method) ->
                hooks += install(method, "hukori.systemBars.$id", XposedInterface.Hooker { chain -> intercept(id, chain) })
            }
            hooksReady = true
        } catch (failure: Throwable) {
            hooks.toList().asReversed().forEach { hook -> try { hook.close(); hooks.remove(hook) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) } }
            if (hooks.isNotEmpty()) throw ControlBindingFailure(this, failure)
            throw failure
        }
    }
    private fun intercept(id: String, chain: XposedInterface.Chain): Any? {
        if (closed || closing || adjustingSource.get() == true) return chain.proceed()
        if (id == "animateInsets") return animationFrame(chain)
        if (id == "nativeFinished") {
            val result = chain.proceed()
            try { synchronized(lock) {
                val receiver = chain.thisObject
                slots.values.filter { !it.retiring && !closed && !closing && it.user == user() &&
                    it.hidingAnimation.isNotEmpty() && it.nativeTarget?.controller === receiver }.forEach { s ->
                    updateAnimationOwners(s, b.providers(s.dc))
                    finishNativeHide(s)
                }
            } } catch (failure: Throwable) { synchronized(lock) { slots.values.forEach { problem(it, failure) } } }
            return result
        }
        if (id == "prepareTransient") {
            val previous = nativeInsets.get()
            nativeInsets.set(true)
            return try { chain.proceed() } finally { if (previous) nativeInsets.set(true) else nativeInsets.remove() }
        }
        // Every registered WMS point runs with the WMS lock, including direct calls from this class.
        // The synchronized block is reentrant and also protects rare OEM callers outside that lock.
        return synchronized(lock) {
            val receiver = chain.thisObject
            var dc: Any? = null
            var s: Slot? = null
            try {
                dc = when {
                    id == "show" || id == "hide" || id == "windowInsets" -> dcOfWindow(receiver)
                    id.startsWith("legacy") || id == "policyLayout" || id == "keepDecor" || id == "layoutWindow" || id == "simulateDisplay" -> if (id == "legacyFlags" || id == "legacyUiFlags")
                        dcOfWindow(chain.args[0]) ?: legacyDisplay.get() else b.policyDisplay.get(receiver)
                    id == "removeDisplay" -> receiver
                    id == "postLayout" || id == "dispatchInsets" -> b.controllerDisplay.get(receiver)
                    id == "barVisible" -> b.policyInsetsDisplay!!.get(b.barWindowPolicy!!.get(receiver))
                    id == "statusTarget" || id == "navigationTarget" || id == "updateTargets" || id == "showTransient" ||
                        id == "hideTransient" || id == "abortTransient" || id == "metricsInsets" || id == "metricsResult" || id == "animation" -> b.policyInsetsDisplay!!.get(receiver)
                    else -> b.providerDisplay.get(receiver)
                }
                s = dc?.let(::slot)
            } catch (_: Throwable) { /* An unmatched foreign call retains its original behavior. */ }
            if (s == null) return@synchronized chain.proceed()
            val selected = s
            val args = chain.args.toTypedArray()
            var skip = false
            var skipResult: Any? = null
            try {
                when (id) {
                    "hideTransient" -> if (s.nativeTarget != null) SystemBar.entries.filterTo(s.hidingAnimation) {
                        hidden(s, it) && b.transient(s.dc, it)
                    }
                    "abortTransient" -> s.hidingAnimation.clear()
                    "show", "hide" -> barOfWindow(selected.dc, receiver)?.let { bar ->
                        if (!writing.get() && request(selected, bar) != null) selected.originalWindows[requireNotNull(receiver)] = id == "show"
                        actualWindowMode(selected, bar)?.let { wanted -> if (wanted != (id == "show")) { skip = true; skipResult = false } }
                    }
                    "serverVisible", "clientVisible" -> {
                        val source = b.providerSource.get(receiver)
                        val bar = b.insets.bar(source)
                        if (bar != null) {
                            if (id == "serverVisible" && hidden(selected, bar)) {
                                val win = b.providerWindow.get(receiver)
                                if (barOfWindow(selected.dc, win) == bar)
                                    args[0] = b.available.invoke(win) == true
                            }
                            if (id == "clientVisible") when (effective(selected, bar)) {
                                SystemBarMode.SHOW -> args[0] = true
                                SystemBarMode.HIDE -> if (!transient(selected, bar)) args[0] = false
                                null -> Unit
                            }
                        } else if (id == "serverVisible" && b.insets.type(source) and (16 or 32) != 0) {
                            val win = b.providerWindow.get(receiver)
                            val owner = barOfWindow(selected.dc, win)
                            if (owner != null && hidden(selected, owner)) args[0] = b.available.invoke(win) == true
                        }
                    }
                    "updateTargets", "policyLayout" -> writing { syncWindows(selected) }
                    "barVisible" -> {
                        val bar = when (b.barWindowId!!.getInt(receiver)) { 1 -> SystemBar.STATUS; 2 -> SystemBar.NAVIGATION; else -> null }
                        if (bar != null) actualWindowMode(selected, bar)?.let { args[0] = it }
                    }
                    "keepDecor" -> if (hidden(selected, SystemBar.STATUS) || hidden(selected, SystemBar.NAVIGATION)) { skip = true; skipResult = false }
                    "removeDisplay" -> Unit // Retire only after Android successfully removed it.
                }
            } catch (failure: Throwable) { problem(selected, failure) }
            if (skip) return@synchronized skipResult
            val previous = legacyDisplay.get()
            if (id == "legacyLayout" || id == "legacyWindow") legacyDisplay.set(selected.dc)
            val scoped = SystemBarRestorations()
            try { if ((id == "layoutWindow" || id == "legacyWindow") && extend(selected)) {
                val attrs = b.windowAttrs.get(args[0]) as WindowManager.LayoutParams
                if (attrs.type in 1..1999) {
                    val safe = b.cutoutSafe.get(args[2]) as Rect; val savedSafe = Rect(safe)
                    scoped.remember { safe.set(savedSafe) }
                    safe.set(Int.MIN_VALUE, Int.MIN_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)
                    b.legacy?.let { legacy ->
                        val legacyCutout = legacy.cutout.get(args[2])
                        scoped.remember { legacy.cutout.set(args[2], legacyCutout) }
                        legacy.cutout.set(args[2], legacy.noCutout)
                    }
                }
            }
                if ((id.startsWith("legacy.") || id == "legacyStable") && b.legacy != null)
                    b.legacy.overrideSizes(requireNotNull(receiver), hidden(selected, SystemBar.STATUS), hidden(selected, SystemBar.NAVIGATION), scoped)
            } catch (failure: Throwable) { problem(selected, failure); scoped.restore()?.let { problem(selected, it) } }
            if (id.startsWith("legacy.") && extend(selected)) args.indices.forEach { index ->
                if (args[index]?.javaClass?.name == "android.view.DisplayCutout") args[index] = b.legacy?.noCutout
            }
            val result = try { chain.proceed(args) } finally {
                scoped.restore()?.let { failure ->
                    // Never replace Android's original exception with a cleanup exception.
                    try { selected.restorations.remember { scoped.restore()?.let { throw it } } }
                    catch (retention: Throwable) { failure.addSuppressed(retention) }
                    problem(selected, failure)
                }
                if (previous != null) legacyDisplay.set(previous) else legacyDisplay.remove() }
            try {
                return@synchronized when (id) {
                    "statusTarget", "navigationTarget" -> controlTarget(selected,
                        if (id == "statusTarget") SystemBar.STATUS else SystemBar.NAVIGATION, args, result)
                    "sourceFrame", "sourceServerFrame", "sourceVisibility", "providerPostLayout", "serverVisible", "clientVisible" -> {
                        adjustSource(selected, requireNotNull(receiver)); result
                    }
                    "layoutWindow" -> {
                        // This boundary precedes DisplayPolicy's gesture-host selection, including
                        // layouts where a nested frame/setter call did not dispatch a hook.
                        val win = args[0]
                        if (barOfWindow(selected.dc, win) != null) b.providers(selected.dc).forEach { provider ->
                            if (b.providerWindow.get(provider) === win) adjustSource(selected, provider)
                        }
                        result
                    }
                    "simulatedSource" -> result?.let { source ->
                        if (b.insets.bar(source)?.let { hidden(selected, it) } == true) b.insets.emptyCopy(source) else source }
                    "windowInsets" -> result?.let { if (nativeInsets.get() || barOfWindow(selected.dc, receiver) != null) it else
                        b.insets.adjust(it, hidden(selected, SystemBar.STATUS), hidden(selected, SystemBar.NAVIGATION), extend(selected)) }
                    "dispatchInsets" -> result?.let { if (nativeInsets.get() || barOfWindow(selected.dc, args[0]) != null) it else
                        b.insets.adjust(it, hidden(selected, SystemBar.STATUS), hidden(selected, SystemBar.NAVIGATION), extend(selected)) }
                    "metricsResult" -> result?.let { b.insets.adjust(it, hidden(selected, SystemBar.STATUS), hidden(selected, SystemBar.NAVIGATION), extend(selected)) }
                    "metricsInsets" -> { adjustMetrics(selected, args[1]); result }
                    "simulateDisplay" -> {
                        val state = if (args.size == 3) args[1] else b.frameInsets?.get(args[0])
                        adjustMetrics(selected, state)
                        if (b.legacy != null) adjustLegacyFrames(selected, args[0])
                        result
                    }
                    "postLayout", "policyLayout", "updateTargets", "showTransient", "hideTransient", "abortTransient", "animation" -> {
                        writing { syncWindows(selected) }; publishChanged(selected); result
                    }
                    "legacyStable" -> result // The scoped dimension override preserves physical cutout insets.
                    "legacyLayout" -> { adjustLegacyFrames(selected, args[0]); result }
                    "legacyFlags" -> legacyFlags(selected, result as Int, false)
                    "legacyUiFlags" -> legacyFlags(selected, result as Int, true)
                    "removeDisplay" -> { removedDisplay(selected); result }
                    else -> result
                }
            } catch (failure: Throwable) { problem(selected, failure); result }
        }
    }
    private fun removedDisplay(s: Slot) {
        val display = b.id(s.dc)
        requests.removeDisplay(display); s.retiring = true
        animationOwners = animationOwners.filter { it.slot !== s }
        // Android has detached this DisplayContent and its surfaces. Restore only our borrowed
        // Java values; invoking layout/configuration on a removed display is not a valid cleanup.
        val pending = s.restorations.restore()
        s.nativeTarget?.let { s.nativeRetirement = b.nativeTarget!!.close(it) }
        s.originalWindows.clear(); s.applied.clear(); s.targets.clear()
        try { cleanup {
            var failure = pending
            fun attempt(block: () -> Unit) { try { block() } catch (t: Throwable) {
                if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t)
            } }
            attempt { imeInstance?.configure(s.user, display, false)?.get(3, TimeUnit.SECONDS) }
            attempt { ui.release(s.user, display) }
            attempt { s.nativeRetirement?.get(3, TimeUnit.SECONDS) }
            if (failure == null) {
                synchronized(lock) { s.nativeTarget = null; s.nativeRetirement = null; slots.remove(display, s) }
                releaseUnusedHooks()
            } else synchronized(lock) { s.retirementFailure = failure }
        } } catch (failure: Throwable) { s.retirementFailure = failure }
    }
    private fun animationFrame(chain: XposedInterface.Chain): Any? {
        val binding = b.animation ?: return chain.proceed()
        val owners = animationOwners
        if (owners.isEmpty()) return chain.proceed()
        val receiver = chain.thisObject ?: return chain.proceed()
        val affected = try {
            val leashes = binding.leashes(receiver)
            owners.filter { owner -> leashes.any { binding.same(owner.leash, it) } }
        } catch (_: Throwable) {
            owners.forEach { it.frame.set(AnimationFrame(it.leash, null)) }
            emptyList()
        }
        if (affected.isEmpty()) return chain.proceed()
        affected.forEach { it.frame.set(AnimationFrame(it.leash, null)) }
        val result = chain.proceed() // Android owns animation and surfaces; no mutation or retry.
        try {
            val samples = affected.map { it to binding.visible(receiver, it.edge) }
            // A platform runner may hold its own monitor while invoking this hook. Never acquire
            // the WMS lock here: WMS takes that runner monitor while updating surface positions.
            // Retired owners are removed atomically from the published list; late frames can only
            // update their detached record, never a replacement provider or a new session.
            samples.forEach { (owner, visible) -> owner.frame.set(AnimationFrame(owner.leash, visible)) }
        } catch (_: Throwable) { /* The in-flight marker remains unknown, never a stale success. */ }
        return result
    }
    /** The controller calls notifyFinished on the WMS handler after its animation-thread frame. */
    private fun finishNativeHide(s: Slot) {
        val native = s.nativeTarget ?: return
        val binding = b.nativeTarget ?: return
        val animation = b.animation ?: return
        var changed = false
        s.hidingAnimation.toList().forEach { bar ->
            val owners = animationOwners.filter { it.slot === s && it.bar == bar }
            if (owners.isNotEmpty() && owners.all { owner ->
                    binding.stableController(native.controller, bar) { animation.same(owner.leash, it) } == false
                }) { s.hidingAnimation.remove(bar); changed = true }
        }
        if (changed) { writing { syncWindows(s) }; publishChanged(s) }
    }
    private fun adjustMetrics(s: Slot, state: Any?) {
        state ?: return
        b.insets.adjustInPlace(state, hidden(s, SystemBar.STATUS), hidden(s, SystemBar.NAVIGATION), extend(s))
    }
    private fun adjustLegacyFrames(s: Slot, frames: Any?) {
        frames ?: return
        for (bar in SystemBar.entries) if (hidden(s, bar)) b.window(s.dc, bar)?.let { win ->
            b.legacy?.adjust(frames, bar, b.frame.invoke(win) as Rect, extend(s))
        }
    }
    private fun legacyFlags(s: Slot, original: Int, visibility: Boolean): Int {
        var flags = original
        when (effective(s, SystemBar.STATUS)) {
            SystemBarMode.HIDE -> flags = if (visibility) (flags or 4096 or 1028) and 256.inv()
                else (flags or WindowManager.LayoutParams.FLAG_FULLSCREEN) and WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN.inv()
            SystemBarMode.SHOW -> flags = if (visibility) flags and 4.inv() else
                (flags and WindowManager.LayoutParams.FLAG_FULLSCREEN.inv()) or WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN
            null -> Unit
        }
        when (effective(s, SystemBar.NAVIGATION)) {
            SystemBarMode.HIDE -> if (visibility) flags = (flags or 4096 or 514) and 256.inv()
            SystemBarMode.SHOW -> if (visibility) flags = flags and 2.inv()
            null -> Unit
        }
        return flags
    }
    private fun controlTarget(s: Slot, bar: SystemBar, args: Array<Any?>, original: Any?): Any? {
        val policy = b.insetsPolicy(s.dc) ?: return original
        return when (effective(s, bar)) {
            SystemBarMode.SHOW -> b.showingTarget?.get(policy) ?: b.transientTarget?.get(policy)
            SystemBarMode.HIDE -> {
                val fake = b.fakeArgument && args.getOrNull(1) == true
                val type = if (b.insets.publicTypes) if (bar == SystemBar.STATUS) 1 else 2 else if (bar == SystemBar.STATUS) 0 else 1
                if (!fake && b.transient!!.invoke(policy, type) == true) b.transientTarget!!.get(policy)
                else b.hidingTarget?.get(policy) ?: requireNotNull(s.targets[bar]) { "系统栏隐藏目标尚未准备" }
            }
            null -> original
        }
    }
    private fun hiddenTarget(s: Slot, bar: SystemBar): Any {
        val controller = WeakReference(this)
        val ownedSlot = WeakReference(s)
        val display = b.id(s.dc)
        val selectedUser = s.user
        val type = requireNotNull(b.controlTarget)
        SystemBarTargetContract.check(type)
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, arguments ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.getOrNull(0)
                "toString" -> "HukoriHiddenBar($selectedUser/$display/$bar)"
                "isRequestedVisible", "getRequestedVisibility" -> false
                "getRequestedVisibleTypes", "getAnimatingTypes" -> 0
                "canShowTransient" -> true
                "notifyInsetsControlChanged" -> {
                    // A platform callback must retain its void contract even if our queue fails.
                    controller.get()?.let { owner -> ownedSlot.get()?.let { source ->
                        try { owner.applyHiddenLeashes(source, bar, proxy) }
                        catch (failure: Throwable) { synchronized(owner.lock) {
                            if (owner.slot(source.dc) === source && source.targets[bar] === proxy) owner.problem(source, failure)
                        } }
                    } }
                    null
                }
                "getWindow", "getWindowToken", "showInsets", "hideInsets", "setImeInputTargetRequestedVisibility", "setAnimatingTypes", "setInsetsDebugLogState", "dumpDebug" -> null
                else -> error("system_bar_control_method")
            }
        }
    }
    private fun applyHiddenLeashes(s: Slot, bar: SystemBar, target: Any) {
        synchronized(lock) {
            if (slot(s.dc) !== s || s.targets[bar] !== target) return
            if (!s.leashPending.add(bar)) return
        }
        val accepted = enqueue(onFailure = { failure -> synchronized(lock) {
            s.leashPending.remove(bar)
            if (slot(s.dc) === s && s.targets[bar] === target) problem(s, failure)
        } }) {
            synchronized(lock) {
                s.leashPending.remove(bar)
                if (slot(s.dc) !== s || s.targets[bar] !== target || b.display(manager, b.id(s.dc)) !== s.dc) return@synchronized
                s.nativeTarget?.let { native ->
                    if (native.closing) return@synchronized
                    updateAnimationOwners(s, b.providers(s.dc))
                    val controls = b.providers(s.dc).mapNotNull { provider ->
                        val owner = b.target(provider)
                        if (s.targets.values.none { it === owner }) null else b.getControl!!.invoke(provider, owner)
                    }
                    b.nativeTarget!!.controls(native, b.raw(s.dc), controls)
                    finishNativeHide(s)
                    return@synchronized
                }
                val transaction = b.pendingTransaction!!.invoke(s.dc)
                b.providers(s.dc).forEach { provider ->
                    if (b.insets.bar(b.providerSource.get(provider)) != bar || b.providerControlTarget!!.get(provider) !== target) return@forEach
                    val control = b.getControl!!.invoke(provider, target) ?: return@forEach
                    val leash = b.getLeash!!.invoke(control) ?: return@forEach
                    b.transactionAlpha!!.invoke(transaction, leash, 0f)
                    b.transactionHide!!.invoke(transaction, leash)
                    b.setClientVisible.invoke(provider, false)
                }
                b.scheduleAnimation!!.invoke(s.dc)
            }
        }
        if (!accepted) synchronized(lock) { s.leashPending.remove(bar) }
    }
    private fun enqueue(onFailure: (Throwable) -> Unit = { failure -> synchronized(lock) {
        slots.values.filter { !it.retiring }.forEach { problem(it, failure) }
    } }, work: () -> Unit): Boolean {
        if (closed || closing) return false
        try {
            tasks.submit(work).future.whenComplete { _, failure -> if (failure != null) onFailure(failure) }
            return true
        } catch (failure: RejectedExecutionException) { onFailure(failure); return false }
    }
    /** Invalidate immediately; the BARS owner schedules reset after in-flight preparations. */
    fun invalidate() { epoch.incrementAndGet() }
    fun reset() { epoch.incrementAndGet(); releaseAll(); releaseUnusedHooks() }
    private fun releaseAll() {
        check(Looper.myLooper() !== handler.looper) { "系统栏释放必须由独立 BARS 通道完成" }
        val current = restoringSlots ?: synchronized(lock) { slots.values.toList().also {
            requests.clear(); animationOwners = emptyList(); it.forEach { slot -> slot.retiring = true }
        } }.also { restoringSlots = it }
        val action = {
            synchronized(lock) {
                current.forEach { s ->
                    var error: Throwable? = null
                    fun attempt(work: () -> Unit) { try { work() } catch (t: Throwable) {
                        if (error == null) error = t else if (error !== t) error!!.addSuppressed(t)
                    } }
                    attempt { s.restorations.restore()?.let { throw it } }
                    writing {
                        s.originalWindows.entries.toList().forEach { (win, visible) -> attempt {
                            if (b.attached(win)) b.windowVisibility(win, visible)
                            s.originalWindows.remove(win); s.applied.remove(win)
                        } }
                        if (b.display(manager, b.id(s.dc)) === s.dc) {
                            attempt { refreshPolicy(s) }
                            attempt { b.providers(s.dc).forEach { provider -> attempt { b.providerPostLayout.invoke(provider) } } }
                            attempt { invalidateGeometry(s) }
                        }
                        s.nativeTarget?.let { native -> attempt {
                            s.nativeRetirement = b.nativeTarget!!.close(native)
                        } }
                    }
                    s.retirementFailure = error
                }
            }
        }
        var failure: Throwable? = null
        fun record(t: Throwable) { if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t) }
        try {
            if (Looper.myLooper() === handler.looper) action() else {
                val task = restoreTask ?: tasks.submit(action).also { restoreTask = it }
                try { task.future.get(3, TimeUnit.SECONDS) }
                catch (t: Throwable) { if (task.future.isCompletedExceptionally) restoreTask = null; throw t }
            }
        } catch (t: Throwable) { record(t) }
        val windowsFinished = failure == null
        current.forEach { s ->
            var released = windowsFinished
            s.retirementFailure?.let { record(it); released = false }
            try { s.nativeRetirement?.get(3, TimeUnit.SECONDS) } catch (t: Throwable) { record(t); released = false }
            if (imeInstance != null) try { ime.configure(s.user, b.id(s.dc), false).get(3, TimeUnit.SECONDS) }
                catch (t: Throwable) { record(t); released = false }
            try { ui.release(s.user, b.id(s.dc)) } catch (t: Throwable) { record(t); released = false }
            if (released) synchronized(lock) { s.nativeTarget = null; s.nativeRetirement = null; slots.remove(b.id(s.dc), s) }
        }
        if (windowsFinished) { restoreTask = null; restoringSlots = null }
        failure?.let { throw it }
    }
    override fun close() {
        closing = true
        epoch.incrementAndGet()
        var error: Throwable? = null
        fun attempt(work: () -> Unit) { try { work() } catch (t: Throwable) {
            if (error == null) error = t else if (error !== t) error!!.addSuppressed(t)
        } }
        if (!closed) attempt { releaseAll(); closed = true }
        hooksReady = false
        hooks.toList().asReversed().forEach { hook -> attempt { hook.close(); hooks.remove(hook) } }
        if (imeInstance != null) attempt { ime.close(); imeInstance = null }
        if (closed) attempt { tasks.close(); check(tasks.awaitClosed(2000)) { "系统栏回调尚未退出" } }
        error?.let { throw it }
    }
}
