package com.hewei.hukori.screentools.inspire.ui

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.databinding.HukoriToolsInspireEditSheetViewBinding

class InspireEditSheetView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private var active = true
    private val binding =
        HukoriToolsInspireEditSheetViewBinding.inflate(LayoutInflater.from(context), this, true)

    init {
        orientation = VERTICAL
    }

    fun bind(
        title: String,
        hint: String,
        scopeText: String,
        defaultText: String,
        onCancel: () -> Unit,
        onConfirm: (String) -> Unit,
    ) = with(binding) {
        this.title.text = title
        textInputLayout.hint = hint
        scopeValue.text = scopeText
        inputField.apply {
            inputType =
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(android.text.InputFilter.LengthFilter(com.hewei.hukori.model.ScreenToolWorkerProtocol.MAX_TEXT_UNITS))
            minLines = 5
            maxLines = 10
            isSingleLine = false
            setText(defaultText)
            setSelection(text?.length ?: 0)
        }
        btnCancel.setOnClickListener { if (active) onCancel() }
        btnConfirm.setOnClickListener {
            if (active) onConfirm(inputField.text?.toString().orEmpty())
        }
    }

    fun release() {
        active = false
        val token = binding.inputField.windowToken
        binding.inputField.clearFocus()
        if (token != null) context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
    }

    fun focusEditorAndShowKeyboard() {
        binding.inputField.post {
            if (!active || !isAttachedToWindow) return@post
            binding.inputField.requestFocus()
            binding.inputField.setSelection(binding.inputField.text?.length ?: 0)
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.inputField, InputMethodManager.SHOW_IMPLICIT)
        }
    }
}

/** Same editor sheet and explicit confirm/cancel boundary, inside the leased tool window. */
fun showInspireEditBottomSheet(
    context: Context,
    overlays: com.hewei.hukori.screentools.ui.HukoriToolOverlays,
    title: String,
    hint: String,
    scopeText: String,
    defaultText: String,
    disableDragToDismiss: Boolean = true,
    onConfirm: (String) -> Unit,
): AutoCloseable {
    val contentView = InspireEditSheetView(context)
    val popup = com.hewei.hukori.screentools.ui.HukoriToolPopup(overlays, contentView, -1, -2, true)
    var active = true
    fun close() {
        active = false
        val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
        cleanup.attempt { contentView.release() }
        cleanup.attempt { popup.dismiss() }
        cleanup.finish()
    }
    contentView.background = com.google.android.material.shape.MaterialShapeDrawable(
        com.google.android.material.shape.ShapeAppearanceModel.builder()
            .setTopLeftCornerSize(28f * context.resources.displayMetrics.density)
            .setTopRightCornerSize(28f * context.resources.displayMetrics.density).build()
    ).apply {
        fillColor = android.content.res.ColorStateList.valueOf(com.google.android.material.color.MaterialColors.getColor(
            context, com.google.android.material.R.attr.colorSurfaceContainerLow, "screen tool text sheet"))
    }
    contentView.bind(title, hint, scopeText, defaultText, ::close) { text ->
        if (active) { close(); onConfirm(text) }
    }
    popup.isOutsideTouchable = !disableDragToDismiss
    popup.setOnDismissRequestedListener { active = false; contentView.release() }
    popup.showBottomSheet()
    contentView.focusEditorAndShowKeyboard()
    return AutoCloseable { close() }
}
