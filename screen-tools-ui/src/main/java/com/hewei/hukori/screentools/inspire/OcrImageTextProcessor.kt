package com.hewei.hukori.screentools.inspire

import android.content.Context
import android.graphics.Rect
import com.hewei.hukori.screentools.workerclient.HukoriToolGateway
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor

/** Original padding, source geometry and text layout; recognition stays in the app worker. */
internal class OcrImageTextProcessor(private val context: Context, private val worker: HukoriToolGateway) {
    suspend fun process(image: ManagedBitmap, allowedTextBoxes: List<Rect>? = null): OcrProcessingResult {
        val bitmap = image.requireBitmap()
        val width = bitmap.width; val height = bitmap.height
        val padding = (10 * context.resources.displayMetrics.density).toInt().coerceIn(0, 160)
        val result = worker.sendImage("ocr", image, JSONObject().put("paddingPx", padding))
        val regions = result.getJSONArray("regions")
        val nodes = buildList {
            for (i in 0 until regions.length()) {
                val value = regions.getJSONObject(i); val corners = value.getJSONArray("corners")
                require(corners.length() == 8)
                val xs = (0..3).map { corners.getDouble(it*2)-padding }
                val ys = (0..3).map { corners.getDouble(it*2+1)-padding }
                require(xs.all(Double::isFinite) && ys.all(Double::isFinite))
                val bounds = Rect(floor(xs.min()).toInt(), floor(ys.min()).toInt(), ceil(xs.max()).toInt(), ceil(ys.max()).toInt())
                if (bounds.intersect(0, 0, width, height) && !bounds.isEmpty &&
                    (allowedTextBoxes == null || allowedTextBoxes.any { it.contains(bounds.centerX(), bounds.centerY()) }))
                    add(ScreenContentNode(bounds, value.getString("text")))
            }
        }.sortedWith(compareBy({ it.bound.top }, { it.bound.centerY() }, { it.bound.left }))
        return OcrProcessingResult(OcrTextFormatter.buildText(nodes), nodes, width, height)
    }
    suspend fun segment(text: String): List<String> = worker.segment(text)
}
