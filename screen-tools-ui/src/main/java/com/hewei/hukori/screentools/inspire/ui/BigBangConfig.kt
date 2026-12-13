package com.hewei.hukori.screentools.inspire.ui

import android.content.Context

class BigBangConfig(private val context: Context) {
    private val Number.dp2px: Float get() = toFloat() * context.resources.displayMetrics.density
    val actionBarMargin = 5f.dp2px.toInt()
    val itemPaddingH = 6f.dp2px.toInt()
    val itemPaddingTop = 0
    val itemPaddingBottom = 0
    val mActionBarTopHeight = 22f.dp2px.toInt()
    val mActionBarBottomHeight = 52f.dp2px.toInt()
    val bottomSpaceHeight = 30f.dp2px.toInt()
    val showSection = true

    var mLineSpace = 3f.dp2px.toInt()
    var mItemSpace = 2f.dp2px.toInt()


}
