package com.hewei.hukori.hook

import android.content.Context
import android.service.notification.StatusBarNotification
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

/** Module-owned rules; node disposal deliberately does not release a hide operation. */
internal class NotificationHideService(private val context: Context, private val loader: ClassLoader,
    persistence: NotificationHidePersistence, bootId: String, private val user: () -> Int,
    private val ui: NotificationPanelConnection, private val dispatch: (() -> Unit) -> Unit,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
    private val bind: () -> NotificationHideAccess = { NotificationHideBindings.create(loader, context) },
    private val queueFor: (NotificationHideAccess) -> SystemBarTasks = { b -> SystemBarTasks({ b.handler.post(it) }, { b.handler.removeCallbacks(it) }, 2048) },
) : AutoCloseable {
    private val runtime = NotificationHidingRuntime(persistence, bootId)
    private var binding: NotificationHideAccess? = null
    private var tasks: SystemBarTasks? = null
    @Volatile private var releasePending = false
    private var failedBinding: AutoCloseable? = null
    private val hooks = ArrayList<AutoCloseable>()
    @Volatile private var callbackOwner: NotificationCallbackOwner? = null
    private val retirementQueued = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var ready = false
    @Volatile private var closed = false
    private val callbackFailure = AtomicReference<String?>()
    private class Replay(val user: Int, val record: Any, val info: Any, val key: String, val postTime: Long, val token: String) {
        @Volatile var delivered = false
        @Volatile var safe = true
    }
    private val replayPrefix = java.util.UUID.randomUUID().toString() + ":"
    private val pending = ConcurrentHashMap<String, Replay>()
    private val replayCleanup = ConcurrentHashMap.newKeySet<String>()
    private val scope = ThreadLocal<Replay>()
    // Cache owns only scalar match results, with weak SBN identity and the immutable rule generation.
    private class Cached(val snapshot: NotificationHideSnapshot, val user: Int, val decision: NotificationHideDecision)
    private val ledger = NotificationHideLedger()
    private val concealed = ConcurrentHashMap.newKeySet<String>()
    private val cache = java.util.WeakHashMap<StatusBarNotification, Cached>()
    private fun data(sbn: StatusBarNotification, selected: Int, snapshot: NotificationHideSnapshot): HiddenNotificationData {
        val extras = sbn.notification.extras
        fun text(key: String): String? = extras?.getCharSequence(key)?.let {
            require(it.length <= NotificationHiding.MAX_TEXT) { "通知文本超过匹配长度上限" }; it.toString()
        }
        return HiddenNotificationData(if (sbn.userId == -1) selected else sbn.userId, sbn.key, sbn.packageName,
            sbn.id, sbn.tag, sbn.notification.channelId,
            if (snapshot.needsTitle) text("android.title").orEmpty() else "",
            if (snapshot.needsText) text("android.bigText") ?: text("android.text").orEmpty() else "")
    }
    private fun decision(sbn: StatusBarNotification, snapshot: NotificationHideSnapshot = runtime.snapshot): NotificationHideDecision {
        val selected = user()
        if (sbn.userId != -1 && sbn.userId != selected) return NotificationHideDecision()
        synchronized(cache) { cache[sbn]?.takeIf { it.snapshot === snapshot && it.user == selected }?.let { return it.decision } }
        val result = ledger.decide(data(sbn, selected, snapshot), snapshot)
        synchronized(cache) { if (cache.size >= 2048) cache.clear(); cache[sbn] = Cached(snapshot, selected, result) }
        return result
    }
    private fun prepare(silence: Boolean) {
        check(!closed)
        if (ready) { if (silence) check(binding?.supportsSilence == true) { "通知静音决策尚未匹配" }; return }
        // An incomplete preparation has no published callbacks. Durable rules still exist,
        // so the no-rules retirement gate cannot be used to recover its retained resources.
        if (releasePending || hooks.isNotEmpty()) releaseResources()
        check(hooks.isEmpty()) { "通知隐藏旧 Hook 尚未退出" }
        val b = binding ?: try { bind().also { binding = it } }
        catch (failure: ControlBindingFailure) {
            // Construction happens during execute/resume, outside the controller's bind gate.
            // Keep the partial owner here until an explicit recovery really releases it.
            failedBinding = failure.retained; releasePending = true; throw failure
        }
        if (silence && !b.supportsSilence) throw CapabilityUnavailable("通知声音与振动抑制接口尚未匹配")
        val queue = tasks ?: queueFor(b).also { tasks = it }
        val owner = NotificationCallbackOwner(::queueRetirement).also { callbackOwner = it }
        try {
            b.hooks.forEach { (id, method) -> hooks += install(method, "hukori.notification.hide.$id", XposedInterface.Hooker { chain ->
                if (closed || !ready || !owner.enter()) return@Hooker chain.proceed()
                try { NotificationHookCall { chain.proceed() }.run({ failure ->
                    if (id == "trim") scope.get()?.safe = false
                    callbackFailure.compareAndSet(null, "通知 $id 回调未完成：${failure.message?.take(256)}")
                }) { call -> when (id) {
                    "services" -> scope.get()?.takeIf { chain.thisObject === b.listeners }?.let { listOf(it.info) } ?: call.proceed()
                    "visible" -> {
                        val original = call.proceed()
                        if (original != true) original else {
                            val sbn = chain.args[0] as StatusBarNotification; val info = chain.args.last()!!
                            if (!b.systemUi(info)) original else safeDecision(sbn)?.let {
                                if (it.hidden) hideExisting(sbn.key, info)
                                !it.hidden
                            } ?: original
                        }
                    }
                    "mute" -> {
                        val original = call.proceed()
                        val alreadyMuted = original == true || original is Int && original != 0
                        if (alreadyMuted || safeDecision(b.sbn(chain.args[0]!!))?.silent != true) original
                        else if (original is Boolean) true else 128 // native shouldPostSilently reason, sample/ABI checked
                    }
                    "trim" -> {
                        val replay = scope.get()
                        if (replay != null && chain.args[0] === replay.info) call.failSyntheticPreparation()
                        val original = call.proceed() as StatusBarNotification
                        if (replay == null || chain.args[0] !== replay.info) original else original.clone().also {
                            // Only the delivered clone changes. Native NMS records and other listeners remain intact.
                            it.notification.extras.putString(NotificationPanelHost.REPLAY_EXTRA, replay.token)
                            it.notification.fullScreenIntent = null
                            b.sanitizeBubble(it)
                        }
                    }
                    "posted" -> {
                        val sbn = chain.args[1] as StatusBarNotification
                        val marker = sbn.notification.extras?.getString(NotificationPanelHost.REPLAY_EXTRA)
                        val replay = marker?.let(pending::get)
                        if (marker == null || !marker.startsWith(replayPrefix) || !b.systemUi(chain.args[0]!!)) {
                            if (b.systemUi(chain.args[0]!!) && safeDecision(sbn)?.hidden == true) { hideExisting(sbn.key, chain.args[0]!!); null }
                            else {
                                val result = call.proceed()
                                // A native update can win the race with our prepared replay. Its
                                // successful submission ends our knowledge that this row is hidden.
                                if (b.systemUi(chain.args[0]!!)) concealed.remove(sbn.key)
                                result
                            }
                        }
                        else if (replay == null) { call.suppressSyntheticOnFailure(); null }
                        else {
                            call.suppressSyntheticOnFailure()
                            try {
                                val valid = synchronized(b.lock) { replay.safe && replay.user == user() && b.records()[replay.key] === replay.record &&
                                    chain.args[0] === replay.info && !decision(b.sbn(replay.record)).hidden && b.targets().any { it === replay.info } }
                                if (valid) { val result = call.proceed(); replay.delivered = true; concealed.remove(sbn.key); result } else null
                            } finally { pending.remove(marker); if (!replay.delivered) cleanupReplay(marker) }
                        }
                    }
                    "removeRecord" -> {
                        val key = b.sbn(chain.args[0]!!).key
                        val result = call.proceed()
                        if (result == true) { ledger.remove(key); concealed.remove(key); synchronized(cache) { cache.clear() } }
                        if (result == true) pending.values.filter { it.key == key }.forEach { r -> pending.remove(r.token); cleanupReplay(r.token) }
                        result
                    }
                    "listenerAdded" -> {
                        val result = call.proceed()
                        if (b.systemUi(chain.args[0]!!)) try { concealed.clear(); dispatch { if (!closed) resume(user()) } }
                        catch (t: Exception) { callbackFailure.set("监听器重连同步未排入：${t.message?.take(256)}") }
                        result
                    }
                    else -> call.proceed()
                }
                } } finally { owner.leave() }
            }) }
            check(queue.idle); ready = true
        } catch (t: Throwable) {
            releasePending = true
            try { releaseResources() } catch (cleanup: Throwable) { t.addSuppressed(cleanup) }
            throw t
        }
    }
    private fun hideExisting(key: String, info: Any) {
        if (!concealed.add(key)) return
        val b = binding ?: return
        try { requireNotNull(tasks).submit {
            val payload = synchronized(b.lock) {
                val current = b.records()[key]
                if (current == null || b.targets().none { it === info } || !decision(b.sbn(current)).hidden) null
                else b.lightClone(b.sbn(current)) to b.ranking(info)
            }
            if (payload == null) concealed.remove(key)
            else b.remove(info, payload.first, payload.second)
        }.future.whenComplete { _, failure -> if (failure != null) {
            concealed.remove(key); callbackFailure.set("已有通知隐藏未确认：${failure.message?.take(256)}")
        } } } catch (t: Exception) { concealed.remove(key); callbackFailure.set("通知隐藏队列不可用：${t.message?.take(256)}") }
    }
    private fun safeDecision(sbn: StatusBarNotification): NotificationHideDecision? = try { decision(sbn) }
        catch (t: Exception) {
            callbackFailure.compareAndSet(null, "部分通知未能匹配：${t.message?.take(256)}")
            ledger.retained(if (sbn.userId == -1) user() else sbn.userId, sbn.key, runtime.snapshot)
        }
    private fun cleanupReplay(token: String) {
        replayCleanup.add(token)
        try { dispatch { runCatching {
            if (ui.ready) { ui.cancelReplay(token); replayCleanup.remove(token); releaseUnused() }
        }.onFailure { callbackFailure.set("通知回放清理未确认：${it.message?.take(256)}") } } }
        catch (t: Exception) { callbackFailure.set("通知回放清理未排入：${t.message?.take(256)}") }
    }
    fun list(selected: Int): NotificationHideListing {
        val value = runtime.list(selected, ready)
        return value.copy(failure = callbackFailure.get() ?: value.failure)
    }
    fun update(selected: Int, plan: SystemControlPlan, token: RunToken): Any {
        check(selected == user() && !closed)
        callbackFailure.set(null)
        return try { runtime.update(selected, plan, token, {
            prepare(plan.text("alerting") == "SILENCE" || runtime.snapshot.rules.any { it.silence })
            check(ui.ready) { "SystemUI 通知回放通道尚未就绪" }
            val b = requireNotNull(binding)
            synchronized(b.lock) { check(b.targets().size == 1) { "SystemUI 通知监听器尚未连接" } }
            // Before a durable mutation, verify restoration can suppress repeated visual alerts.
            val probe = java.util.UUID.randomUUID().toString()
            ui.prepareReplay(selected, "hukori:preparation", 0, probe); ui.cancelReplay(probe)
            check(selected == user() && !closed) { "通知用户已切换" }
        }) { before, after -> reconcile(selected, before, after) }
        } finally { queueRetirement() }
    }
    fun restore(selected: Int, id: String, all: Boolean, token: RunToken): Any = update(selected,
        NotificationHiding.parse(ScriptNode(provider = NotificationHiding.RESTORE, configuration = mapOf(
            "restoreScope" to kotlinx.serialization.json.JsonPrimitive(if (all) "ALL" else "ID"),
            "hideId" to kotlinx.serialization.json.JsonPrimitive(id))), false), token)
    fun resume(selected: Int) {
        if (ui.ready) replayCleanup.toList().forEach { ui.cancelReplay(it); replayCleanup.remove(it) }
        runtime.unloadOtherUsers(selected); runtime.load(selected)
        if (runtime.snapshot.rules.isEmpty() && concealed.isEmpty()) { releaseUnused(); return }
        prepare(runtime.snapshot.rules.any { it.silence })
        runtime.reconcile(selected) { next -> reconcile(selected, NotificationHideSnapshot(), next) }
    }
    private fun reconcile(selected: Int, before: NotificationHideSnapshot, after: NotificationHideSnapshot) {
        val b = requireNotNull(binding); val queue = requireNotNull(tasks)
        data class Change(val record: Any, val key: String, val hide: Boolean, val postTime: Long)
        val changes = synchronized(b.lock) {
            check(b.records().size <= 2048) { "当前通知超过同步上限，规则已生效但现有显示未确认" }
            b.records().values.filterNotNull().mapNotNull { record ->
                val sbn = b.sbn(record)
                if (sbn.userId != selected && sbn.userId != -1) null else {
                    // Prior hiding is an identity fact; restoring must not parse obsolete text filters.
                    val was = concealed.contains(sbn.key) || ledger.retained(selected, sbn.key, before).hidden
                    val now = try { ledger.decide(data(sbn, selected, after), after).hidden }
                    catch (failure: Exception) {
                        callbackFailure.compareAndSet(null, "部分通知未能匹配：${failure.message?.take(256)}")
                        ledger.retained(selected, sbn.key, after).hidden
                    }
                    if (now || was) Change(record, sbn.key, now, sbn.postTime) else null
                }
            }
        }
        // SystemUI identity and preparation happen outside mNotificationLock.
        val targets = synchronized(b.lock) { b.targets() }
        check(targets.isNotEmpty()) { "SystemUI 通知监听器尚未连接" }
        val posted = ArrayList<SystemBarTasks.Task<Unit>>()
        try {
            changes.forEach { change -> targets.forEach { info ->
                val replay = if (change.hide) null else Replay(selected, change.record, info, change.key, change.postTime, replayPrefix + java.util.UUID.randomUUID().toString())
                if (replay != null) {
                    check(pending.size + replayCleanup.size < 2048); ui.prepareReplay(selected, replay.key, replay.postTime, replay.token)
                    pending[replay.token] = replay
                }
                try {
                    posted += queue.submit {
                        if (closed || selected != user()) { replay?.let { pending.remove(it.token); cleanupReplay(it.token) }; return@submit }
                        val calls: List<Runnable> = synchronized(b.lock) {
                            val current = b.records()[change.key]
                            if (current == null || current !== change.record || b.targets().none { it === info }) {
                                replay?.let { pending.remove(it.token); cleanupReplay(it.token) }; return@synchronized emptyList()
                            }
                            val sbn = b.sbn(current)
                            if (change.hide) {
                                if (!decision(sbn).hidden) return@synchronized emptyList()
                                concealed.add(sbn.key)
                                val clone = b.lightClone(sbn); val ranking = b.ranking(info)
                                listOf(Runnable { b.remove(info, clone, ranking) })
                            } else {
                                if (decision(sbn).hidden) { replay?.let { pending.remove(it.token); cleanupReplay(it.token) }; return@synchronized emptyList() }
                                scope.set(requireNotNull(replay))
                                try {
                                    b.prepare(current)
                                } finally { scope.remove() }
                            }
                        }
                        // Native handler ordering; outbound listener Binder calls never hold mNotificationLock.
                        calls.forEach(Runnable::run)
                        if (replay != null) queue.submit {
                            if (pending.remove(replay.token) != null) {
                                cleanupReplay(replay.token)
                                callbackFailure.set("系统未投递通知恢复，显示状态尚未确认")
                            }
                        }
                    }.also { task -> task.future.whenComplete { _, failure ->
                        // Cancellation can remove a queued task before its body executes.
                        if (failure != null && replay != null && pending.remove(replay.token) != null) cleanupReplay(replay.token)
                    } }
                } catch (t: Throwable) { replay?.let { pending.remove(it.token); cleanupReplay(it.token) }; throw t }
            } }
            posted.forEach { it.future.get(5, TimeUnit.SECONDS) }
        } finally { posted.forEach { it.cancelQueued() } }
        callbackFailure.get()?.let { throw CapabilityUnavailable(it) }
    }
    private fun unused() = runtime.snapshot.rules.isEmpty() && pending.isEmpty() && replayCleanup.isEmpty() && concealed.isEmpty()
    private fun queueRetirement() {
        if (closed || !unused() || !retirementQueued.compareAndSet(false, true)) return
        try { dispatch {
            retirementQueued.set(false)
            if (!closed) runCatching { releaseUnused() }.onFailure {
                callbackFailure.set("通知隐藏资源释放未完成：${it.message?.take(256)}")
            }
        } } catch (t: Exception) {
            retirementQueued.set(false)
            callbackFailure.set("通知隐藏资源释放未排入：${t.message?.take(256)}")
        }
    }
    // Runs on the control lane. An admitted callback finishes before its generation is unhooked;
    // the borrowed NMS queue must also report physical exit before the binding can be released.
    private fun releaseUnused() {
        if (!unused() || callbackOwner?.stopIfIdle() == false) return
        releaseResources()
    }
    private fun releaseResources() {
        releasePending = true
        check(callbackOwner?.stopIfIdle() != false) { "通知隐藏 Hook 回调尚未退出" }
        ready = false
        tasks?.close()
        check(tasks?.awaitClosed(5000) != false) { "通知隐藏工作尚未退出" }
        closeHooks()
        binding?.close(); binding = null
        failedBinding?.close(); failedBinding = null
        tasks = null; callbackOwner = null
        synchronized(cache) { cache.clear() }; ledger.clear(); releasePending = false
    }
    // Matching an active identity is stronger than matching its latest text. Do not discard that
    // ownership in a hot reload. NMS process death/reboot ends those native identities naturally.
    val idle get() = !releasePending && callbackOwner?.idle != false && tasks?.idle != false && pending.isEmpty() && replayCleanup.isEmpty() && ledger.size == 0 && concealed.isEmpty()
    private fun closeHooks(original: Throwable? = null) {
        var failure = original
        hooks.toList().asReversed().forEach { h -> try { h.close(); hooks.remove(h) } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
        if (original == null) failure?.let { throw it }
    }
    override fun close() {
        releasePending = true; closed = true; ready = false
        check(callbackOwner?.stopIfIdle() != false) { "通知隐藏 Hook 回调尚未退出" }
        tasks?.close()
        check(tasks?.awaitClosed(5000) != false) { "通知隐藏回调尚未退出" }
        closeHooks()
        (pending.keys + replayCleanup).toSet().forEach {
            if (ui.ready) ui.cancelReplay(it)
            pending.remove(it); replayCleanup.remove(it)
        }
        binding?.close(); binding = null
        failedBinding?.close(); failedBinding = null
        tasks = null; callbackOwner = null
        synchronized(cache) { cache.clear() }; ledger.clear(); concealed.clear(); releasePending = false
    }
    fun awaitClosed(timeout: Long) = closed && !releasePending && binding == null && failedBinding == null && hooks.isEmpty() && tasks?.awaitClosed(timeout) != false && pending.isEmpty() && replayCleanup.isEmpty()
}
