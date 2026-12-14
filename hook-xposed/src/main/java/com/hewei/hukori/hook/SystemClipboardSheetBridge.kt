package com.hewei.hukori.hook

import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import com.hewei.hukori.dialog.SystemClipboardSheetHost
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Window policy and original task identity are prepared off the window Looper. */
internal class SystemClipboardSheetBridge(
    private val user: () -> Int,
    private val appearance: () -> AppearancePreferences,
    private val history: SystemClipboardHistoryService,
    private val controls: SystemControlService,
    private val host: SystemClipboardSheetHost,
    private val windows: HukoriWindowFactory,
    private val ui: HukoriRuntimeUi,
    loader: ClassLoader,
    private val report: (Throwable) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val operations = ConcurrentHashMap.newKeySet<RunToken>()
    private val io = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        { runnable -> ui.worker("hukori-clipboard-panel", runnable) }).apply { allowCoreThreadTimeOut(true) }
    private val services = ArrayList<SystemControlAccess.Service>()
    private val access = SystemControlAccess(loader)
    private val tasks by lazy {
        val am = access.service("activity", "android.app.IActivityManager").also(services::add)
        ApplicationTaskAccess(access, am) { it.also(services::add) }
    }
    private fun <T> work(action: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        try { io.execute { try { result.complete(action()) } catch (failure: Throwable) { result.completeExceptionally(failure) } } }
        catch (failure: Throwable) { result.completeExceptionally(failure) }
        return result
    }
    fun show(plan: SystemControlPlan, token: RunToken): Any {
        token.check(); check(!closed.get()); ui.checkReady()
        val selected = user()
        val panelToken = RunToken.forScope(selected.toLong())
        operations.add(panelToken)
        val wait = plan.text("waitResult") == "ON"
        val result = CompletableFuture<Any?>()
        val handle = AtomicReference<AutoCloseable?>()
        val cancellation = token.onCancellation { panelToken.cancelled = true; handle.get()?.close() }
        work {
            token.check(); check(selected == user() && !closed.get())
            val type = plan.text("windowType").toInt()
            windows.requireType(type, RuntimeWindowQuery())
            val config = history.request(selected, GlobalClipboardRequest(operation = "stats")).settings
            val target = runCatching { tasks.foreground() }.getOrNull()?.takeIf { it.user == selected }
            val click = plan.text("clickAction").let { if (it == "FOLLOW_SETTING") config.defaultClickAction else it }
            val options = SystemClipboardSheetHost.Options(selected, type,
                plan.text("capture").let { if (it == "FOLLOW_SETTING") config.capture else it } == "SECURE",
                plan.text("heightPercent").let { if (it == "FOLLOW_SETTING") config.heightPercent else it.toInt() }, plan.text("theme"), plan.text("initialTab"), click, appearance())
            val port = object : GlobalClipboardPort {
                override val userId get() = selected
                override fun iconContext(base: android.content.Context) = history.iconContext(selected)
                override fun request(request: GlobalClipboardRequest): GlobalClipboardReply {
                    check(selected == user() && !closed.get())
                    return controls.clipboardRequest(selected, request, panelToken)
                }
                override fun entry(id: String) = history.submit(selected) { it.get(id) ?: error("条目已删除") }.get(10, TimeUnit.SECONDS)
                override fun thumbnail(id: String) = ParcelFileDescriptor.AutoCloseInputStream(history.open(selected, id, "thumbnail")).use { BitmapFactory.decodeStream(it) }
                override fun observe(changed: (Long) -> Unit) = history.observe(selected, changed)
            }
            val owner = host.show(options, port, cancelApply = { panelToken.cancelled = true }, apply = { selection ->
                work {
                    panelToken.check(); check(selected == user() && !closed.get())
                    port.entry(selection.id)
                }.thenCompose { entry ->
                    val guard = InputTargetGuard { operation ->
                        operation.check()
                        selected == user() && target != null && tasks.foreground() == target
                    }
                    controls.applyClipboard(selected, entry, selection.paste && target != null,
                        false, panelToken, guard, copyOnNoFocus = true).thenApply { applied ->
                        val output = (applied as? Map<*, *>).orEmpty().entries.associate { it.key.toString() to it.value }
                        entry.asMap() + output + ("action" to "selected")
                    }
                }
            }, shown = {
                if (!wait) { result.complete(mapOf("action" to "shown")); cancellation.close() }
            }, selected = { selectedResult ->
                if (wait && result.complete(selectedResult)) cancellation.close()
            }, complete = { completed ->
                cancellation.close(); panelToken.cancelled = true; operations.remove(panelToken)
                completed.fold({ result.complete(it) }, { result.completeExceptionally(it); report(it) })
            })
            handle.set(owner)
            if (token.cancelled || closed.get()) owner.close()
        }.whenComplete { _, failure -> if (failure != null) {
            cancellation.close(); panelToken.cancelled = true; operations.remove(panelToken)
            result.completeExceptionally(failure)
        } }
        return ControlPending(result) { panelToken.cancelled = true; handle.get()?.close() }
    }
    fun reset() { operations.forEach { it.cancelled = true }; host.reset() }
    fun isIdle() = host.isIdle() && operations.isEmpty() && io.activeCount == 0 && io.queue.isEmpty()
    private val cleanupQueued = AtomicBoolean()
    private fun releaseServices() {
        if (io.isShutdown || !cleanupQueued.compareAndSet(false, true)) return
        work {
            var failure: Throwable? = null
            services.toList().forEach { service ->
                try { service.close(); services.remove(service) }
                catch (error: Throwable) {
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                }
            }
            failure?.let { throw it }
            io.shutdown()
        }.whenComplete { _, failure ->
            cleanupQueued.set(false)
            if (failure != null) report(failure)
        }
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            operations.forEach { it.cancelled = true }
            host.whenClosed(::releaseServices)
        } else if (host.isIdle()) {
            // A failed service close retains its owner for the next explicit retirement.
            releaseServices()
        }
        host.close()
    }
    fun awaitClosed(timeoutMs: Long) = io.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) && host.isIdle() && services.isEmpty()
}
