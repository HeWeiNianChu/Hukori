package com.hewei.hukori.validation

import android.app.UiAutomation
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/** UI-only observation; a floating keyboard may still publish a nonzero bottom inset. */
internal class GestureImeGeometry private constructor(
    private val touchable: Region,
    val evidence: JSONObject,
    val docked: Boolean,
) {
    fun obscures(rect: Rect): Boolean = Region(touchable).apply { op(rect, Region.Op.INTERSECT) }.isEmpty.not()

    companion object {
        @Suppress("DEPRECATION")
        fun capture(automation: UiAutomation, screen: Rect, imeBottom: Int): GestureImeGeometry {
            val union = Region()
            val records = JSONArray()
            val windows = automation.windows
            try {
                check(windows.size <= 64) { "Unexpected window count; do not enumerate further" }
                windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.forEach { window ->
                    val region = Region()
                    if (Build.VERSION.SDK_INT >= 30) window.getRegionInScreen(region)
                    else { val bounds = Rect(); window.getBoundsInScreen(bounds); region.set(bounds) }
                    val rects = JSONArray()
                    val iterator = RegionIterator(region)
                    val rect = Rect()
                    while (iterator.next(rect)) {
                        check(rects.length() < 256) { "IME region budget exceeded" }
                        rects.put(JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                    }
                    records.put(JSONObject().put("id", window.id).put("touchableRegions", rects))
                    union.op(region, Region.Op.UNION)
                }
            } finally {
                // These are returned copies. API33 retired object pooling/recycle.
                if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
            }
            val imeTop = screen.bottom - imeBottom
            val above = Region(union).apply {
                op(Rect(screen.left, screen.top, screen.right, imeTop - 1), Region.Op.INTERSECT)
            }
            val docked = imeBottom > 0 && records.length() > 0 && !union.isEmpty && above.isEmpty &&
                union.bounds.top <= imeTop + 1 && union.bounds.bottom > imeTop
            return GestureImeGeometry(union, JSONObject().put("imeBottomPx", imeBottom)
                .put("imeTopPx", imeTop).put("screenBounds", screen.toShortString())
                .put("imeWindows", records).put("imeDocked", docked)
                .put("touchableAboveResizeBoundary", !above.isEmpty), docked)
        }
    }
}
