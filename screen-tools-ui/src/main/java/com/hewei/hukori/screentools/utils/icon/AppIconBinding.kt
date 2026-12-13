package com.hewei.hukori.screentools.utils.icon

import android.graphics.drawable.Drawable
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.gesture.ui.RoundImageTextView

/** Preserve the view's shape policy: global for lists, local configuration for wheels. */
internal fun RoundImageTextView.setAppIcon(icon: Drawable?, placeholder: Int = R.drawable.hukori_tools_baseline_image_24) {
    if (icon == null) setImageWithBackplate(placeholder, iconInset = (6 * resources.displayMetrics.density).toInt())
    else setImage(icon) // setImage clears tint and respects the view's existing shape policy.
}

