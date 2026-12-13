package com.hewei.hukori.hook

import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** Borrows the original running tracker and mapper, including WifiEntry's signal history.
 * Capture and final validation belong to main; evaluate belongs to an owned background call.
 * The consumer must separately bind the repository to the requested user and real/demo source.
 */
internal class QuickSettingsWifiTrackerAccess(
    m: SystemBarMembers,
    private val retain: () -> AutoCloseable,
    private val capacity: Int = 16,
    private val checkMain: () -> Unit = { check(Looper.myLooper() === Looper.getMainLooper()) },
    snapshotFactory: (SystemBarMembers) -> QuickSettingsWifiSnapshotAccess = { QuickSettingsWifiSnapshotAccess(it) },
    private val queue: (Any) -> SystemBarTasks = { target ->
        val handler = target as Handler
        check(Looper.myLooper() !== handler.looper) { "不能在 Wi-Fi 原队列等待自身" }
        SystemBarTasks(handler::post, handler::removeCallbacks, 2)
    },
) {
    data class Snapshot(val model: Any, val network: Any?)
    class Read(val evaluate: (Long) -> Snapshot, val validate: () -> Unit)
    private data class Entries(val connected: Any?, val merged: Any?)
    private val repositoryName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.prod.WifiRepositoryImpl"
    private val trackerName = "com.android.wifitrackerlib.WifiPickerTracker"
    private val entryName = "com.android.wifitrackerlib.WifiEntry"
    private val mergedName = "com.android.wifitrackerlib.MergedCarrierEntry"
    private val modelName = "com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel"
    private val repositoryType = m.type(repositoryName)
    private val trackerType = m.type(trackerName)
    private val entryType = m.type(entryName)
    private val mergedType = m.type(mergedName)
    private val modelType = m.type(modelName)
    private val tracker = m.field(repositoryName, "wifiPickerTracker", trackerName)
    private val manager = m.field(repositoryName, "wifiManager", "android.net.wifi.WifiManager")
    private val trackerManager = m.field(trackerName, "mWifiManager", "android.net.wifi.WifiManager")
    private val worker = m.field(trackerName, "mWorkerHandler", "android.os.Handler")
    private val initialized = m.field(trackerName, "mIsInitialized", "boolean")
    private val scanner = m.field(trackerName, "mScanner")
    private val started = m.field(scanner.type.name, "mIsStartedState", "boolean")
    private val connected = m.field(trackerName, "mConnectedWifiEntry", entryName)
    private val merged = m.field(trackerName, "mMergedCarrierEntry", mergedName)
    private val entryNetwork = m.field(entryName, "mNetwork", "android.net.Network")
    private val isDefault = m.method(entryName, "isDefaultNetwork", "boolean")
    private val isPrimary = m.method(entryName, "isPrimaryNetwork", "boolean")
    private val primaryModel = m.optional(repositoryName, "toPrimaryWifiNetworkModel", modelName, entryName)
    private val model = if (primaryModel == null) m.method(repositoryName, "toWifiNetworkModel", modelName, entryName) else null
    private val inactive = m.field(repositoryName, "WIFI_NETWORK_DEFAULT").get(null)
    private val snapshots = runCatching { snapshotFactory(m) }
    private val lock = Any()
    private val active = HashSet<ReadOwner>()
    private inner class ReadOwner : AutoCloseable {
        var lease: AutoCloseable? = null
        var releaseFailure: Throwable? = null
        override fun close() {
            try { requireNotNull(lease).close() }
            catch (failure: Throwable) { releaseFailure = failure; throw failure }
            // The reservation and its lease survive a failed close, including callback cleanup.
            synchronized(lock) { active.remove(this) }
        }
    }
    private fun acquire(): ReadOwner {
        val owner = ReadOwner()
        synchronized(lock) {
            if (active.size >= capacity) throw RejectedExecutionException("Wi-Fi 原队列读取已满")
            active += owner
        }
        try { owner.lease = retain() }
        catch (failure: Throwable) { synchronized(lock) { active.remove(owner) }; throw failure }
        return owner
    }
    init { require(capacity > 0); check(modelType.isInstance(inactive)) }
    val idle: Boolean get() = synchronized(lock) { active.isEmpty() }
    private fun unavailable(): Nothing = throw CapabilityUnavailable("Wi-Fi 原始 Tracker 未运行、未初始化或读取期间已变化")

    fun capture(repository: Any, defaultNetwork: (() -> Any?)? = null): Read {
        checkMain()
        if (!repositoryType.isInstance(repository)) unavailable()
        val original = tracker.get(repository)
        if (!trackerType.isInstance(original)) unavailable()
        val originalManager = manager.get(repository) ?: unavailable()
        val originalTrackerManager = trackerManager.get(original) ?: unavailable()
        val originalWorker = worker.get(original) ?: unavailable()
        val originalScanner = scanner.get(original) ?: unavailable()
        val wasStarted = started.getBoolean(originalScanner)
        fun sourceCurrent() {
            if (tracker.get(repository) !== original || manager.get(repository) !== originalManager ||
                trackerManager.get(original) !== originalTrackerManager || worker.get(original) !== originalWorker ||
                scanner.get(original) !== originalScanner || started.getBoolean(originalScanner) != wasStarted) unavailable()
        }
        sourceCurrent()
        if (!wasStarted) {
            val readDefault = defaultNetwork ?: throw CapabilityUnavailable("Wi-Fi 临时快照缺少已认证默认网络通道")
            val temporary = snapshots.getOrElse {
                throw CapabilityUnavailable("Wi-Fi 临时快照契约未匹配：${it.message}")
            }.capture(requireNotNull(original))
            return Read(evaluate = { timeoutMs ->
                require(timeoutMs >= 0)
                // A reservation has its own identity even if retain returns a shared lease.
                // Cancellation cannot release it before the original synchronous call returns.
                acquire().use {
                    sourceCurrent()
                    temporary.evaluate(readDefault) { owned ->
                        // The temporary entries are exclusively owned and need no queue barrier.
                        map(repository, Entries(connected.get(owned), merged.get(owned)))
                    }.also { sourceCurrent() }
                }
            }, validate = { checkMain(); sourceCurrent(); temporary.validate() })
        }
        fun entries(): Entries {
            sourceCurrent()
            if (!initialized.getBoolean(original)) unavailable()
            val normal = connected.get(original)
            val carrier = merged.get(original)
            if ((normal != null && !entryType.isInstance(normal)) || (carrier != null && !mergedType.isInstance(carrier))) unavailable()
            return Entries(normal, carrier)
        }
        return Read(evaluate = { timeoutMs ->
            require(timeoutMs >= 0)
            val owner = acquire()
            var transferred = false
            try {
                val tasks = queue(originalWorker)
                tasks.whenClosed(owner::close)
                transferred = true
                tasks.use {
                    // onStart posts initialization on main before this borrowed-queue barrier.
                    val captured = await(tasks.submit { entries() }, timeoutMs)
                    // isDefaultNetwork may traverse VPN capabilities via Binder. The original
                    // mapper can read WifiManager too; neither runs on main/the tracker worker.
                    val selected = captured.merged?.takeIf { isDefault.call(it) == true } ?: captured.connected
                    val network = selected?.let { synchronized(it) { entryNetwork.get(it) } }
                    val value = if (selected == null) inactive else if (primaryModel != null) {
                        primaryModel.call(repository, selected)
                    } else if (isPrimary.call(selected) == true) {
                        requireNotNull(model).call(repository, selected)
                    } else inactive
                    if (!modelType.isInstance(value)) unavailable()
                    await(tasks.submit {
                        val after = entries()
                        if (after.connected !== captured.connected || after.merged !== captured.merged) unavailable()
                    }, timeoutMs)
                    if (selected != null && synchronized(selected) { entryNetwork.get(selected) } != network) unavailable()
                    Snapshot(requireNotNull(value), network)
                }
            } finally { if (!transferred) owner.close() }
        }, validate = { checkMain(); sourceCurrent() })
    }

    private fun map(repository: Any, captured: Entries): Snapshot {
        if ((captured.connected != null && !entryType.isInstance(captured.connected)) ||
            (captured.merged != null && !mergedType.isInstance(captured.merged))) unavailable()
        val selected = captured.merged?.takeIf { isDefault.call(it) == true } ?: captured.connected
        val network = selected?.let { synchronized(it) { entryNetwork.get(it) } }
        val value = if (selected == null) inactive else if (primaryModel != null) {
            primaryModel.call(repository, selected)
        } else if (isPrimary.call(selected) == true) {
            requireNotNull(model).call(repository, selected)
        } else inactive
        if (!modelType.isInstance(value)) unavailable()
        if (selected != null && synchronized(selected) { entryNetwork.get(selected) } != network) unavailable()
        return Snapshot(requireNotNull(value), network)
    }

    private fun <T> await(task: SystemBarTasks.Task<T>, timeoutMs: Long): T = try {
        task.future.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (failure: ExecutionException) { throw (failure.cause ?: failure) }
    catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: InvocationTargetException) { throw failure.targetException }
