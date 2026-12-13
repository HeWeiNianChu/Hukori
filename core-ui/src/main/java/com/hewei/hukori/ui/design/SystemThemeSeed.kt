package com.hewei.hukori.ui.design

import android.content.Context
import android.os.Build
import androidx.compose.ui.graphics.Color

/** Same primary role as Material 3, without constructing a full dynamic color scheme. */
fun systemThemeSeed(context: Context, dark: Boolean): Color {
    val resource = when {
        Build.VERSION.SDK_INT >= 34 -> if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light
        Build.VERSION.SDK_INT >= 31 -> if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600
        else -> return HukoriBrandSeed
    }
    return Color(context.resources.getColor(resource, context.theme))
}
