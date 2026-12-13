package com.hewei.hukori.screentools.settings.ui

import android.content.Context
import android.text.InputType
import android.widget.LinearLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

internal class LinkSettingsForm(context: Context) : LinearLayout(context) {
    private val Float.dp2px: Float get() = this * resources.displayMetrics.density

    init {
        orientation = VERTICAL
        setPadding(24f.dp2px.toInt(), 8f.dp2px.toInt(), 24f.dp2px.toInt(), 0)
    }

    fun field(hint: Int, value: String = "", multiline: Boolean = false): TextInputLayout {
        val input = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or if (multiline) {
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            } else InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 1
            maxLines = if (multiline) 4 else 1
            setText(value)
        }
        return TextInputLayout(context, null, com.google.android.material.R.attr.textInputStyle).apply {
            setHint(hint)
            setBoxCornerRadii(12f.dp2px, 12f.dp2px, 12f.dp2px, 12f.dp2px)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            addView(input, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            this@LinkSettingsForm.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 12f.dp2px.toInt()
            })
        }
    }
}
