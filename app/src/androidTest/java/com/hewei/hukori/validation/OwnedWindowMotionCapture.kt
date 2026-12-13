package com.hewei.hukori.validation

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.PixelCopy
import android.view.Window
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/** Test only: samples one owned window; no hooks, private surfaces, or system actions. */
internal object OwnedWindowMotionCapture {
    private const val MAX_IMAGES = 40
    private const val MAX_BITMAP_BYTES = 32L * 1024 * 1024
    private const val MAX_DRAW_RECORDS = 512
    private const val MARKER_BITS = 28
    private const val MARKER_MAGIC = 0xA

    data class Change(
        val elapsedMillis: Long,
        val name: String,
        val ready: () -> Boolean = { true },
        val apply: () -> Unit,
    )

    /**
     * Geometry is sampled from the window overlay after its child display lists are recorded.
     * PixelCopy may return an earlier buffer. Its visible marker, never request time, chooses
     * the matching geometry. This records evidence; it does not declare animation correctness.
     * [probe] and [Change.apply] run on main. PNG encoding and file writes run on instrumentation.
     */
    fun capture(
        runner: Instrumentation,
        window: Window,
        directory: File,
        id: String,
        hostKind: String,
        changes: List<Change>,
        probe: () -> JSONObject,
        durationMillis: Long = 800,
    ): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(id.matches(Regex("[a-zA-Z0-9_.-]+")))
        require(hostKind in setOf("dialog", "activity-page"))
        require(durationMillis in 400..1500)
        require(changes.isNotEmpty() && changes.size <= 4)
        require(changes == changes.sortedBy { it.elapsedMillis })
        require(changes.all { it.elapsedMillis in 40 until durationMillis - 200 })
        check(directory.isDirectory)
        check(directory.listFiles().orEmpty().none { it.name.startsWith("$id-frame-") || it.name == "$id-motion.json" })

        fun onMain(block: () -> Unit) {
            var mainFailure: Throwable? = null
            runner.runOnMainSync { try { block() } catch (error: Throwable) { mainFailure = error } }
            mainFailure?.let { throw it }
        }
        val main = Handler(Looper.getMainLooper())
        val decor = window.decorView
        var sourceWidth = 0
        var sourceHeight = 0
        onMain {
            check(decor.isAttachedToWindow && decor.isShown && decor.isHardwareAccelerated)
            sourceWidth = decor.width
            sourceHeight = decor.height
        }
        require(sourceWidth > 0 && sourceHeight > 0)
        val maxPixels = MAX_BITMAP_BYTES / MAX_IMAGES / 4
        val scale = min(1.0, sqrt(maxPixels.toDouble() / sourceWidth / sourceHeight))
        val imageWidth = floor(sourceWidth * scale).toInt().coerceAtLeast(1)
        val imageHeight = floor(sourceHeight * scale).toInt().coerceAtLeast(1)
        val actualScale = min(imageWidth.toDouble() / sourceWidth, imageHeight.toDouble() / sourceHeight)
        // Four destination pixels per bit keep the code readable after PixelCopy resampling.
        val cell = ceil(4 / actualScale).toInt()
        val marker = Rect(cell, cell, cell * (MARKER_BITS + 1), cell * 4)
        require(marker.right < sourceWidth && marker.bottom < sourceHeight)
        val images = mutableListOf<Bitmap>()
        try {
            repeat(MAX_IMAGES) { images += Bitmap.createBitmap(imageWidth, imageHeight, Bitmap.Config.ARGB_8888) }
            check(images.sumOf { it.allocationByteCount.toLong() } <= MAX_BITMAP_BYTES)
        } catch (error: Throwable) {
            images.forEach(Bitmap::recycle)
            throw error
        }

        val frames = mutableListOf<JSONObject>()
        val requests = mutableListOf<JSONObject>()
        val applied = mutableListOf<JSONObject>()
        val stopped = CountDownLatch(1)
        val copiesFinished = CountDownLatch(1)
        var failure: Throwable? = null
        var active = false
        var abandoned = false
        var installed = false
        var firstFrameTime = 0L
        var currentFrameTime = 0L
        var drawId = 0
        var requested = 0
        var inFlight = -1
        var actionIndex = 0
        var lastActionDrawId = -1
        var lastCopyElapsed = -100L
        lateinit var frameCallback: Choreographer.FrameCallback
        lateinit var overlay: Drawable

        fun stop(error: Throwable? = null) {
            check(Looper.myLooper() == Looper.getMainLooper())
            if (error != null) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
            active = false
            if (installed) {
                Choreographer.getInstance().removeFrameCallback(frameCallback)
                decor.overlay.remove(overlay)
                installed = false
            }
            if (inFlight < 0) copiesFinished.countDown()
            stopped.countDown()
        }

        val paint = Paint().apply { isAntiAlias = false }
        overlay = object : Drawable() {
            override fun draw(canvas: Canvas) {
                // Adding the overlay may draw before the first frame callback.
                if (!active || currentFrameTime == 0L) return
                try {
                    check(decor.width == sourceWidth && decor.height == sourceHeight) {
                        "Owned window surface changed size during capture"
                    }
                    check(frames.size < MAX_DRAW_RECORDS) { "Draw record budget exceeded" }
                    drawId++
                    frames += probe().put("drawId", drawId)
                        .put("frameElapsedMillis", (currentFrameTime - firstFrameTime) / 1_000_000)
                        .put("frameTimeNanos", currentFrameTime)
                        .put("sampleElapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
                    val checksum = ((drawId and 255) xor (drawId ushr 8) xor 0x5A) and 255
                    val code = (MARKER_MAGIC shl 24) or (drawId shl 8) or checksum
                    for (bit in 0 until MARKER_BITS) {
                        paint.color = if (code and (1 shl (MARKER_BITS - 1 - bit)) != 0) Color.WHITE else Color.BLACK
                        val left = marker.left + bit * cell
                        canvas.drawRect(left.toFloat(), marker.top.toFloat(), (left + cell).toFloat(), marker.bottom.toFloat(), paint)
                    }
                } catch (error: Throwable) {
                    // Do not mutate the overlay collection from inside its traversal.
                    main.post { stop(error) }
                }
            }
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: ColorFilter?) = Unit
            @Suppress("DEPRECATION") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }.apply { setBounds(0, 0, sourceWidth, sourceHeight) }

        fun requestCopy(elapsedMillis: Long) {
            val index = requested++
            val record = JSONObject().put("imageIndex", index)
                .put("requestFrameTimeNanos", currentFrameTime).put("requestElapsedMillis", elapsedMillis)
            requests += record
            inFlight = index
            lastCopyElapsed = elapsedMillis
            try {
                PixelCopy.request(window, Rect(0, 0, sourceWidth, sourceHeight), images[index], { result ->
                    record.put("result", result).put("callbackElapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
                    inFlight = -1
                    if (abandoned) images[index].recycle()
                    if (result != PixelCopy.SUCCESS && !abandoned) stop(IllegalStateException("PixelCopy result=$result"))
                    if (!active) copiesFinished.countDown()
                }, main)
            } catch (error: Throwable) {
                inFlight = -1
                record.put("requestError", error.toString())
                stop(error)
            }
        }

        frameCallback = Choreographer.FrameCallback { time ->
            if (active) {
                try {
                    currentFrameTime = time
                    if (firstFrameTime == 0L) firstFrameTime = time
                    val elapsed = (time - firstFrameTime) / 1_000_000
                    // One change per drawn frame. A stale-input check waits until Compose has
                    // actually retired the old field; delayed frames cannot collapse both actions.
                    val change = changes.getOrNull(actionIndex)
                    if (change != null && change.elapsedMillis <= elapsed &&
                        drawId > lastActionDrawId && change.ready()) {
                        change.apply()
                        actionIndex++
                        lastActionDrawId = drawId
                        applied += JSONObject().put("name", change.name).put("scheduledMillis", change.elapsedMillis)
                            .put("actualFrameTimeNanos", time).put("actualElapsedMillis", elapsed)
                            .put("precedingDrawId", drawId)
                    }
                    // Reserve the final eight slots for the tail and settled content.
                    val canSample = requested < MAX_IMAGES && (requested < MAX_IMAGES - 8 || elapsed - lastCopyElapsed >= 60)
                    if (drawId > 0 && inFlight < 0 && canSample) requestCopy(elapsed)
                    if (elapsed >= durationMillis) stop()
                    else if (active) {
                        overlay.invalidateSelf()
                        Choreographer.getInstance().postFrameCallback(frameCallback)
                    }
                } catch (error: Throwable) {
                    stop(error)
                }
            }
        }

        val output = JSONObject().put("id", id).put("status", "capture-only; assertions pending")
            .put("hostKind", hostKind)
            .put("sourceWidth", sourceWidth).put("sourceHeight", sourceHeight)
            .put("imageWidth", imageWidth).put("imageHeight", imageHeight)
            .put("bitmapBudgetBytes", MAX_BITMAP_BYTES).put("maximumImages", MAX_IMAGES)
            .put("marker", JSONObject().put("left", marker.left).put("top", marker.top)
                .put("right", marker.right).put("bottom", marker.bottom).put("cell", cell))
            .put("scope", "Owned window surface only; sampling overhead is not product performance")
        try {
            onMain {
                try {
                    check(decor.isAttachedToWindow && decor.isShown)
                    active = true
                    decor.overlay.add(overlay)
                    installed = true
                    Choreographer.getInstance().postFrameCallback(frameCallback)
                } catch (error: Throwable) { stop(error) }
            }
            if (!stopped.await(10, TimeUnit.SECONDS)) {
                onMain { stop(IllegalStateException("Owned window frame deadline exceeded")) }
            }
        } finally {
            onMain { if (active || installed) stop() }
            val drained = copiesFinished.await(5, TimeUnit.SECONDS)
            var protectedImage = -1
            onMain {
                if (!drained && inFlight >= 0) {
                    abandoned = true
                    protectedImage = inFlight
                    if (failure == null) failure = IllegalStateException("PixelCopy callback did not finish before deadline")
                }
                output.put("overlayRemoved", !installed).put("callbackDrained", inFlight < 0)
                    .put("protectedInFlightImage", protectedImage)
                    .put("frames", JSONArray(frames.map { JSONObject(it.toString()) }))
                    .put("requests", JSONArray(requests.map { JSONObject(it.toString()) }))
                    .put("changes", JSONArray(applied.map { JSONObject(it.toString()) }))
            }
            try {
              try {
                val geometryIds = (0 until output.getJSONArray("frames").length()).map {
                    output.getJSONArray("frames").getJSONObject(it).getInt("drawId")
                }.toSet()
                val uniqueDrawIds = mutableSetOf<Int>()
                for (index in 0 until requested) {
                    if (index == protectedImage) continue
                    val request = output.getJSONArray("requests").getJSONObject(index)
                    if (request.optInt("result", -1) == PixelCopy.SUCCESS) {
                        val image = images[index]
                        val frameId = decodeMarker(image, sourceWidth, sourceHeight, marker, cell)
                        request.put("decodedDrawId", frameId ?: JSONObject.NULL)
                        val matched = frameId != null && frameId in geometryIds
                        request.put("matchedGeometry", matched)
                        // A second copy of one buffer remains evidence, but is not another drawn frame.
                        val independent = matched && uniqueDrawIds.add(checkNotNull(frameId))
                        request.put("duplicateDrawId", matched && !independent)
                        request.put("independentDraw", independent)
                        val file = File(directory, "$id-frame-${index.toString().padStart(3, '0')}.png")
                        file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        request.put("file", file.name)
                    }
                }
                output.put("uniqueDrawIds", JSONArray(uniqueDrawIds.toList()))
                output.put("independentDrawCount", uniqueDrawIds.size)
              } catch (error: Throwable) {
                  if (failure == null) failure = error else failure!!.addSuppressed(error)
              }
                if (failure == null && actionIndex != changes.size) {
                    failure = IllegalStateException("Not all requested changes ran")
                }
                if (failure == null && (requests.isEmpty() || (0 until requested).any { !output.getJSONArray("requests").getJSONObject(it).optBoolean("matchedGeometry", false) })) {
                    failure = IllegalStateException("Pixel frames lack validated geometry markers; do not infer animation correctness")
                }
                failure?.let { output.put("failure", it.stackTraceToString()).put("status", "capture failed") }
                File(directory, "$id-motion.json").writeText(output.toString(2))
            } finally {
                images.forEachIndexed { index, image -> if (index != protectedImage && !image.isRecycled) image.recycle() }
            }
        }
        failure?.let { throw it }
        return output
    }

    private fun decodeMarker(image: Bitmap, sourceWidth: Int, sourceHeight: Int, marker: Rect, cell: Int): Int? {
        var code = 0
        val y = ((marker.top + marker.bottom) * 0.5 * image.height / sourceHeight).toInt()
        for (bit in 0 until MARKER_BITS) {
            val x = ((marker.left + (bit + 0.5) * cell) * image.width / sourceWidth).toInt()
            val color = image.getPixel(x, y)
            val rgb = listOf(Color.red(color), Color.green(color), Color.blue(color))
            val white = rgb.all { it >= 235 }
            val black = rgb.all { it <= 20 }
            if (!white && !black) return null
            code = (code shl 1) or if (white) 1 else 0
        }
        if (code ushr 24 != MARKER_MAGIC) return null
        val id = (code ushr 8) and 65535
        val checksum = ((id and 255) xor (id ushr 8) xor 0x5A) and 255
        return id.takeIf { it > 0 && code and 255 == checksum }
    }
}
