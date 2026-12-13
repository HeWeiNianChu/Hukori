package com.hewei.hukori.hook

/** Scalar snapshots from one SystemUI main-thread read. Unknowns are never treated as closed. */
internal object NotificationPanelVisibility {
    fun legacy(fraction: Float?, barState: Int?, dozing: Boolean?, dragDown: Float?,
        qsHeight: Float?, qsMin: Float?, qsMax: Float?, fixed: Boolean, independent: Boolean,
        centerOpen: Boolean?): Pair<Boolean?, Boolean?> {
        var shade = when {
            dozing == true -> false
            barState == 1 -> dragDown?.let { it > 0f }
            barState == null -> null
            else -> fraction?.let { it > 0f }
        }
        var qs = if (qsHeight != null && qsMin != null && qsMax != null && qsMax > qsMin)
            qsHeight > qsMin && dozing != true && (barState == 1 || shade != false) else null
        if (fixed) qs = shade
        if (independent) qs = centerOpen else if (qs == true) shade = true
        return shade to qs
    }
}
