package com.hewei.hukori.screenshot.selection

import android.content.Context
import android.content.res.Resources
import com.google.android.material.color.MaterialColors
import com.google.android.material.R

/** The source uses these same Material color roles. Resolve against the owned window theme. */
internal class SelectionPalette(private val context: Context) {
    fun refreshTheme() {
        if(android.os.Build.VERSION.SDK_INT>=31) {
            val dark=context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK==android.content.res.Configuration.UI_MODE_NIGHT_YES
            context.theme.applyStyle(if(dark)R.style.ThemeOverlay_Material3_DynamicColors_Dark else R.style.ThemeOverlay_Material3_DynamicColors_Light,true)
        }
    }
    init { refreshTheme() }
    private fun color(attr: Int) = MaterialColors.getColor(context, attr, "HukoriScreenshot")
    val primaryColor get() = color(androidx.appcompat.R.attr.colorPrimary)
    val secondaryContainerColor get() = color(R.attr.colorSecondaryContainer)
    val surfaceContainerHighColor get() = color(R.attr.colorSurfaceContainerHigh)
    val surfaceContainerHighestColor get() = color(R.attr.colorSurfaceContainerHighest)
    val onSurfaceVariantColor get() = color(R.attr.colorOnSurfaceVariant)
    val outlineColor get() = color(R.attr.colorOutline)
    val onSurfaceColor get() = color(R.attr.colorOnSurface)
}
internal fun Context.dp2px(dp: Float): Float = dp * resources.displayMetrics.density
internal fun android.view.View.dp2px(dp: Float): Float = dp * resources.displayMetrics.density
internal val Number.dp2px: Float get() = toFloat() * Resources.getSystem().displayMetrics.density
