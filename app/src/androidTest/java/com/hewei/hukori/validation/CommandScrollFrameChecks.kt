package com.hewei.hukori.validation

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Inspect rendered pixels: lazy-layout/semantics bounds do not include Android stretch. */
internal object CommandScrollFrameChecks {
    fun check(runner: Instrumentation, directory: File, name: String, viewport: Rect,
        row: Rect, menu: Rect, up: Boolean) {
        fun capture() = requireNotNull(runner.uiAutomation.takeScreenshot())
        fun save(bitmap: Bitmap, label: String) = File(directory, "$name-$label.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        fun distance(a: Int, b: Int) = maxOf(abs(Color.red(a)-Color.red(b)), abs(Color.green(a)-Color.green(b)), abs(Color.blue(a)-Color.blue(b)))
        val before = capture()
        val marginX = row.left + 4
        val surface = before.getPixel(marginX, row.centerY())
        val canvas = before.getPixel(2, row.centerY())
        val surfaceTolerance = (distance(surface,canvas) / 3).coerceIn(1,6)
        check(distance(surface,canvas) > 3) { "Fixture needs visibly distinct surface and canvas" }
        val colors = mutableMapOf<Int, Int>()
        for (y in menu.top.coerceAtLeast(0) until menu.bottom.coerceAtMost(before.height)) {
            for (x in menu.left until menu.right) {
                val color = before.getPixel(x,y)
                if (maxOf(Color.red(color), Color.green(color), Color.blue(color)) - minOf(Color.red(color), Color.green(color), Color.blue(color)) > 70)
                    colors[color] = (colors[color] ?: 0) + 1
            }
        }
        val primary = requireNotNull(colors.maxByOrNull { it.value }) { "No colored node icon in $menu" }.key
        val report = JSONArray()
        val failures = mutableListOf<String>()
        fun inspect(bitmap: Bitmap, label: String) {
            var coloredRows = 0
            var outsideRows = 0
            // All blue nodes/buttons in this left strip must be backed by the section surface.
            // Headings have no blue icon here; exclude the viewport's glow/clip boundaries.
            for (y in viewport.top + 32 until viewport.bottom - 32) {
                val colored = (menu.left until menu.right step 2).any { x -> distance(bitmap.getPixel(x,y), primary) < 12 }
                if (colored) {
                    coloredRows++
                    if (distance(bitmap.getPixel(marginX,y), surface) > surfaceTolerance) outsideRows++
                }
            }
            check(coloredRows > 8) { "No visible nodes in $name/$label" }
            report.put(JSONObject().put("frame",label).put("coloredRows",coloredRows).put("outsideSurfaceRows",outsideRows))
            if (outsideRows > 2) failures += "$label: $outsideRows rows detached"
            save(bitmap,label)
        }
        save(before,"before")
        inspect(before,"resting")
        before.recycle()
        val start = SystemClock.uptimeMillis()
        val x = viewport.exactCenterX()
        val from = if (up) viewport.bottom - viewport.height() * .12f else viewport.top + viewport.height() * .12f
        val delta = viewport.height() * if (up) -.65f else .65f
        fun send(action: Int, y: Float) {
            val event = MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,x,y,0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { check(runner.uiAutomation.injectInputEvent(event,true)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN,from)
        try {
            for (step in 1..12) {
                send(MotionEvent.ACTION_MOVE, from + delta * step / 12)
                SystemClock.sleep(20)
                if (step % 3 == 0) capture().let { inspect(it,"drag-$step"); it.recycle() }
            }
            for (step in 1..4) {
                send(MotionEvent.ACTION_MOVE,from + delta * (1f - step * .04f))
                SystemClock.sleep(20)
                capture().let { inspect(it,"reverse-$step"); it.recycle() }
            }
        } finally { send(MotionEvent.ACTION_UP,from + delta * .84f) }
        for (step in 0..4) {
            SystemClock.sleep(40)
            capture().let { inspect(it,"release-$step"); it.recycle() }
        }
        File(directory,"$name.json").writeText(report.toString(2))
        check(failures.isEmpty()) { "$name: $failures" }
    }
}
