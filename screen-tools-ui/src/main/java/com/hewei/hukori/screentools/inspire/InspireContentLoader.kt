package com.hewei.hukori.screentools.inspire

import android.content.Context
import android.graphics.Rect
import com.hewei.hukori.screentools.workerclient.HukoriToolGateway
import org.json.JSONObject

/** Data captured for one user/display/session, never an application-wide singleton. */
class HukoriCopyData(
    val nodeText: String?, val sourcePackage: String,
    val forceImageTextSelection: Boolean = false, var allowedTextBoxes: List<Rect>? = null,
)

internal class InspireContentLoader(
    context: Context,
    private val worker: HukoriToolGateway,
    val data: HukoriCopyData,
    private val preferences: () -> JSONObject,
) {
    private val processor = OcrImageTextProcessor(context, worker)
    fun buildLoadPlan(image: ManagedBitmap?): InspireContentLoadPlan {
        val saved = preferences()
        val canRecognize = image?.bitmapOrNull != null
        val hasNodes = !data.nodeText.isNullOrBlank()
        return InspireContentLoadPlan(
            if ((data.forceImageTextSelection || saved.optBoolean("key_default_image_text_overlay", false)) && canRecognize)
                InspireDisplayMode.IMAGE_TEXT_SELECTION else InspireDisplayMode.TOKEN_SELECTION,
            if (canRecognize && (saved.optBoolean("inspire_ocr_priority", true) || !hasNodes)) InspireTokenContentMode.OCR else InspireTokenContentMode.ACCESSIBILITY,
            canRecognize, hasNodes,
        )
    }
    suspend fun buildOcrResult(image: ManagedBitmap): OcrProcessingResult = processor.process(image, data.allowedTextBoxes)
    suspend fun segmentOcrText(text: String): List<String> = worker.segment(text)
    suspend fun buildAccessibilityContents(): List<String>? = data.nodeText?.let { worker.segment(it) }
}
