package com.hewei.hukori.screentools.inspire

import android.graphics.Rect

/** Detached value snapshot. No AccessibilityNodeInfo or service token is retained by a tool. */
data class ScreenContentNode(val bound: Rect, val content: String?)
