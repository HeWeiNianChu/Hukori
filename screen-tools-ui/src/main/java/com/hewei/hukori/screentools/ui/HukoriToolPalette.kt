package com.hewei.hukori.screentools.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import com.google.android.material.color.MaterialColors
import com.google.android.material.R as MaterialR
import com.hewei.hukori.model.AppearancePreferences

internal interface HukoriAppearanceContext {
    val appearance: AppearancePreferences
}

internal fun Context.hukoriAppearance(): AppearancePreferences? {
    var current: Context? = this
    while (current != null) {
        if (current is HukoriAppearanceContext) return current.appearance
        current = (current as? ContextWrapper)?.baseContext
    }
    return null
}

/** Resolved from this window's themed/display context, never from an application singleton. */
class HukoriToolPalette(context: Context) {
    private val appearance = context.hukoriAppearance()
    private val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val pureBlack = isDark && appearance?.pureBlack == true
    private val customAccent = appearance?.accentColorHex?.takeIf { it.isNotBlank() }?.let { runCatching { Color.parseColor(it) }.getOrNull() }

    val primaryColor = customAccent ?: MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, "screen tool primary")
    val inversePrimaryColor = MaterialColors.getColor(context, MaterialR.attr.colorPrimaryInverse, "screen tool inverse primary")
    val onPrimaryContainerColor = MaterialColors.getColor(context, MaterialR.attr.colorOnPrimaryContainer, "screen tool on primary")
    val secondaryContainerColor = MaterialColors.getColor(context, MaterialR.attr.colorSecondaryContainer, "screen tool secondary")
    val onSurfaceColor = MaterialColors.getColor(context, MaterialR.attr.colorOnSurface, "screen tool on surface")
    val onSurfaceVariantColor = MaterialColors.getColor(context, MaterialR.attr.colorOnSurfaceVariant, "screen tool on surface variant")
    val inverseOnSurfaceColor = MaterialColors.getColor(context, MaterialR.attr.colorOnSurfaceInverse, "screen tool inverse surface")
    val surfaceContainerColor = if (pureBlack) Color.BLACK else MaterialColors.getColor(context, MaterialR.attr.colorSurfaceContainer, "screen tool surface")
    val surfaceContainerHighColor = if (pureBlack) 0xFF0E0E0E.toInt() else MaterialColors.getColor(context, MaterialR.attr.colorSurfaceContainerHigh, "screen tool high surface")
    val surfaceContainerHighestColor = if (pureBlack) 0xFF1A1A1A.toInt() else MaterialColors.getColor(context, MaterialR.attr.colorSurfaceContainerHighest, "screen tool highest surface")
    val outlineColor = MaterialColors.getColor(context, MaterialR.attr.colorOutline, "screen tool outline")
}
