package com.hewei.hukori.hook

import android.os.Binder
import android.os.IBinder
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.util.concurrent.*

/** No Binder call runs under WMS locks. Peer, session and revision bind every submission. */
internal class SystemBarUiConnection(private val changed: (SystemBarUiState?) -> Unit,
    private val connected: () -> Unit) : AutoCloseable {
    private class Peer(val host: IHukoriSystemBarHost, val uid: Int, val pid: Int, val death: IBinder.DeathRecipient)
    private data class Key(val user: Int, val display: Int)
    private class Session(val key: Key, val peer: Peer, val observer: IHukoriSystemBarObserver) {
        @Volatile var id = 0L
        @Volatile var early: SystemBarUiState? = null
        @Volatile var retiring = false
        val prepared = CompletableFuture<Unit>()
        var release: CompletableFuture<Unit>? = null // synchronized on this session
        var sequence = -1L
        var revision = -1L
    }
    private val sessions = ConcurrentHashMap<Key, Session>()
    private val retired = ConcurrentHashMap.newKeySet<Session>()
    @Volatile private var peer: Peer? = null
    @Volatile private var closed = false
    @Volatile private var stopped = false
    private val lock = Any()
    private val worker = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(64),
        { r -> Thread(r, "HukoriSystemBarUi").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val tasks = SystemBarTasks({ worker.execute(it); true }, { worker.remove(it) })

    fun attach(host: IHukoriSystemBarHost, uid: Int, pid: Int) {
        val binder = host.asBinder()
        synchronized(lock) { check(!closed); if (peer?.host?.asBinder() == binder) return }
        val death = IBinder.DeathRecipient { detach(host) }
        binder.linkToDeath(death, 0)
        var accepted = false
        val oldSessions = ArrayList<Session>()
        val previous = synchronized(lock) {
            if (closed || !binder.isBinderAlive || peer?.host?.asBinder() == binder) null else {
                accepted = true
                val old = peer
                oldSessions += sessions.values
                oldSessions.forEach { it.retiring = true; retired += it }
                sessions.clear(); peer = Peer(host, uid, pid, death)
                old
            }
        }
        if (!accepted) { binder.unlinkToDeath(death, 0); return }
        previous?.let { it.host.asBinder().unlinkToDeath(it.death, 0) }
        if (previous != null) changed(null)
        oldSessions.forEach(::retire)
        connected()
    }
    fun detach(host: IHukoriSystemBarHost) {
        val oldSessions = ArrayList<Session>()
        val previous = synchronized(lock) {
            peer?.takeIf { it.host.asBinder() == host.asBinder() }?.also {
                peer = null
                oldSessions += sessions.values
                oldSessions.forEach { s -> s.retiring = true; retired += s }
                sessions.clear()
            }
        } ?: return
        previous.host.asBinder().unlinkToDeath(previous.death, 0)
        changed(null)
        oldSessions.forEach(::retire)
    }
    private fun current() = peer?.takeIf { !closed && it.host.asBinder().isBinderAlive }
        ?: throw CapabilityUnavailable("SystemUI 系统栏宿主尚未就绪")

    fun prepare(user: Int, display: Int): SystemBarUiState {
        val selected = current(); val key = Key(user, display)
        sessions[key]?.takeIf { it.peer === selected && !it.retiring }?.let {
            check(it.prepared.isDone) { "系统栏同屏准备尚未结束" }
            return read(user, display)
        }
        lateinit var session: Session
        val observer = object : IHukoriSystemBarObserver.Stub() {
            override fun changed(state: String) {
                if (peer !== selected || closed) return
                if (Binder.getCallingUid() != selected.uid || Binder.getCallingPid() != selected.pid)
                    throw SecurityException("system_bar_observer_caller")
                val value = try { decode(state) } catch (_: IllegalArgumentException) { return }
                if (value.user != user || value.display != display || sessions[key] !== session || session.retiring) return
                val ready = synchronized(session) {
                    if (session.id == 0L) {
                        if (session.early == null || value.sequence > session.early!!.sequence) session.early = value
                        false
                    } else session.id == value.session && accept(session, value)
                }
                if (ready && sessions[key] === session && !session.retiring && peer === selected) changed(value)
            }
        }
        session = Session(key, selected, observer)
        synchronized(lock) {
            check(!closed && peer === selected)
            check(sessions.putIfAbsent(key, session) == null) { "系统栏同屏准备或释放尚未结束" }
        }
        try {
            val value = decode(selected.host.prepare(user, display, observer))
            check(peer === selected && value.user == user && value.display == display && value.session > 0 &&
                sessions[key] === session && !session.retiring) { "SystemUI 系统栏宿主已变化" }
            return synchronized(session) {
                session.id = value.session
                (session.early?.takeIf { it.session == value.session && it.sequence > value.sequence } ?: value)
                    .also { session.early = null; check(accept(session, it)) }
            }
        } catch (failure: Throwable) {
            session.retiring = true; retired += session
            retire(session) // Waits for prepare to exit, including replies lost after main-thread work.
            throw failure
        } finally { session.prepared.complete(Unit) }
    }
    fun read(user: Int, display: Int): SystemBarUiState {
        val selected = current()
        val key = Key(user, display)
        val session = sessions[key]?.takeIf { it.peer === selected }
        check(session?.retiring != true)
        val value = decode(selected.host.read(user, display))
        check(peer === selected && sessions[key] === session && value.user == user && value.display == display &&
            (session == null || !session.retiring && value.session == session.id)) { "SystemUI 系统栏状态已失效" }
        if (session != null) synchronized(session) { check(accept(session, value)) { "SystemUI 系统栏状态已被更新" } }
        return value
    }
    fun submit(control: SystemBarUiControl): CompletableFuture<SystemBarUiState> {
        val selected = peer
        val session = sessions[Key(control.user, control.display)]
        return try { tasks.submit {
            check(selected != null && selected === current() && session != null && !session.retiring && session.peer === selected &&
                session.id == control.session && sessions[session.key] === session) { "系统栏提交的宿主代次已失效" }
            val value = decode(selected.host.configure(Wire.json.encodeToString(control)))
            check(peer === selected && sessions[session.key] === session && !session.retiring && value.user == control.user && value.display == control.display &&
                value.session == control.session && value.revision >= control.revision) { "系统栏提交确认已失效" }
            if (synchronized(session) { accept(session, value) }) changed(value)
            value.error?.let { throw CapabilityUnavailable(it) }
            value
        }.future } catch (failure: Throwable) { failed(failure) }
    }
    fun releaseAsync(user: Int, display: Int): CompletableFuture<Unit> {
        val selected = sessions[Key(user, display)] ?: return CompletableFuture.completedFuture(Unit)
        selected.retiring = true; retired += selected
        return retire(selected)
    }
    fun release(user: Int, display: Int) { releaseAsync(user, display).get(5, TimeUnit.SECONDS) }
    private fun retire(session: Session): CompletableFuture<Unit> {
        val result = synchronized(session) {
            session.release?.takeIf { !it.isCompletedExceptionally }?.let { return it }
            CompletableFuture<Unit>().also { session.release = it }
        }
        session.prepared.whenComplete { _, _ ->
            try { tasks.submit {
                if (session.peer.host.asBinder().isBinderAlive)
                    session.peer.host.abandon(session.key.user, session.key.display, session.observer)
                sessions.remove(session.key, session); retired.remove(session); session.early = null
            }.future.whenComplete { _, failure ->
                if (failure == null) result.complete(Unit) else result.completeExceptionally(failure)
            } } catch (failure: Throwable) { result.completeExceptionally(failure) }
        }
        return result
    }
    private fun decode(value: String): SystemBarUiState {
        require(value.length <= 8192); DictionaryValues.checkJsonDepth(value, 8)
        return Wire.json.decodeFromString<SystemBarUiState>(value).also {
            require(it.user >= 0 && it.display >= 0 && it.session >= 0 && it.revision >= 0 && it.sequence >= 0 && it.error.orEmpty().length <= 512)
        }
    }
    private fun accept(session: Session, value: SystemBarUiState): Boolean {
        if (value.sequence < session.sequence || value.revision < session.revision) return false
        session.sequence = value.sequence; session.revision = value.revision
        return true
    }
    private fun <T> failed(failure: Throwable) = CompletableFuture<T>().also { it.completeExceptionally(failure) }
    val idle: Boolean get() = tasks.idle && retired.isEmpty() && sessions.values.all { it.prepared.isDone }
    override fun close() {
        if (stopped) return
        val old = synchronized(lock) {
            closed = true
            sessions.values.forEach { it.retiring = true; retired += it }
            peer.also { peer = null }
        }
        var failure: Throwable? = null
        try { old?.let { it.host.asBinder().unlinkToDeath(it.death, 0) } } catch (t: Throwable) { failure = t }
        try { CompletableFuture.allOf(*retired.toList().map(::retire).toTypedArray()).get(5, TimeUnit.SECONDS) }
        catch (t: Throwable) { if (failure == null) failure = t else failure.addSuppressed(t) }
        if (retired.isEmpty()) {
            try { tasks.close() } catch (t: Throwable) { if (failure == null) failure = t else failure.addSuppressed(t) }
            worker.shutdown(); stopped = true
        }
        failure?.let { throw it }
    }
    fun awaitClosed(timeout: Long): Boolean = stopped && tasks.awaitClosed(timeout) && worker.awaitTermination(timeout, TimeUnit.MILLISECONDS)
}
