package com.hewei.hukori.network

import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** App-owned durable authority. State belongs to control; peer lookup/Binder/pipe I/O does not. */
class HukoriDownloadCoordinator(
    private val store: HukoriDownloadStore, private val control: Executor, private val replies: Executor,
    private val peer: (HukoriNetworkIdentity) -> Pair<IHukoriNetworkHost, Int>,
    private val schedule: (HukoriDownloadRecord, Boolean) -> Boolean, private val unschedule: (String) -> Unit,
    private val notify: (HukoriDownloadTaskSnapshot) -> Unit, private val subscription: (Boolean) -> Unit = {},
    private val userStoppedAt: Long = 0,
    private val removed: (String) -> Unit = {},
) : Closeable {
    private val records = LinkedHashMap<String, HukoriDownloadRecord>()
    private var loaded = false
    private var subscriptionFailure: Throwable? = null
    private var closing = false
    private var closedCallback: (() -> Unit)? = null
    private var pendingCalls = 0
    private val active = LinkedHashMap<String, Running>()
    private val waiters = LinkedHashMap<String, Waiter>()
    private val observers = LinkedHashMap<String, Observer>()
    private val forgetting = HashSet<String>()
    private val cleaning = HashSet<String>()
    private class JobOwner(val token: String, val finished: (Boolean) -> Unit)
    private val jobOwners = LinkedHashMap<String, JobOwner>()
    private var recoveryEpoch = 0L
    private val internalFailure = AtomicReference<Throwable?>()
    private class Running(val id: String, val recoveryEpoch: Long, val jobOwner: JobOwner?) {
        var lastProgress = 0L
        var handle: Closeable? = null
        var calls = 0
        var failure: Throwable? = null
        var terminating = false
    }
    private inner class Waiter(val id: String, val task: String, val owned: Boolean, val callback: IHukoriNetworkCallback) {
        val death = IBinder.DeathRecipient { post { removeWaiter(id, true) } }
    }
    private inner class Observer(val id: String, val callback: IHukoriNetworkCallback) {
        val alive = AtomicBoolean(true)
        val pipe = AtomicReference<ParcelFileDescriptor?>()
        val death = IBinder.DeathRecipient { post { removeObserver(id) } }
    }
    private fun post(failed: (Throwable) -> Unit = { internalFailure.compareAndSet(null, it) }, work: () -> Unit) {
        try { control.execute { try { work() } catch (error: Throwable) { runCatching { failed(error) } } } }
        catch (error: Throwable) { runCatching { failed(error) } }
    }
    private fun load() {
        if (loaded) return
        store.tasks().forEach { row ->
            val interrupted = row.snapshot.state in setOf(HukoriDownloadState.RUNNING, HukoriDownloadState.VERIFYING, HukoriDownloadState.PUBLISHING)
            val stopped = userStoppedAt > row.snapshot.updatedAt && !row.snapshot.state.terminal && row.snapshot.state != HukoriDownloadState.PAUSED
            val actual = when {
                stopped -> row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.STOPPED, error = HukoriNetworkError("USER_STOPPED", "用户已在系统中停止网络进程")), recoverable = false)
                interrupted -> row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.INTERRUPTED, uri = null, path = null, error = HukoriNetworkError("PROCESS_INTERRUPTED", "上次进程退出，等待符合条件的恢复")))
                else -> row
            }
            records[actual.snapshot.id] = actual
            if (interrupted || stopped) store.save(actual)
        }
        loaded = true
        updateSubscription()
    }
    private fun publish(record: HukoriDownloadRecord): HukoriDownloadRecord {
        val next = record.copy(snapshot = record.snapshot.copy(updatedAt = System.currentTimeMillis(),
            revision = (records[record.snapshot.id]?.snapshot?.revision ?: record.snapshot.revision) + 1))
        try { store.save(next) } catch(error:Throwable) { throw HukoriNetworkException("TASK_STORE","下载状态无法持久化；未确认本次状态变更") }
        records[next.snapshot.id] = next
        updateSubscription()
        runCatching { notify(next.snapshot) }
        broadcast("snapshot", Wire.json.encodeToString(next.snapshot))
        return next
    }
    private fun broadcast(kind: String, payload: String) {
        observers.values.toList().forEach { observer ->
            runCatching { HukoriNetworkIpc.event(observer.callback, observer.id, kind, payload) }.onFailure { removeObserver(observer.id) }
        }
    }
    private fun updateSubscription() {
        subscriptionFailure=runCatching { subscription(records.values.any { it.recoverable && it.spec.automaticRecovery && !it.snapshot.state.terminal && it.snapshot.state != HukoriDownloadState.PAUSED }) }.exceptionOrNull()
    }
    private fun scheduleChecked(row:HukoriDownloadRecord,userInitiated:Boolean) {
        if(row.spec.automaticRecovery && subscriptionFailure!=null)throw HukoriNetworkException("RECOVERY_UNAVAILABLE","无法登记网络恢复事件；请检查权限后手动恢复")
        if(!schedule(row,userInitiated))throw HukoriNetworkException("SCHEDULING","系统未接受后台作业")
    }
    private fun attemptSettled(state:HukoriDownloadState)=state.terminal || state in setOf(HukoriDownloadState.PAUSED,HukoriDownloadState.WAITING_NETWORK,HukoriDownloadState.WAITING_BACKEND,HukoriDownloadState.INTERRUPTED)
    private fun attemptSettled(row: HukoriDownloadRecord) = attemptSettled(row.snapshot.state) &&
        row.snapshot.id !in active && row.snapshot.id !in cleaning
    private fun reply(id: String, callback: IHukoriNetworkCallback, value: HukoriDownloadTaskSnapshot) {
        runCatching { HukoriNetworkIpc.event(callback, id, "snapshot", Wire.json.encodeToString(value)) }
    }
    private fun error(id: String, callback: IHukoriNetworkCallback, error: Throwable) {
        runCatching { HukoriNetworkIpc.event(callback, id, "error", Wire.json.encodeToString(networkError(error))) }
    }
    fun perform(id: String, spec: HukoriDownloadSpec, callback: IHukoriNetworkCallback, userInitiated: Boolean = false) = post({ error(id, callback, it) }) {
        check(!closing)
        load()
        HukoriNetworkActions.validate(spec)
        if (spec.operation == HukoriDownloadOperation.CREATE) {
            require(id.matches(Regex("[a-fA-F0-9-]{36}")))
            records[id]?.let { existing ->
                require(id !in forgetting) { "此记录正在移除，不能重复创建" }
                require(downloadDigest(existing.spec) == downloadDigest(spec)) { "任务标识已用于不同请求" }
                if (spec.mode == HukoriDownloadMode.WAIT && !attemptSettled(existing)) {
                    if (id !in waiters) addWaiter(id, id, true, callback)
                } else reply(id, callback, existing.snapshot)
                return@post
            }
            require(records.size < 1024 && records.values.count { !it.snapshot.state.terminal } < 64) { "下载任务数量达到上限，请在下载管理中移除已结束记录" }
            val now = System.currentTimeMillis()
            var row = publish(HukoriDownloadRecord(spec, HukoriDownloadTaskSnapshot(id, spec.destination.fileName,
                createdAt = now, updatedAt = now, networkIdentity = spec.request.network.identity, savingIdentity = spec.destination.identity),
                recoverable = spec.mode == HukoriDownloadMode.BACKGROUND && spec.automaticRecovery))
            if (spec.mode == HukoriDownloadMode.BACKGROUND) {
                try {
                    scheduleChecked(row,userInitiated)
                } catch (failure: Throwable) {
                    row = publish(row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.FAILED, error = networkError(failure)), recoverable = false))
                }
                reply(id, callback, row.snapshot) // Only after the acceptance has been persisted.
            } else {
                try { addWaiter(id, id, true, callback) }
                catch (failure: Throwable) { stopTask(id, HukoriDownloadState.CANCELLED); throw failure }
                pump()
            }
            return@post
        }
        val row = records[spec.taskId] ?: throw HukoriNetworkException("TASK_MISSING", "下载任务不存在或不属于当前用户")
        require(spec.taskId !in forgetting || spec.operation == HukoriDownloadOperation.QUERY) { "此记录正在移除，不能恢复或重复修改" }
        when (spec.operation) {
            HukoriDownloadOperation.QUERY -> reply(id, callback, row.snapshot)
            HukoriDownloadOperation.WAIT -> if (attemptSettled(row)) reply(id, callback, row.snapshot)
                else addWaiter(id, spec.taskId, false, callback)
            HukoriDownloadOperation.PAUSE, HukoriDownloadOperation.CANCEL -> {
                stopTask(spec.taskId, if (spec.operation == HukoriDownloadOperation.PAUSE) HukoriDownloadState.PAUSED else HukoriDownloadState.CANCELLED)
                reply(id, callback, records.getValue(spec.taskId).snapshot)
            }
            HukoriDownloadOperation.RESUME -> {
                require(row.snapshot.state !in setOf(HukoriDownloadState.COMPLETED, HukoriDownloadState.CANCELLED)) { "此任务不能恢复" }
                require(row.snapshot.state != HukoriDownloadState.STOPPED || userInitiated) { "系统明确停止的任务只能由用户在下载管理中重新启动" }
                require(spec.taskId !in active && spec.taskId !in cleaning) { "旧传输仍在退出，请等待暂停完成事件" }
                val next = publish(row.copy(spec = row.spec.copy(mode = HukoriDownloadMode.BACKGROUND),
                    snapshot = row.snapshot.copy(state = HukoriDownloadState.QUEUED, error = null, uri = null, path = null),
                    checkpoint = if (row.snapshot.error?.code == "CHECKSUM_MISMATCH") HukoriDownloadCheckpoint() else row.checkpoint,
                    recoverable = row.spec.automaticRecovery))
                try { scheduleChecked(next,userInitiated) }
                catch (failure: Throwable) { publish(next.copy(snapshot = next.snapshot.copy(state = HukoriDownloadState.FAILED, error = networkError(failure)), recoverable = false)); throw failure }
                reply(id, callback, next.snapshot)
            }
            HukoriDownloadOperation.FORGET -> {
                require(row.snapshot.state.terminal && spec.taskId !in active && spec.taskId !in cleaning) { "只能移除已结束且已退出的下载记录" }
                if (row.snapshot.error?.code == "PUBLICATION_UNKNOWN") throw HukoriNetworkException("PUBLICATION_UNKNOWN", "请先核对发布结果；保留记录以免丢失文件归属")
                // Clean only owned staging metadata; a published file is never removed.
                forgetting.add(spec.taskId)
                abort(row) { failure ->
                    forgetting.remove(spec.taskId)
                    if (failure != null) error(id, callback, failure) else try {
                        removed(spec.taskId)
                        store.removeTask(spec.taskId); records.remove(spec.taskId); updateSubscription()
                        broadcast("removed", Wire.json.encodeToString(spec.taskId)); reply(id, callback, row.snapshot)
                    } catch (failure: Throwable) { error(id, callback, failure) }
                }
            }
            else -> Unit
        }
    }
    private fun addWaiter(id: String, task: String, owned: Boolean, callback: IHukoriNetworkCallback) {
        require(waiters.size < 128 && id !in waiters)
        val waiter = Waiter(id, task, owned, callback)
        callback.asBinder().linkToDeath(waiter.death, 0)
        waiters[id] = waiter
    }
    private fun removeWaiter(id: String, cancel: Boolean) {
        val waiter = waiters.remove(id) ?: return
        runCatching { waiter.callback.asBinder().unlinkToDeath(waiter.death, 0) }
        if (cancel && waiter.owned) stopTask(waiter.task, HukoriDownloadState.CANCELLED)
        if (cancel) error(id, waiter.callback, CancellationException())
    }
    fun cancelRequest(id: String) = post { removeWaiter(id, true); removeObserver(id) }
    fun observe(id: String, callback: IHukoriNetworkCallback) = post({ error(id, callback, it) }) {
        check(!closing); load(); require(observers.size < 8 && id !in observers)
        val observer = Observer(id, callback)
        callback.asBinder().linkToDeath(observer.death, 0); observers[id] = observer
        val payload = HukoriNetworkIpc.encode(records.values.sortedByDescending { it.snapshot.createdAt }.map { it.snapshot })
        try { replies.execute { try { HukoriNetworkIpc.large(callback, id, "list", payload, observer.pipe) { !observer.alive.get() } }
            catch (_: Throwable) { post { removeObserver(id) } } } }
        catch (failure: Throwable) { removeObserver(id); throw failure }
    }
    private fun removeObserver(id: String) { observers.remove(id)?.let { observer ->
        observer.alive.set(false)
        runCatching { observer.pipe.getAndSet(null)?.close() }
        runCatching { observer.callback.asBinder().unlinkToDeath(observer.death, 0) }
    } }
    fun startJob(taskId: String, ownerToken: String, finished: (Boolean) -> Unit) = post({ runCatching { finished(false) } }) {
        check(!closing); load()
        val row = records[taskId]
        if (row == null || row.snapshot.state.terminal || row.snapshot.state == HukoriDownloadState.PAUSED) { finished(false); return@post }
        check(taskId !in jobOwners) { "此任务已有系统作业 owner" }
        val owner=JobOwner(ownerToken,finished)
        jobOwners[taskId] = owner
        try {
            // The OS may start a replacement job before an interrupted peer has really exited.
            // Keep its owner, but never publish QUEUED over the older attempt's cancellation.
            if (taskId !in active && row.snapshot.state != HukoriDownloadState.QUEUED)
                publish(row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.QUEUED, error = null)))
            pump()
        } catch(error:Throwable) { jobOwners.remove(taskId,owner); throw error }
    }
    fun stopJob(taskId: String, ownerToken: String, userStopped: Boolean) = post {
        val owner=jobOwners[taskId] ?: return@post
        if(owner.token!=ownerToken)return@post
        jobOwners.remove(taskId,owner)
        if (userStopped) stopTask(taskId, HukoriDownloadState.STOPPED) else {
            val row = records[taskId] ?: return@post
            if (!row.snapshot.state.terminal && row.snapshot.state != HukoriDownloadState.PAUSED) {
                publish(row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.INTERRUPTED, error = HukoriNetworkError("JOB_INTERRUPTED", "系统中断了作业，保留已确认的续传记录"))))
                active[taskId]?.handle?.close()
            }
        }
    }
    private fun recoverable(row: HukoriDownloadRecord) = row.recoverable && row.spec.mode == HukoriDownloadMode.BACKGROUND && row.spec.automaticRecovery &&
        row.snapshot.state in setOf(HukoriDownloadState.QUEUED, HukoriDownloadState.INTERRUPTED, HukoriDownloadState.WAITING_BACKEND, HukoriDownloadState.WAITING_NETWORK)
    fun recover(finished: () -> Unit = {}) = post({ runCatching(finished) }) {
        try {
            if (closing) return@post
            // A real availability/readiness event is also remembered by in-flight attempts.
            // If the old socket fails after this notification, consume the event exactly once
            // through jobFinished(reschedule), not a timer or a second simultaneous job.
            recoveryEpoch++
            load(); updateSubscription()
            records.values.toList().filter { recoverable(it) && it.snapshot.id !in active && it.snapshot.id !in jobOwners }
                .forEach { row ->
                    try { scheduleChecked(row,false) }
                    catch(error:Throwable) { publish(row.copy(snapshot=row.snapshot.copy(state=HukoriDownloadState.FAILED,error=networkError(error)),recoverable=false)) }
                }
        } finally { finished() }
    }
    private fun stopTask(id: String, state: HukoriDownloadState) {
        val row = records[id] ?: return
        if (row.snapshot.state in setOf(HukoriDownloadState.COMPLETED,HukoriDownloadState.CANCELLED) || (state==HukoriDownloadState.PAUSED && row.snapshot.state.terminal)) return
        runCatching { unschedule(id) }
        val running = active[id]
        publish(row.copy(snapshot = row.snapshot.copy(state = state, error = null), recoverable = false))
        running?.handle?.close()
        if (running == null) {
            if (state == HukoriDownloadState.CANCELLED) abortCancelled(row) { settled(id) }
            else settled(id)
        }
    }
    private fun pump() {
        if (closing) return
        records.values.filter { row -> row.snapshot.state == HukoriDownloadState.QUEUED && row.snapshot.id !in active &&
            (row.snapshot.id in jobOwners || waiters.values.any { it.task == row.snapshot.id && it.owned }) }
            .take((2 - active.size).coerceAtLeast(0)).forEach { row ->
                val run = Running(row.snapshot.id,recoveryEpoch,jobOwners[row.snapshot.id]); active[run.id] = run
                try {
                    publish(row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.RUNNING, error = null),storageAttempted=true))
                    run.handle = call(run, row.spec.destination.identity, "OPEN", Wire.json.encodeToString(HukoriStorageOpen(run.id, row.spec))) { opened ->
                        opened.use {
                            val lease = Wire.json.decodeFromString<HukoriStorageLease>(it.payload)
                            require(lease.id==run.id && lease.destination==row.spec.destination) { "保存后端返回其他任务的数据" }
                            val current = publish(records.getValue(run.id).copy(lease = lease.token))
                            if (lease.published) completed(run, lease)
                            else if (current.snapshot.state != HukoriDownloadState.RUNNING) terminate(run, null)
                            else if (lease.phase != HukoriPublicationPhase.STAGING) commit(run, lease, lease.size, lease.sha256)
                            else transfer(run, lease, requireNotNull(it.file))
                        }
                    }
                } catch (failure: Throwable) { failed(run, failure) }
            }
    }
    private fun transfer(run: Running, lease: HukoriStorageLease, descriptor: ParcelFileDescriptor) {
        val row = records.getValue(run.id)
        run.handle = call(run, row.spec.request.network.identity, "TRANSFER",
            Wire.json.encodeToString(HukoriTransferInvocation(row.spec, run.id, row.checkpoint)), descriptor, { event ->
                val update = Wire.json.decodeFromString<HukoriDownloadProgress>(event.payload)
                val latest = records.getValue(run.id)
                if (update.sequence > run.lastProgress) {
                    run.lastProgress = update.sequence
                    // A final fsynced checkpoint still belongs to a paused task. Do not revive it.
                    val state = if (latest.snapshot.state in setOf(HukoriDownloadState.RUNNING, HukoriDownloadState.VERIFYING)) update.state else latest.snapshot.state
                    publish(latest.copy(snapshot = latest.snapshot.copy(state = state, downloadedBytes = update.bytes, totalBytes = update.checkpoint.total), checkpoint = update.checkpoint))
                }
            }) { value -> value.use {
            val result = Wire.json.decodeFromString<HukoriDownloadTransferResult>(it.payload)
            if (records.getValue(run.id).snapshot.state !in setOf(HukoriDownloadState.RUNNING, HukoriDownloadState.VERIFYING)) terminate(run, null)
            else {
                publish(records.getValue(run.id).copy(checkpoint = result.checkpoint))
                commit(run, lease, result.bytes, result.sha256)
            }
        } }
    }
    private fun commit(run: Running, lease: HukoriStorageLease, size: Long, sha: String?) {
        val row = records.getValue(run.id)
        publish(row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.PUBLISHING, downloadedBytes = size, totalBytes = size)))
        run.handle = call(run, row.spec.destination.identity, "COMMIT", Wire.json.encodeToString(HukoriStorageCommit(run.id, lease.token, size, sha))) {
            it.use { completed(run, Wire.json.decodeFromString(it.payload)) }
        }
    }
    /** Cancellation retains the run until its real peer terminal reply or death notification. */
    private fun call(run: Running?, identity: HukoriNetworkIdentity, op: String, payload: String, file: ParcelFileDescriptor? = null,
        progress: (HukoriNetworkReply) -> Unit = {}, done: (HukoriNetworkReply) -> Unit): Closeable {
        val ownedFile = file?.let { ParcelFileDescriptor.dup(it.fileDescriptor) }
        pendingCalls++; if (run != null) run.calls++
        val cancelled = AtomicBoolean(); val handle = AtomicReference<Closeable?>()
        val lastEvent = AtomicReference<HukoriNetworkReply?>(); val posted = AtomicBoolean()
        fun consumeProgress() {
            lastEvent.getAndSet(null)?.let { event ->
                try { if (run == null || active[run.id] === run) progress(event) }
                catch (failure: Throwable) { if (run != null) failed(run, failure) }
                finally { event.close() }
            }
        }
        fun finish(result: Result<HukoriNetworkReply>) = post({ failure -> result.getOrNull()?.close(); internalFailure.compareAndSet(null, failure) }) {
            consumeProgress()
            if (run != null) run.calls--
            try {
                if (run != null && active[run.id] !== run) result.getOrNull()?.close()
                else if (run?.failure != null) { result.getOrNull()?.close(); terminate(run, run.failure) }
                else result.fold(done) { failure -> if (run != null) terminate(run, failure) else throw failure }
            } catch (failure: Throwable) { result.getOrNull()?.close(); if (run != null) failed(run, failure) else internalFailure.compareAndSet(null, failure) }
            finally { pendingCalls--; maybeClosed() }
        }
        try { replies.execute {
            try {
                if (cancelled.get()) throw CancellationException()
                val endpoint = peer(identity)
                val next = HukoriNetworkPeerClient(replies, endpoint.second).call(endpoint.first, UUID.randomUUID().toString(), op, payload, ownedFile, { event ->
                    lastEvent.getAndSet(event)?.close()
                    if (posted.compareAndSet(false, true)) post {
                        posted.set(false); consumeProgress()
                    }
                }, ::finish)
                handle.set(next); if (cancelled.get()) next.close()
            } catch (failure: Throwable) { finish(Result.failure(failure)) }
            finally { ownedFile?.close() }
        } } catch (failure: Throwable) { ownedFile?.close(); finish(Result.failure(failure)) }
        return Closeable { if (cancelled.compareAndSet(false, true)) runCatching { handle.get()?.close() } }
    }
    private fun failed(run: Running, failure: Throwable) {
        if (active[run.id] !== run || run.terminating) return
        run.failure = run.failure ?: failure
        if (run.calls > 0) runCatching { run.handle?.close() } else terminate(run, run.failure)
    }
    private fun completed(run: Running, lease: HukoriStorageLease) {
        check(lease.published) { "后端未确认文件发布" }
        val row = records.getValue(run.id)
        require(lease.id==run.id && lease.token==row.lease && lease.destination==row.spec.destination) { "保存确认不属于当前任务" }
        publish(row.copy(snapshot = row.snapshot.copy(state = HukoriDownloadState.COMPLETED, downloadedBytes = lease.size, totalBytes = lease.size,
            uri = lease.uri, path = lease.path, sha256 = lease.sha256, atomicPublication = lease.atomicPublication, error = null), recoverable = false))
        runCatching { unschedule(run.id) }; active.remove(run.id); settled(run.id,run); pump()
    }
    private fun terminate(run: Running, failure: Throwable?) {
        if (active[run.id] !== run || run.calls != 0 || run.terminating) return
        run.terminating = true
        try {
            val row = records.getValue(run.id)
            val external = row.snapshot.state in setOf(HukoriDownloadState.PAUSED, HukoriDownloadState.CANCELLED, HukoriDownloadState.STOPPED, HukoriDownloadState.INTERRUPTED)
            if (!external) {
                val error = networkError(failure ?: CancellationException())
                val state = when (error.code) {
                    "BACKEND_DIED", "BACKEND_UNAVAILABLE" -> HukoriDownloadState.WAITING_BACKEND
                    "NETWORK_UNAVAILABLE", "DNS", "NETWORK", "TIMEOUT" -> HukoriDownloadState.WAITING_NETWORK
                    else -> HukoriDownloadState.FAILED
                }
                publish(row.copy(snapshot = row.snapshot.copy(state = state, error = error, uri = null, path = null), recoverable = row.recoverable && !state.terminal))
            }
            val current = records.getValue(run.id)
            if (current.snapshot.state == HukoriDownloadState.CANCELLED) abortCancelled(current) { retired(run) }
            else retired(run)
        } catch (failure: Throwable) {
            failWaiters(run.id, failure)
            retired(run)
        }
    }
    private fun failWaiters(id: String, failure: Throwable) {
        waiters.values.filter { it.task == id }.toList().forEach { error(it.id, it.callback, failure); removeWaiter(it.id, false) }
    }
    private fun retired(run: Running) {
        if (!active.remove(run.id, run)) return
        val retry = !closing && recoveryEpoch > run.recoveryEpoch && records[run.id]?.let(::recoverable) == true
        settled(run.id, run, retry)
        pump()
    }
    private fun abortCancelled(row: HukoriDownloadRecord, complete: () -> Unit) {
        abort(row) { failure ->
            try {
                if (failure != null) records[row.snapshot.id]?.let { current ->
                    publish(current.copy(snapshot = current.snapshot.copy(error = HukoriNetworkError(
                        "CLEANUP_FAILED", "未确认清理暂存文件 / ${networkError(failure).message}"))))
                }
            } catch (failure: Throwable) { failWaiters(row.snapshot.id, failure) }
            finally { complete() }
        }
    }
    private fun abort(row: HukoriDownloadRecord, complete: (Throwable?) -> Unit) {
        if (row.lease.isBlank() && !row.storageAttempted) { complete(null); return }
        // A terminal state is not physical retirement. Retain task ownership through ABORT,
        // including queued/recovered tasks without a Running owner.
        check(cleaning.add(row.snapshot.id)) { "此任务已有未完成的清理" }
        pendingCalls++
        fun finish(failure: Throwable?) {
            cleaning.remove(row.snapshot.id)
            try { complete(failure) } finally { pendingCalls--; maybeClosed() }
        }
        // ABORT failure is local to this task; do not terminate unrelated transfers.
        try { replies.execute {
            try {
                val target = peer(row.spec.destination.identity)
                HukoriNetworkPeerClient(replies, target.second).call(target.first, UUID.randomUUID().toString(), "ABORT",
                    Wire.json.encodeToString(HukoriStorageAbort(row.snapshot.id, row.lease, downloadDigest(row.spec)))) { result -> post {
                    result.getOrNull()?.close()
                    finish(result.exceptionOrNull())
                } }
            } catch (failure: Throwable) { post { finish(failure) } }
        } } catch (failure: Throwable) { finish(failure) }
    }
    private fun settled(id: String, completedRun: Running? = null, reschedule: Boolean = false) {
        val row = records[id] ?: return
        waiters.values.filter { it.task == id }.toList().forEach { waiter -> reply(waiter.id, waiter.callback, row.snapshot); removeWaiter(waiter.id, false) }
        val owner=jobOwners[id]
        when {
            owner!=null && (completedRun==null || owner===completedRun.jobOwner) -> {
                jobOwners.remove(id,owner)
                runCatching { owner.finished(reschedule) }
            }
            owner!=null -> {
                if(!closing && !row.snapshot.state.terminal && row.snapshot.state!=HukoriDownloadState.PAUSED) {
                    // A newer, already admitted OS job owns the next attempt. The old completion
                    // must neither finish it nor start a transfer before its actual exit.
                    publish(row.copy(snapshot=row.snapshot.copy(state=HukoriDownloadState.QUEUED,error=null)))
                } else {
                    jobOwners.remove(id,owner);runCatching { owner.finished(false) }
                }
            }
            reschedule -> try { scheduleChecked(row,false) }
                catch(error:Throwable) { publish(row.copy(snapshot=row.snapshot.copy(state=HukoriDownloadState.FAILED,error=networkError(error)),recoverable=false)) }
        }
        maybeClosed()
    }
    fun close(complete: () -> Unit) = post { closedCallback = complete; closeNow() }
    override fun close() = post { closeNow() }
    private fun closeNow() {
        closing = true
        observers.keys.toList().forEach(::removeObserver)
        waiters.keys.toList().forEach { removeWaiter(it, true) }
        active.values.toList().forEach { runCatching { it.handle?.close() } }
        jobOwners.keys.toList().filter { it !in active && it !in cleaning }.forEach { id -> jobOwners.remove(id)?.let { runCatching { it.finished(false) } } }
        maybeClosed()
    }
    private fun maybeClosed() {
        if (closing && active.isEmpty() && cleaning.isEmpty() && pendingCalls == 0 && jobOwners.isEmpty() && subscriptionFailure == null && internalFailure.get() == null) {
            val complete = closedCallback; closedCallback = null; complete?.invoke()
        }
    }
}
