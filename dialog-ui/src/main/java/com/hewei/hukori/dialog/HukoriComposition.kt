package com.hewei.hukori.dialog

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.*

/** Owns the recomposer and its effect jobs, including non-interruptible background icon reads. */
internal class HukoriComposition(context: Context, private val ui: Handler,
    private val failed: (Throwable) -> Unit, private val retired: () -> Unit) : AutoCloseable {
    private val job = SupervisorJob()
    private val recomposer: Recomposer
    val view: ComposeView
    private var disposed = false
    private var closing = false
    private var notified = false
    val isRetired get() = disposed && job.isCompleted

    init {
        check(Looper.myLooper() === ui.looper)
        var createdRecomposer: Recomposer? = null
        var createdView: ComposeView? = null
        try {
            val scope = CoroutineScope(AndroidUiDispatcher.CurrentThread + job + CoroutineExceptionHandler { _, error ->
                if (!ui.post { report(error) }) android.util.Log.e("HukoriComposition", "Window Looper unavailable", error)
            })
            recomposer = Recomposer(scope.coroutineContext).also { createdRecomposer = it }
            view = ComposeView(context).also { createdView = it; it.setParentCompositionContext(recomposer) }
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
        } catch (error: Throwable) {
            runCatching { createdView?.disposeComposition() }.onFailure(error::addSuppressed)
            runCatching { createdRecomposer?.cancel() }.onFailure(error::addSuppressed)
            job.cancel()
            throw error
        }
    }
    private fun report(error: Throwable) {
        runCatching { failed(error) }.onFailure { android.util.Log.e("HukoriComposition", "Failure callback failed", it) }
    }
    fun content(content: @Composable () -> Unit) {
        check(Looper.myLooper() === ui.looper && !closing)
        view.setContent(content)
    }
    override fun close() {
        check(Looper.myLooper() === ui.looper)
        if (!closing) {
            closing = true
            job.invokeOnCompletion { postRetired() }
        }
        try { if (!disposed) { view.disposeComposition(); disposed = true } }
        finally { try { recomposer.cancel() } finally { job.cancel() } }
        // Always notify on a later owner turn: cleanup must finish unwinding before a new window.
        if (isRetired) postRetired()
    }
    private fun postRetired() {
        if (!ui.post { notifyRetired() }) android.util.Log.e("HukoriComposition", "Window Looper stopped before composition retirement")
    }
    private fun notifyRetired() {
        if (isRetired && !notified) runCatching { retired(); notified = true }.onFailure(::report)
    }
}
