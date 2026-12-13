package com.hewei.hukori.validation

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.inspector.WindowInspector
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bounded copies of an owned window; no full-screen screenshot or PNG work during the press. */
internal object GesturePressSampler {
    private data class Copy(val pixels: IntArray, val width: Int, val height: Int, val requested: Long, val completed: Long)

    fun observe(runner: Instrumentation, directory: File, id: String, screenBounds: Rect, send: (Int) -> Unit): JSONObject {
        val evidence = JSONObject().put("id", "$id-first-feedback").put("method", "owned-window PixelCopy, cropped inner region")
        if (Build.VERSION.SDK_INT < 34) return evidence.put("status", "not-run-PixelCopy-view-requires-api34")
        fun onUi(block: () -> Unit) {
            var failure: Throwable? = null
            runner.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
            failure?.let { throw it }
        }
        lateinit var root: View
        val crop = Rect(screenBounds)
        onUi {
            root = WindowInspector.getGlobalWindowViews().single { it.isShown && it.hasWindowFocus() }
            val screen = IntArray(2); val window = IntArray(2)
            root.getLocationOnScreen(screen); root.getLocationInWindow(window)
            crop.offset(window[0] - screen[0], window[1] - screen[1])
            crop.inset(crop.width() / 5, crop.height() / 4)
        }
        check(!crop.isEmpty)
        evidence.put("sourceRectInWindow", crop.toShortString())
        fun copy(): Copy {
            val done = CountDownLatch(1)
            val lock = Any()
            var bitmap: Bitmap? = null
            var status = -1
            var abandoned = false
            var requested = 0L
            var completed = 0L
            var submissionFailure: Throwable? = null
            onUi {
                try {
                    val destination = Bitmap.createBitmap(minOf(crop.width(), 256), minOf(crop.height(), 96), Bitmap.Config.ARGB_8888)
                    try {
                        val request = PixelCopy.Request.Builder.ofWindow(root).setSourceRect(Rect(crop))
                            .setDestinationBitmap(destination).build()
                        requested = SystemClock.elapsedRealtimeNanos()
                        PixelCopy.request(request, root.context.mainExecutor) { result ->
                            synchronized(lock) {
                                completed = SystemClock.elapsedRealtimeNanos()
                                status = result.status
                                if (abandoned || status != PixelCopy.SUCCESS) destination.recycle() else bitmap = destination
                                done.countDown()
                            }
                        }
                    } catch (error: Throwable) { destination.recycle(); throw error }
                } catch (error: Throwable) { submissionFailure = error; done.countDown() }
            }
            try {
                check(done.await(2, TimeUnit.SECONDS)) { "PixelCopy completion timed out; in-flight bitmap retained until callback" }
                submissionFailure?.let { throw it }
                check(status == PixelCopy.SUCCESS) { "PixelCopy status=$status" }
                val image = requireNotNull(bitmap)
                val pixels = IntArray(image.width * image.height)
                image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                return Copy(pixels, image.width, image.height, requested, completed)
            } finally {
                synchronized(lock) { abandoned = true; bitmap?.recycle(); bitmap = null }
            }
        }
        fun nextFrame() {
            val done = CountDownLatch(1)
            val callback = Choreographer.FrameCallback { done.countDown() }
            onUi { Choreographer.getInstance().postFrameCallback(callback) }
            try { check(done.await(2, TimeUnit.SECONDS)) { "Press sampling frame timed out" } }
            finally { onUi { Choreographer.getInstance().removeFrameCallback(callback) } }
        }
        fun changed(before: Copy, after: Copy): Int {
            check(before.width == after.width && before.height == after.height)
            var count = 0
            for (index in before.pixels.indices) {
                val a = before.pixels[index]; val b = after.pixels[index]
                if (kotlin.math.abs((a shr 16 and 255) - (b shr 16 and 255)) > 8 ||
                    kotlin.math.abs((a shr 8 and 255) - (b shr 8 and 255)) > 8 ||
                    kotlin.math.abs((a and 255) - (b and 255)) > 8) count++
            }
            return count
        }
        val samples = JSONArray()
        evidence.put("samples", samples).put("limitMs", 750).put("maximumCopies", 32)
        var first: Copy? = null
        val baseline = copy()
        val down = SystemClock.elapsedRealtimeNanos()
        try {
            try {
                send(MotionEvent.ACTION_DOWN)
                for (index in 0 until 32) {
                    nextFrame()
                    if (SystemClock.elapsedRealtimeNanos() - down > 750_000_000L) break
                    val frame = copy()
                    val delta = changed(baseline, frame)
                    samples.put(JSONObject().put("requestMs", (frame.requested - down) / 1_000_000.0)
                        .put("completeMs", (frame.completed - down) / 1_000_000.0).put("changedPixels", delta))
                    if (delta > 0) { first = frame; break }
                }
            } finally { send(MotionEvent.ACTION_CANCEL) }
            evidence.put("firstVisibleUpperBoundMs", first?.let { (it.completed - down) / 1_000_000.0 })
                .put("scope", "Copy completion is an upper bound on first visible response; not display presentation time or system gesture performance")
            check(first != null) { "No visible feedback in bounded cropped press samples: $id" }
            evidence.put("status", "measured")
            return evidence
        } finally {
            File(directory, "$id-first-feedback.json").writeText(evidence.toString(2))
        }
    }
}
