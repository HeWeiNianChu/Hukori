package com.hewei.hukori.hook

import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.SystemBarObservation
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.*
import java.util.function.Consumer

/** IMMS's existing nav-button route removes both the IME frame and its local caption insets.
 * No WMS lock is acquired here. The hook reads one immutable request map under IMMS's own lock.
 */
internal class SystemBarIme(loader: ClassLoader,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
) : AutoCloseable {
    private val b = Bindings(loader)
    private val executor = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(32),
        { r -> Thread(r, "HukoriBarIme").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val tasks = SystemBarTasks({ executor.execute(it); true }, { executor.remove(it) }, 32)
    private val dumpExecutor = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(8),
        { r -> Thread(r, "HukoriBarImeRead").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val dumps = SystemBarTasks({ dumpExecutor.execute(it); true }, { dumpExecutor.remove(it) }, 8)
    private val sendExecutor = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(8),
        { r -> Thread(r, "HukoriBarImeDumpSend").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val sends = SystemBarTasks({ sendExecutor.execute(it); true }, { sendExecutor.remove(it) }, 8)
    private val pipes = ConcurrentHashMap.newKeySet<Array<ParcelFileDescriptor>>()
    private val pendingRestores = LinkedHashSet<Key>() // IME executor only
    @Volatile private var hookFailure: String? = null
    internal data class Key(val user: Int, val display: Int)
    @Volatile private var overrides: Set<Key> = emptySet()
    @Volatile private var closing = false
    private var hook: AutoCloseable? = null
    private var restored = false
    private var restoreTask: SystemBarTasks.Task<Unit>? = null
    val available: Boolean get() = b.flags != null
    val idle: Boolean get() = tasks.idle && dumps.idle && sends.idle && pipes.isEmpty()

    fun prepare() {
        if (!available) { b.requireNoRenderer(); return }
        if (hook != null) return
        val method = b.m.verifyHooks().getValue("imeFlags")
        hook = install(method, "hukori.systemBars.imeFlags", XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            if (closing || overrides.isEmpty() || chain.thisObject !== b.service) result else try {
                val key = b.key(chain.args.firstOrNull())
                if (key in overrides) (result as Int) and 1.inv() else result
            } catch (failure: Throwable) {
                hookFailure = "输入法系统栏控制失败：${failure.javaClass.simpleName}"
                result // Never throw our failure into IMMS; the command reports it on its lane.
            }
        })
    }

    fun configure(user: Int, display: Int, controlled: Boolean): CompletableFuture<Unit> {
        if (!available) return try { b.requireNoRenderer(); CompletableFuture.completedFuture(Unit) }
            catch (failure: Throwable) { CompletableFuture<Unit>().also { it.completeExceptionally(failure) } }
        return try { tasks.submit {
            check(!closing) { "输入法系统栏控制已退出" }
            val key = Key(user, display)
            if ((key in overrides) != controlled) {
                val next = overrides.toMutableSet()
                if (controlled) { check(next.size < 32); next += key } else next -= key
                overrides = next.toSet()
                pendingRestores += key
                hookFailure = null
                try {
                    b.refresh(key)
                    hookFailure?.let { throw CapabilityUnavailable(it) }
                    if (!controlled) pendingRestores -= key
                } catch (failure: Throwable) {
                    // Stop forcing a value after a failed submission; retain the key until Android
                    // has been explicitly refreshed, including refresh failures during close.
                    overrides = overrides - key
                    try { b.refresh(key); pendingRestores -= key }
                    catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                    throw failure
                }
            } else if (!controlled && key in pendingRestores) {
                b.refresh(key); pendingRestores -= key
            }
        }.future } catch (failure: Throwable) { CompletableFuture<Unit>().also { it.completeExceptionally(failure) } }
    }

    /** One demand read, with a bounded pipe. No dump content is logged, persisted or exposed. */
    fun read(user: Int, display: Int): SystemBarObservation {
        if (!available) return try { b.requireNoRenderer(); SystemBarObservation(false, false) }
            catch (failure: Throwable) { SystemBarObservation(null, null, failure.message) }
        check(!closing)
        val key = Key(user, display)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
        var targetRead: SystemBarTasks.Task<IBinder?>? = null
        fun target(): IBinder? {
            val task = sends.submit { b.target(key) }.also { targetRead = it }
            return task.future.get((deadline - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS)
        }
        val binder = try { target() ?: return SystemBarObservation(false, false) }
            catch (failure: Throwable) {
                targetRead?.cancelQueued()
                return SystemBarObservation(null, null, "输入法状态来源尚不可读：${failure.javaClass.simpleName}")
            }
        val pipe = ParcelFileDescriptor.createReliablePipe()
        pipes += pipe
        var reading: SystemBarTasks.Task<SystemBarObservation>? = null
        var sending: SystemBarTasks.Task<Unit>? = null
        try {
            check(!closing)
            reading = dumps.submit {
                ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
                    SystemBarImeDump.read(input)
                }
            }
            sending = sends.submit {
                try { binder.dumpAsync(pipe[1].fileDescriptor, emptyArray()) }
                finally { pipe[1].close() }
            }
            sending.future.get((deadline - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS)
            val value = reading.future.get((deadline - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS)
            check(target() === binder && !closing) { "输入法在读取期间已切换" }
            return value
        } catch (failure: Throwable) {
            return SystemBarObservation(null, null, "输入法导航栏实际状态尚不可读：${failure.javaClass.simpleName}")
        } finally {
            closePipe(pipe)
            reading?.cancelQueued(); sending?.cancelQueued(); targetRead?.cancelQueued()
        }
    }
    private fun closePipe(pipe: Array<ParcelFileDescriptor>) {
        var failure: Throwable? = null
        pipe.forEach { try { it.close() } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
        if (failure == null) pipes.remove(pipe)
    }

    override fun close() {
        closing = true
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) { try { block() } catch (t: Throwable) {
            if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t)
        } }
        attempt { if (!restored) {
            val task = restoreTask ?: tasks.submit {
                pendingRestores += overrides
                overrides = emptySet()
                var error: Throwable? = null
                pendingRestores.toList().forEach { key -> try { b.refresh(key); pendingRestores -= key }
                    catch (t: Throwable) { if (error == null) error = t else error!!.addSuppressed(t) } }
                error?.let { throw it }
                Unit
            }.also { restoreTask = it }
            try { task.future.get(3, TimeUnit.SECONDS); restored = true }
            catch (t: Throwable) { if (task.future.isDone) restoreTask = null; throw t }
        } }
        // Unhook is independent of a pending refresh; after unhook, refresh sends Android's flags.
        attempt { hook?.close(); hook = null }
        pipes.toList().forEach(::closePipe)
        attempt { dumps.close() }; attempt { sends.close() }
        dumpExecutor.shutdown(); sendExecutor.shutdown()
        if (restored && hook == null) {
            attempt { tasks.close() }; executor.shutdown()
            attempt { check(tasks.awaitClosed(2000) && dumps.awaitClosed(2000) && sends.awaitClosed(2000) &&
                executor.awaitTermination(2, TimeUnit.SECONDS) && dumpExecutor.awaitTermination(2, TimeUnit.SECONDS) &&
                sendExecutor.awaitTermination(2, TimeUnit.SECONDS) && pipes.isEmpty()) { "输入法系统栏工作尚未退出" } }
        }
        failure?.let { throw it }
    }

    internal class Bindings(val m: SystemBarMembers) {
        constructor(loader: ClassLoader) : this(SystemBarMembers(loader))
        private val owner = "com.android.server.inputmethod.InputMethodManagerService"
        private val data = "com.android.server.inputmethod.UserData"
        val flags = m.optional(owner, "getInputMethodNavButtonFlagsLocked", "int", data)
            ?: m.optional(owner, "getInputMethodNavButtonFlagsLocked", "int")
        fun requireNoRenderer() {
            // Android 10–12 InputMethodService has no framework-local gesture navigation renderer.
            // Require the actual IMS declaration; a missing IMMS sample is not proof of absence.
            check(m.optionalType("android.inputmethodservice.InputMethodService") != null) { "缺少输入法实现，无法确认导航栏来源" }
            check(m.optionalField("android.inputmethodservice.InputMethodService", "mNavigationBarController") == null &&
                m.optionalType("android.inputmethodservice.NavigationBarController") == null) {
                "输入法导航栏控制接口尚未匹配"
            }
        }
        private val multiple = flags?.parameterCount == 1
        val service: Any? by lazy { if (flags == null) null else {
            val localType = m.type("com.android.server.inputmethod.InputMethodManagerInternal")
            val local = m.type("com.android.server.LocalServices").getDeclaredMethod("getService", Class::class.java).invoke(null, localType)
            val outer = m.field(requireNotNull(local).javaClass.name, "this\$0", owner).get(local)
            requireNotNull(outer).also { check(m.type(owner).isInstance(it)) }
        } }
        private val imfLock = if (flags != null) m.type("com.android.server.inputmethod.ImfLock") else null
        private val repository = if (multiple) m.field(owner, "mUserDataRepository") else null
        private val forAll = repository?.let { m.method(it.type.name, "forAllUserData", "void", "java.util.function.Consumer") }
        private val dataUser = if (multiple) m.field(data, "mUserId", "int") else null
        private val dataBinding = if (multiple) m.field(data, "mBindingController") else null
        private val display = if (multiple) m.optional(dataBinding!!.type.name, "getCurTokenDisplayId", "int")
            ?: m.method(dataBinding.type.name, "getCurDisplayId", "int")
            else if (flags != null) m.method(owner, "getCurTokenDisplayIdLocked", "int") else null
        private val currentUser = if (!multiple && flags != null) m.optionalField(owner, "mCurrentUserId", "int") else null
        private val settings = if (!multiple && flags != null && currentUser == null) m.field(owner, "mSettings") else null
        private val settingsUser = settings?.let { m.method(it.type.name, "getCurrentUserId", "int") }
        private val currentMethod = if (multiple) m.optional(dataBinding!!.type.name, "getCurMethod", "com.android.server.inputmethod.IInputMethodInvoker")
            ?: m.method(dataBinding.type.name, "getCurIme", "com.android.server.inputmethod.IInputMethodInvoker")
            else if (flags != null) m.method(owner, "getCurMethodLocked", "com.android.server.inputmethod.IInputMethodInvoker") else null
        private val targetBinder = if (flags != null) m.method("com.android.server.inputmethod.IInputMethodInvoker", "asBinder", "android.os.IBinder") else null
        private val send = if (multiple) m.method(owner, "sendOnNavButtonFlagsChangedLocked", "void", data)
            else if (flags != null) m.method(owner, "sendOnNavButtonFlagsChangedLocked", "void") else null
        init { flags?.let { m.hook("imeFlags", it) } }
        fun key(value: Any?): Key {
            val selected = if (multiple) dataUser!!.getInt(value) else currentUser?.getInt(service)
                ?: settingsUser!!.invoke(settings!!.get(service)) as Int
            val onDisplay = display!!.invoke(if (multiple) dataBinding!!.get(value) else service) as Int
            return Key(selected, onDisplay)
        }
        private fun selected(key: Key): Any? {
            if (!multiple) return service.takeIf { this.key(null) == key }
            var selected: Any? = null; var count = 0
            forAll!!.invoke(repository!!.get(service), Consumer<Any> { value ->
                check(++count <= 64) { "输入法用户数量超过上限" }
                if (this.key(value) == key) { check(selected == null); selected = value }
            })
            return selected
        }
        fun target(key: Key): IBinder? = synchronized(requireNotNull(imfLock)) {
            val selected = selected(key) ?: return@synchronized null
            val method = currentMethod!!.invoke(if (multiple) dataBinding!!.get(selected) else service) ?: return@synchronized null
            targetBinder!!.invoke(method) as IBinder
        }
        fun refresh(key: Key) {
            if (flags == null) return
            synchronized(requireNotNull(imfLock)) {
                val selected = selected(key) ?: return@synchronized
                if (multiple) send!!.invoke(service, selected) else send!!.invoke(service)
            }
        }
    }
}
