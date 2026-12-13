package com.hewei.hukori.screentools.ui

import android.content.Context
import com.google.android.material.color.MaterialColors
import com.google.android.material.R as MaterialR

/** Resolved from this window's themed/display context, never from an application singleton. */
class HukoriToolPalette(context: Context) {
    val primaryColor = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, "screen tool primary")
    val inversePrimaryColor = MaterialColors.getColor(context, MaterialR.attr.colorPrimaryInverse, "screen tool inverse primary")
    val onPrimaryContainerColor = MaterialColors.getColor(context, MaterialR.attr.colorOnPrimaryContainer, "screen tool on primary")
    val secondaryContainerColor = MaterialColors.getColor(context, MaterialR.attr.colorSecondaryContainer, "screen tool secondary")
    val onSurfaceColor = MaterialColors.getColor(context, MaterialR.attr.colorOnSurface, "screen tool on surface")
    val onSurfaceVariantColor = MaterialColors.getColor(context, MaterialR.attr.colorOnSurfaceVariant, "screen tool on surface variant")
    val inverseOnSurfaceColor = MaterialColors.getColor(context, MaterialR.attr.colorOnSurfaceInverse, "screen tool inverse surface")
    val surfaceContainerColor = MaterialColors.getColor(context, MaterialR.attr.colorSurfaceContainer, "screen tool surface")
    val surfaceContainerHighColor = MaterialColors.getColor(context, MaterialR.attr.colorSurfaceContainerHigh, "screen tool high surface")
    val surfaceContainerHighestColor = MaterialColors.getColor(context, MaterialR.attr.colorSurfaceContainerHighest, "screen tool highest surface")
    val outlineColor = MaterialColors.getColor(context, MaterialR.attr.colorOutline, "screen tool outline")
}
