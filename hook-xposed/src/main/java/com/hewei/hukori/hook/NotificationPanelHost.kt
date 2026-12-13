package com.hewei.hukori.hook

import android.content.Context
import android.os.*
import android.service.notification.StatusBarNotification
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.ipc.IHukoriPanelHost
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.*

/** Authenticated endpoint; preparation never scans DEX on SystemUI's main thread. */
internal class NotificationPanelHost(private val context: Context, private val loader: ClassLoader,
    private val gate: GenerationGate, private val retirementTasks: SystemBarTasks,
    private val networkRead: () -> ((Int) -> Any?),
    private val sensorRead: () -> ((Int, Int) -> Boolean),
    private val colorRead: () -> ((Int, Boolean) -> Boolean),
    private val mobileRead: () -> ((Int) -> IntArray),
    private val subscriptionRead: () -> ((Int) -> Int),
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
) : IHukoriPanelHost.Stub(), AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val tasks = SystemBarTasks({ main.post(it) }, { main.removeCallbacks(it) })
    private val bindings by lazy { NotificationPanelBindings(loader, context) }
    private val tileWork = QuickSettingsTileWork(retain = {
        check(gate.enter()) { "runtime_reloading" }
        AutoCloseable { gate.leave() }
    })
    private val tileBindings = lazy { QuickSettingsTileBindings(loader, context, tileWork, ::currentUser, retain = {
        check(gate.enter()) { "runtime_reloading" }
        AutoCloseable { gate.leave() }
    }, networkRead = networkRead, sensorRead = sensorRead, colorRead = colorRead, mobileRead = mobileRead, subscriptionRead = subscriptionRead,
        installClick = install, dispatchClick = { work -> retirementTasks.submit(work); Unit },
        validateClickTarget = { work -> onMain(work) }) }
    private val tiles get() = tileBindings.value
    private val session = java.security.SecureRandom().nextLong().ushr(1).coerceAtLeast(1)
    private var sequence = 0L
    @Volatile private var closed = false
    private val replayLock = Any()
    private val preparationLock = Any()
    private data class Replay(val user: Int, val key: String, val posted: Long, var delivered: Boolean = false)
    private val replays = LinkedHashMap<String, Replay>()
    private val hooks = ArrayList<AutoCloseable>()
    @Volatile private var replayReady = false
    @Volatile private var callbackOwner: NotificationCallbackOwner? = null
    private val retirementQueued = java.util.concurrent.atomic.AtomicBoolean()
    private val callbackFailure = java.util.concurrent.atomic.AtomicReference<String?>()
    private fun caller() { check(Binder.getCallingUid() == Process.SYSTEM_UID && !closed) { "panel_caller" } }
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() === main.looper) return block()
        val task = tasks.submit { check(!closed); block() }
        return try { task.future.get(5, TimeUnit.SECONDS) } catch (t: ExecutionException) { throw (t.cause ?: t) }
        finally { task.cancelQueued() }
    }
    private fun currentUser(user: Int) {
        require(user >= 0)
        val actual = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null) as Int
        check(actual == user) { "面板用户已切换" }
    }
    override fun read(userId: Int): String = gate.withLease {
        caller(); currentUser(userId)
        val b = bindings
        onMain { currentUser(userId); Wire.json.encodeToString(b.read(b.discover(), userId, session, ++sequence)) }
    }
    override fun control(userId: Int, provider: String, session: Long): String = gate.withLease {
        caller(); currentUser(userId); require(provider in NotificationPanels.actions && session == this.session)
        val b = bindings; val identity = Binder.clearCallingIdentity()
        try { onMain {
            currentUser(userId)
            val targets = b.discover(); val before = b.read(targets, userId, session, ++sequence)
            if (before.value(provider) == NotificationPanels.opened(provider))
                return@onMain Wire.json.encodeToString(NotificationPanelReply("CONFIRMED", before))
            b.control(targets, provider, before)
            val after = b.read(targets, userId, session, ++sequence)
            Wire.json.encodeToString(NotificationPanelReply(if (after.value(provider) == NotificationPanels.opened(provider)) "CONFIRMED" else "SUBMITTED", after))
        } } finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun readTile(userId: Int, tileSpec: String): Int = QuickSettingsTileRpc.serve {
        gate.withLease {
            caller(); currentUser(userId); val b = tiles
            val request = onMain { currentUser(userId); b.prepareRead(userId, tileSpec) }
            if (request.validate == null) return@withLease request.evaluate()
            check(Looper.myLooper() !== main.looper) { "磁贴按需读取需要后台调用" }
            val identity = Binder.clearCallingIdentity()
            try {
                val value = request.evaluate()
                onMain { currentUser(userId); request.validate.invoke(); value }
            } finally { Binder.restoreCallingIdentity(identity) }
        }
    }
    override fun clickTile(userId: Int, tileSpec: String): Unit = QuickSettingsTileRpc.serve {
        gate.withLease {
            caller(); currentUser(userId); val b = tiles; b.prepareClickBindings(); val identity = Binder.clearCallingIdentity()
            try {
                val queued = onMain {
                    currentUser(userId)
                    b.prepareClick(userId, tileSpec).let { request ->
                        if (request.worker) request else { request.execute(); null }
                    }
                }
                if (queued != null) {
                    check(Looper.myLooper() !== main.looper) { "磁贴按需点击需要后台调用" }
                    queued.execute()
                }
            } finally { Binder.restoreCallingIdentity(identity) }
        }
    }
    private fun prepareSuppression() = synchronized(preparationLock) {
        if (replayReady) return@synchronized
        if (hooks.isNotEmpty()) releaseUnusedSuppression()
        check(hooks.isEmpty()) { "通知回放旧 Hook 尚未释放" }
        val m = SystemBarMembers(loader)
        val entry = "com.android.systemui.statusbar.notification.collection.NotificationEntry"
        val sbn = m.optionalField(entry, "mSbn") ?: m.field(entry, "notification")
        check(StatusBarNotification::class.java.isAssignableFrom(sbn.type)) { "通知条目对象类型不匹配" }
        m.hook("visual", m.method(entry, "shouldSuppressVisualEffect", "boolean", "int"))
        val listener = if (m.optionalType("com.android.systemui.statusbar.notification.MiuiNotificationListener") != null)
            "com.android.systemui.statusbar.notification.MiuiNotificationListener" else "com.android.systemui.statusbar.NotificationListener"
        m.hook("updated", m.method(listener, "onNotificationPosted", "void", "android.service.notification.StatusBarNotification",
            "android.service.notification.NotificationListenerService\$RankingMap"))
        m.hook("removed", m.method(listener, "onNotificationRemoved", "void", "android.service.notification.StatusBarNotification",
            "android.service.notification.NotificationListenerService\$RankingMap", "int"))
        val verified = m.verifyHooks()
        val owner = NotificationCallbackOwner(::queueSuppressionRetirement).also { callbackOwner = it }
        try {
            hooks += install(verified.getValue("visual"), "hukori.notification.replay.visual", suppressionHook(owner) { chain ->
                NotificationHookCall { chain.proceed() }.run({ failure ->
                    callbackFailure.compareAndSet(null, "通知回放回调异常：${failure.message?.take(256)}")
                }) { call ->
                val original = call.proceed()
                val value = sbn.get(chain.thisObject) as? StatusBarNotification
                val effect = chain.args[0] as Int
                // Never suppress NOTIFICATION_LIST / STATUS_BAR / BADGE: the restored row must be visible.
                val transientEffect = effect != 0 && effect and (4 or 16 or 128).inv() == 0
                if (original == true || transientEffect && value != null && isReplay(value)) true else original
                }
            })
            hooks += install(verified.getValue("updated"), "hukori.notification.replay.updated", suppressionHook(owner) { chain ->
                NotificationHookCall { chain.proceed() }.run({ failure ->
                    callbackFailure.compareAndSet(null, "通知回放回调异常：${failure.message?.take(256)}")
                }) { call ->
                val value = chain.args[0] as? StatusBarNotification
                if (value != null) synchronized(replayLock) {
                    val keep = value.notification.extras?.getString(REPLAY_EXTRA)
                    replays.entries.removeAll { it.key != keep && it.value.key == value.key && it.value.delivered }
                    replays[keep]?.takeIf { it.key == value.key && it.posted == value.postTime }?.delivered = true
                }
                call.proceed()
                }
            })
            hooks += install(verified.getValue("removed"), "hukori.notification.replay.removed", suppressionHook(owner) { chain ->
                NotificationHookCall { chain.proceed() }.run({ failure ->
                    callbackFailure.compareAndSet(null, "通知回放回调异常：${failure.message?.take(256)}")
                }) { call ->
                val value = chain.args[0] as? StatusBarNotification
                if (value != null) synchronized(replayLock) { replays.entries.removeAll { it.value.key == value.key && it.value.delivered } }
                call.proceed()
                }
            })
            replayReady = true
        } catch (t: Throwable) { releaseHooks(t); throw t }
    }
    private fun suppressionHook(owner: NotificationCallbackOwner, body: (XposedInterface.Chain) -> Any?) =
        XposedInterface.Hooker { chain ->
            if (closed || !replayReady || !owner.enter()) chain.proceed()
            else try { body(chain) } finally { owner.leave() }
        }
    private fun queueSuppressionRetirement() {
        if (closed || synchronized(replayLock) { replays.isNotEmpty() } || !retirementQueued.compareAndSet(false, true)) return
        try { retirementTasks.submit {
            retirementQueued.set(false)
            if (!closed && gate.enter()) try {
                synchronized(preparationLock) { releaseUnusedSuppression() }
            } finally { gate.leave() }
        }.future.whenComplete { _, failure ->
            if (failure != null) {
                retirementQueued.set(false)
                if (!closed) callbackFailure.set("通知回放资源释放未完成：${failure.message?.take(256)}")
            }
        } } catch (t: Exception) {
            retirementQueued.set(false); callbackFailure.set("通知回放资源释放未排入：${t.message?.take(256)}")
        }
    }
    private fun releaseUnusedSuppression() {
        if (synchronized(replayLock) { replays.isNotEmpty() } || callbackOwner?.stopIfIdle() == false) return
        replayReady = false
        releaseHooks()
        callbackOwner = null; callbackFailure.set(null)
    }
    private fun isReplay(sbn: StatusBarNotification): Boolean {
        val token = sbn.notification.extras?.getString(REPLAY_EXTRA) ?: return false
        return synchronized(replayLock) { replays[token]?.let { it.key == sbn.key && it.posted == sbn.postTime &&
            (it.user == sbn.userId || sbn.userId == -1) } == true }
    }
    override fun prepareReplay(userId: Int, key: String, postTime: Long, token: String) = gate.withLease {
        caller(); currentUser(userId); require(key.length in 1..4096 && token.length in 32..128)
        synchronized(preparationLock) {
            prepareSuppression()
            check(callbackFailure.get() == null) { callbackFailure.get().orEmpty() }
            synchronized(replayLock) {
                check(replays.size < 2048 || token in replays) { "通知回放标识达到上限" }
                replays[token] = Replay(userId, key, postTime)
            }
        }
    }
    override fun cancelReplay(token: String) = gate.withLease {
        caller(); synchronized(replayLock) { replays.remove(token) }; queueSuppressionRetirement()
    }
    private fun releaseHooks(original: Throwable? = null) {
        var failure = original
        hooks.toList().asReversed().forEach { h -> try { h.close(); hooks.remove(h) } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
        if (original == null) failure?.let { throw it }
    }
    // A restored entry can be ranked again while it retains the replay marker. Its suppression
    // belongs to this generation until the native entry is updated/removed; never lose it on reload.
    val idle get() = tasks.idle && tileWork.idle && (!tileBindings.isInitialized() || tiles.idle) && retirementTasks.idle && callbackOwner?.idle != false && synchronized(replayLock) { replays.isEmpty() }
    // A failed unhook retains this owner, its token state and the failure for the module's retry.
    override fun close() {
        closed = true; tasks.close(); tileWork.close(); if (tileBindings.isInitialized()) tiles.close()
        synchronized(preparationLock) {
            check(callbackOwner?.stopIfIdle() != false) { "通知回放 Hook 回调尚未退出" }
            releaseHooks(); replayReady = false; callbackOwner = null
        }
        synchronized(replayLock) { replays.clear() }
    }
    fun awaitClosed(timeout: Long): Boolean {
        if (!tasks.awaitClosed(timeout) || !tileWork.awaitClosed(timeout) || tileBindings.isInitialized() && !tiles.awaitClosed(timeout)) return false
        // Late original click exits can still require this owned retirement queue after close().
        retirementTasks.close()
        return retirementTasks.awaitClosed(timeout) && synchronized(preparationLock) { hooks.isEmpty() }
    }
    companion object { const val REPLAY_EXTRA = "com.hewei.hukori.notification.REPLAY" }
}
