package com.hewei.hukori.screentools.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Keeps the Material alert layout/buttons while the real window remains the Hukori lease. */
internal class HukoriToolDialog private constructor(
    context: Context,
    overlays: HukoriToolOverlays,
    title: CharSequence,
    message: CharSequence,
    positive: CharSequence,
    negative: CharSequence,
    private val dismissed: () -> Unit,
    private val confirmed: () -> Unit,
) : AutoCloseable {
    private var active = true
    private var popup: HukoriToolPopup? = null
    private val dialog: AlertDialog = MaterialAlertDialogBuilder(context)
        .setTitle(title).setMessage(message)
        .setNegativeButton(negative) { _, _ -> if (active) close() }
        .setPositiveButton(positive) { _, _ -> if (active) { close(); confirmed() } }
        .create()
    init {
        // create() installs the library's content only. Never show the dialog's own
        // window, which would otherwise escape the selected host/type and capture owner.
        dialog.create()
        val panel = requireNotNull(dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel))
        (panel.parent as ViewGroup).removeView(panel)
        val content = FrameLayout(dialog.context).apply {
            background = dialog.window?.decorView?.background?.constantState?.newDrawable(resources)
            addView(panel, FrameLayout.LayoutParams(-1, -2))
        }
        val width = minOf((360 * context.resources.displayMetrics.density).toInt(), context.resources.displayMetrics.widthPixels)
        val owner = HukoriToolPopup(overlays, content, width, -2, true)
        popup = owner
        owner.setOnDismissRequestedListener { active = false; content.clearFocus() }
        owner.setOnDismissListener { active = false; dialog.dismiss(); popup = null; dismissed() }
        try { owner.showCentered() }
        catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    override fun close() { active = false; popup?.dismiss(); dialog.dismiss(); popup = null }
    companion object {
        fun confirm(context: Context, overlays: HukoriToolOverlays, title: CharSequence, message: CharSequence,
                    positive: CharSequence, negative: CharSequence, dismissed: () -> Unit = {}, confirmed: () -> Unit) =
            HukoriToolDialog(context, overlays, title, message, positive, negative, dismissed, confirmed)
    }
}
