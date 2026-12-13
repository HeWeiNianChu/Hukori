package com.hewei.hukori.validation

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Sample the rendered window, not only layout bounds: a fading background can pass geometry checks. */
internal object NodeSurfaceFrameChecks {
    fun check(activity: Activity, directory: File, name: String, initial: Rect, rowHeight: Int,
        radius: Int, inserting: Boolean = false, change: () -> Unit) {
        val area = Rect(initial).apply { if (inserting) bottom += rowHeight; inset(-2, -2) }
        val frames = mutableListOf<Pair<Long, Bitmap>>()
        fun frame(): Bitmap {
            val bitmap = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
            val done = CountDownLatch(1)
            var result = -1
            PixelCopy.request(activity.window, area, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
            check(done.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS) { "PixelCopy failed: $result" }
            return bitmap
        }
        val before = frame()
        val report = JSONArray()
        val errors = mutableListOf<String>()
        try {
            val start = SystemClock.uptimeMillis()
            change()
            do {
                frames += (SystemClock.uptimeMillis() - start) to frame()
            } while (SystemClock.uptimeMillis() - start < 600 && frames.size < 40)
            val color = before.getPixel(area.width() - 6, radius + 2)
            val finalInteriorBottom = initial.height() - (if (inserting) 0 else rowHeight) - radius
            fun distance(a: Int, b: Int) = maxOf(abs(Color.red(a)-Color.red(b)), abs(Color.green(a)-Color.green(b)), abs(Color.blue(a)-Color.blue(b)))
            fun bottom(bitmap: Bitmap): Int = (radius + 3 until bitmap.height).first { y ->
                distance(bitmap.getPixel(6,y), color) > 3
            }
            val originalBottom = bottom(before)
            fun save(bitmap: Bitmap, file: String) = File(directory, file).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            save(before, "$name-before.png")
            frames.forEachIndexed { index, (time, bitmap) ->
                // These blank side strips are inside the section in every frame, even at its final height.
                var exposed = 0
                for (y in radius + 3 until finalInteriorBottom) for (x in listOf(6, bitmap.width-7)) {
                    if (distance(bitmap.getPixel(x,y), color) > 3) exposed++
                }
                // The top remains at the same position when deleting the last/only row. Its entire
                // rounded outline must match the original, including when the row is shorter than the radius.
                var corners = 0
                for (y in 0 until radius + 2) for (edge in listOf(0, bitmap.width-radius-2)) {
                    for (x in edge until edge + radius + 2) {
                        if (distance(bitmap.getPixel(x,y), before.getPixel(x,y)) > 5) corners++
                    }
                }
                val shift = bottom(bitmap) - originalBottom
                var bottomCorners = 0
                for (y in initial.height() + 1 - radius until initial.height() + 4) {
                    if (y + shift !in 0 until bitmap.height) continue
                    for (edge in listOf(0, bitmap.width-radius-3)) for (x in edge until edge+radius+3) {
                        if (distance(bitmap.getPixel(x,y+shift), before.getPixel(x,y)) > 5) bottomCorners++
                    }
                }
                report.put(JSONObject().put("ms",time).put("exposedPixels",exposed).put("changedCornerPixels",corners)
                    .put("bottomShift",shift).put("changedBottomCornerPixels",bottomCorners))
                save(bitmap, "$name-${index.toString().padStart(2,'0')}.png")
                if (exposed > 0 || corners > 8 || bottomCorners > 12)
                    errors += "frame $index (${time}ms): exposed=$exposed corners=$corners bottomCorners=$bottomCorners"
            }
            File(directory, "$name-frames.json").writeText(JSONObject().put("bounds",initial.toShortString())
                .put("heightChange",if (inserting) rowHeight else -rowHeight).put("radius",radius).put("frames",report).toString(2))
            check(frames.size >= 5) { "Too few rendered frames: ${frames.size}" }
            val shifts = (0 until report.length()).map { report.getJSONObject(it).getInt("bottomShift") }
            val expected = if (inserting) rowHeight else -rowHeight
            check(abs(shifts.last() - expected) <= 2) { "$name wrong final height: $shifts, expected=$expected" }
            check(shifts.count { abs(it) in 3 until rowHeight-3 } >= 2) { "$name has no intermediate frames: $shifts" }
            check(shifts.zipWithNext().all { (a,b) -> if (inserting) b >= a-2 else b <= a+2 }) { "$name bounced: $shifts" }
            check(errors.isEmpty()) { "$name surface changed during transition: ${errors.joinToString()}" }
        } finally {
            before.recycle()
            frames.forEach { it.second.recycle() }
        }
    }
}
