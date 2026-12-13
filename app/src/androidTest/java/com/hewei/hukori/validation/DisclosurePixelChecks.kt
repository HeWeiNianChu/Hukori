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

/** Observe actual composited opacity without exposing animation internals to the fixture. */
internal object DisclosurePixelChecks {
    /** Both columns are copied from one presented frame, so no temporal alignment is possible. */
    fun compareHelp(activity: Activity, directory: File, id: String, area: Rect, columnOffset: Int,
        columnWidth: Int, change: (Boolean) -> Unit): JSONObject {
        val trace = JSONArray()
        val screenshots = mutableListOf<Bitmap>()
        var maximumDifference = 0
        var partialFrames = 0
        fun frame(): Bitmap {
            val bitmap = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
            val done = CountDownLatch(1); var result = -1
            PixelCopy.request(activity.window, area, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
            check(done.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
            return bitmap
        }
        // Fixture uses identical opaque colors in both columns. This checks the
        // applied graphics-layer alpha and clipping, rather than just state.alpha.
        try {
            for (target in listOf(false, true)) {
                change(target)
                val start = SystemClock.uptimeMillis()
                do {
                    val bitmap = frame()
                    var delta = 0; var partial = false
                    // Ignore glyph raster edges; the fixture includes a blank stripe.
                    val x = columnWidth - 8
                    for (y in 0 until bitmap.height) {
                        val a = bitmap.getPixel(x, y); val b = bitmap.getPixel(x + columnOffset, y)
                        delta = maxOf(delta, abs(Color.red(a) - Color.red(b)),
                            abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
                        if (Color.red(a) in 190..250) partial = true
                    }
                    if (partial) partialFrames++
                    maximumDifference = maxOf(maximumDifference, delta)
                    trace.put(JSONObject().put("target", target).put("elapsedMs", SystemClock.uptimeMillis()-start).put("maxChannelDifference", delta))
                    if (screenshots.size < 12 || delta > 5) screenshots += bitmap else bitmap.recycle()
                    check(delta <= 5) { "$id actual composed pixels differ: $delta / 255" }
                } while (SystemClock.uptimeMillis() - start < 650)
            }
            check(partialFrames > 1) { "No transitional help pixels captured" }
        } finally {
            screenshots.forEachIndexed { index, bitmap ->
                File(directory, "$id-$index.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            File(directory, "$id-pixels.json").writeText(JSONObject().put("area", area.toShortString())
                .put("columnOffset", columnOffset).put("columnWidth", columnWidth).put("frames", trace).toString(2))
        }
        return JSONObject().put("id", id).put("maxChannelDifference", maximumDifference)
            .put("partialFrames", partialFrames).put("status", "same-presented-frame PixelCopy comparison passed")
    }

    fun check(activity: Activity, directory: File, id: String, area: Rect, density: Float,
        change: (String) -> Unit): JSONObject {
        data class Sample(val image: Bitmap, val red: Int, val green: Int)
        fun frame(): Sample {
            val bitmap = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
            val done = CountDownLatch(1)
            var result = -1
            PixelCopy.request(activity.window, area, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
            check(done.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS) { "Disclosure PixelCopy failed: $result" }
            val x = (10 * density).toInt()
            return Sample(bitmap, 255 - Color.green(bitmap.getPixel(x, (10 * density).toInt())),
                255 - Color.red(bitmap.getPixel(x, (50 * density).toInt())))
        }
        fun save(sample: Sample, name: String) {
            File(directory, "$id-$name.png").outputStream().use { sample.image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        val result = JSONArray()
        val before = frame()
        try { check(before.red > 250 && before.green < 3); save(before, "before") } finally { before.image.recycle() }
        val start = SystemClock.uptimeMillis()
        change("B")
        var partialRed = false; var partialGreen = false
        var lastRed = 255; var lastGreen = 0
        var number = 0
        do {
            val sample = frame()
            try {
                val ms = SystemClock.uptimeMillis() - start
                check(sample.red <= 5 || sample.green <= 5) { "Outgoing and incoming content overlap: ${sample.red}/${sample.green} at $ms ms" }
                if (sample.red in 10..245) partialRed = true
                if (sample.green in 10..245) partialGreen = true
                result.put(JSONObject().put("ms", ms).put("red", sample.red).put("green", sample.green))
                if (number < 20) save(sample, number.toString().padStart(2, '0'))
                lastRed = sample.red; lastGreen = sample.green; number++
            } finally { sample.image.recycle() }
        } while (SystemClock.uptimeMillis() - start < 500 && number < 45)
        check(partialRed && partialGreen && lastRed < 3 && lastGreen > 250) { "Missing sequential fade frames" }

        change("A"); SystemClock.sleep(450)
        change("B")
        var beforeReverse: Sample? = null
        val until = SystemClock.uptimeMillis() + 500
        while (beforeReverse == null && SystemClock.uptimeMillis() < until) {
            val sample = frame()
            if (sample.red in 70..200 && sample.green < 3) beforeReverse = sample else sample.image.recycle()
        }
        val reversing = checkNotNull(beforeReverse) { "Could not sample the outgoing layer before reversal" }
        val original = reversing.red
        // Do not encode/write a PNG between observation and reversal: file I/O
        // can outlast the 80ms exit and would test a different visual state.
        val reverseAt = SystemClock.uptimeMillis()
        change("A")
        val reversed = frame()
        val next = reversed.red
        try {
            save(reversing, "reverse-before")
            save(reversed, "reverse-next")
            check(next in 35..244 && next <= original + 60 && reversed.green < 3) { "Reversal lost current opacity: $original -> $next" }
        } finally { reversing.image.recycle(); reversed.image.recycle() }
        SystemClock.sleep(350)
        val settled = frame()
        try { check(settled.red > 250 && settled.green < 3); save(settled, "settled") } finally { settled.image.recycle() }
        return JSONObject().put("id", id).put("frames", result).put("reverseBefore", original).put("reverseNext", next)
            .put("reverseAtUptimeMs", reverseAt)
            .put("status", "PixelCopy: sequential opacity without overlap, reversal retains opacity, final pixels exact")
    }
}
