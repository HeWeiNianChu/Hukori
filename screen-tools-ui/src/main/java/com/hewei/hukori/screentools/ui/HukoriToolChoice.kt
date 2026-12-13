package com.hewei.hukori.screentools.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Material list content mounted in the selected tool window, including cancellation. */
internal class HukoriToolChoice(
    context: Context, overlays: HukoriToolOverlays, title: CharSequence, labels: List<CharSequence>,
    private val complete: (Int?) -> Unit,
) : AutoCloseable {
    private val ui = android.os.Handler(requireNotNull(android.os.Looper.myLooper()))
    private var active = true
    private var selected = false
    private var popup: HukoriToolPopup? = null
    private val dialog: AlertDialog = MaterialAlertDialogBuilder(context).setTitle(title)
        .setItems(labels.toTypedArray()) { _, index ->
            if (active) { selected = true; close(); complete(index) }
        }.setNegativeButton("取消") { _, _ -> close() }.create()
    init {
        require(labels.size in 1..128)
        dialog.create()
        val panel = requireNotNull(dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel))
        (panel.parent as ViewGroup).removeView(panel)
        val content = FrameLayout(dialog.context).apply {
            background = dialog.window?.decorView?.background?.constantState?.newDrawable(resources)
            addView(panel, FrameLayout.LayoutParams(-1,-2))
        }
        val owner = HukoriToolPopup(overlays, content, minOf((360 * context.resources.displayMetrics.density).toInt(),
            context.resources.displayMetrics.widthPixels), -2, true)
        popup = owner
        owner.setOnDismissRequestedListener { active = false }
        owner.setOnDismissListener { popup = null; dialog.dismiss(); if (!selected) complete(null) }
        try { owner.showCentered() } catch (error: Throwable) { try { close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }; throw error }
    }
    override fun close() { active = false; popup?.close(); popup = null; dialog.dismiss() }
    companion object {
        suspend fun select(context: Context, overlays: HukoriToolOverlays, title: CharSequence, labels: List<CharSequence>): Int? =
            suspendCancellableCoroutine { continuation ->
                val panel = HukoriToolChoice(context, overlays, title, labels) { if (continuation.isActive) continuation.resume(it) }
                continuation.invokeOnCancellation {
                    panel.ui.post { panel.close() }
                }
            }
    }
}
