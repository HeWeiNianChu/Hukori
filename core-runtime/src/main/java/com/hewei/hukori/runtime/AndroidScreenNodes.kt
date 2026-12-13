package com.hewei.hukori.runtime

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

/** Copies values while the node is alive; no Android handles escape to scripts or rule contexts. */
object AndroidScreenNodes {
    fun rect(value: Rect) = ScreenRect(value.left, value.top, value.right, value.bottom)
    fun copy(node: AccessibilityNodeInfo, window: ScreenWindow, id: Long, parentId: Long?, children: List<Long>, depth: Int, order: Int,
        projection: ScreenProjection = ScreenProjection.FULL, toolTextMetadata: Boolean = false): ScreenNode {
        val screen = Rect().also(node::getBoundsInScreen)
        val visibleRegions = window.visibleRegions.mapNotNull { r ->
            val left = maxOf(r.left, screen.left); val top = maxOf(r.top, screen.top)
            val right = minOf(r.right, screen.right); val bottom = minOf(r.bottom, screen.bottom)
            if(left < right && top < bottom) ScreenRect(left, top, right, bottom) else null
        }
        val visible = node.isVisibleToUser && visibleRegions.isNotEmpty()
        if(projection != ScreenProjection.FULL) return ScreenNode(id.toString(), window.id, window.generation,
            parentId = parentId?.toString(), depth = depth, order = order,
            packageName = node.packageName?.toString().orEmpty().ifEmpty { window.packageName },
            viewId = node.viewIdResourceName, className = node.className?.toString(), text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(), hintText = node.hintText?.toString(),
            boundsInScreen = rect(screen), visibleRegions = visibleRegions, visible = visible)
        @Suppress("DEPRECATION") val parent = Rect().also(node::getBoundsInParent)
        val inWindow = if(Build.VERSION.SDK_INT >= 34) Rect().also(node::getBoundsInWindow).let(::rect) else null
        val charBounds = @Suppress("DEPRECATION") (node.extras.getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY))?.map {
            (it as? RectF)?.let { r -> ScreenRect(kotlin.math.floor(r.left).toInt(), kotlin.math.floor(r.top).toInt(), kotlin.math.ceil(r.right).toInt(), kotlin.math.ceil(r.bottom).toInt()) }
        }
        fun safeExtras() = buildJsonObject {
            for(key in node.extras.keySet().sorted().take(64)) {
                if(key == AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY) continue
                @Suppress("DEPRECATION") val v = node.extras.get(key)
                when(v) {
                    is String -> put(key, v.take(8192)); is CharSequence -> put(key, v.toString().take(8192))
                    is Boolean -> put(key,v); is Int -> put(key,v); is Long -> put(key,v.toString()); is Float -> if(v.isFinite()) put(key,v)
                    is Double -> if(v.isFinite()) put(key,v)
                }
            }
            if (toolTextMetadata && !node.isPassword) {
                val native = node.text as? android.text.Spanned
                if (native != null && native.length <= 65_536) put("hukoriToolLinks", buildJsonArray {
                    native.getSpans(0, native.length, android.text.style.URLSpan::class.java).take(128).forEach { span ->
                        val start = native.getSpanStart(span); val end = native.getSpanEnd(span)
                        val url = span.url
                        if (start >= 0 && end in (start + 1)..native.length && !url.isNullOrBlank() && url.length <= 8192)
                            add(buildJsonObject { put("url", url); put("start", start); put("end", end) })
                    }
                })
            }
        }
        return ScreenNode(id.toString(), window.id, window.generation, parentId?.toString(), children.map(Long::toString), depth, order,
            node.packageName?.toString().orEmpty().ifEmpty { window.packageName }, node.viewIdResourceName, node.className?.toString(),
            node.text?.toString(), node.contentDescription?.toString(), node.hintText?.toString(),
            if(Build.VERSION.SDK_INT >= 30) node.stateDescription?.toString() else null, node.error?.toString(),
            if(Build.VERSION.SDK_INT >= 28) node.tooltipText?.toString() else null,
            rect(screen), rect(parent), inWindow,
            visibleRegions, visible, node.isEnabled, node.isClickable, node.isLongClickable, node.isScrollable, node.isEditable,
            node.isSelected, node.isCheckable, node.isChecked, node.isFocusable, node.isFocused, node.isAccessibilityFocused,
            node.isPassword, node.textSelectionStart, node.textSelectionEnd,
            node.actionList.associate { it.id.toString() to it.label?.toString() },
            node.collectionInfo?.let { c -> buildJsonObject { put("rowCount",c.rowCount); put("columnCount",c.columnCount); put("hierarchical",c.isHierarchical);put("selectionMode",c.selectionMode) } },
            node.collectionItemInfo?.let { c -> buildJsonObject { put("rowIndex",c.rowIndex);put("rowSpan",c.rowSpan);put("columnIndex",c.columnIndex);put("columnSpan",c.columnSpan);put("selected",c.isSelected) } },
            node.rangeInfo?.let { r -> buildJsonObject {put("type",r.type);put("min",r.min);put("max",r.max);put("current",r.current)} }, safeExtras(), characterBounds = charBounds)
    }
}
