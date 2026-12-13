package com.hewei.hukori.screentools.inspire

import android.content.Context
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.inspire.ui.InspireContentView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class TokenContentController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val contentView: InspireContentView,
    private val contentLoader: InspireContentLoader,
) {
    private var tokenContentJob: Job? = null
    private var ocrRawText: String? = null
    private var revision = 0L
    private var closed = false
    private var ocrEdited = false

    fun cancel() {
        revision++
        tokenContentJob?.cancel()
        tokenContentJob = null
    }

    fun reset() {
        cancel()
        ocrRawText = null
        ocrEdited = false
        contentView.ocrContents = null
        contentView.accessibilityContents = null
    }

    fun clearOcrData() {
        cancel()
        ocrRawText = null
        ocrEdited = false
        contentView.ocrContents = null
    }

    fun applyOcrResult(ocrResult: OcrProcessingResult, loadPlan: InspireContentLoadPlan) {
        if (closed || ocrEdited) return
        val correction = AccessibilityTextCorrection.correctOcrResult(
            result = ocrResult,
            accessibilityContent = contentLoader.data.nodeText,
        )
        val correctedOcrResult = correction.result
        if (correction.corrected) {
            contentView.message(context.getString(R.string.hukori_tools_inspire_url_corrected))
        }
        ocrRawText = correctedOcrResult.rawText
        if (correctedOcrResult.rawText.isBlank()) {
            contentView.ocrContents = emptyList()
            if (contentView.getCurrentMode().isOCR) {
                contentView.switchToMode(InspireTokenContentMode.OCR)
            }
            return
        }
        contentView.setOcrImageTextNodes(
            correctedOcrResult.imageWidth,
            correctedOcrResult.imageHeight,
            correctedOcrResult.imageTextNodes,
        )
        if (contentView.getCurrentMode().isOCR) {
            requestMode(InspireTokenContentMode.OCR)
        }
    }

    fun requestMode(mode: InspireTokenContentMode) {
        if (closed) return
        cancel()
        val stamp = revision
        tokenContentJob = scope.launch {
            try {
            when (mode) {
                InspireTokenContentMode.OCR -> ensureOcrSegmentedContent(mode, stamp)
                InspireTokenContentMode.ACCESSIBILITY -> ensureAccessibilityContent(stamp)
                InspireTokenContentMode.OTHER -> Unit
            }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Throwable) { if (!closed && revision == stamp) contentView.message(failure.message ?: "文字处理失败") }
        }
    }

    fun getContentsForMode(mode: InspireTokenContentMode): List<String> = when (mode) {
        InspireTokenContentMode.OCR -> contentView.ocrContents.orEmpty()
        InspireTokenContentMode.ACCESSIBILITY -> contentView.accessibilityContents.orEmpty()
        InspireTokenContentMode.OTHER -> contentView.getCurrentContent().orEmpty()
    }

    fun replaceModeContent(
        mode: InspireTokenContentMode,
        contents: List<String>,
        selectedIndexes: Set<Int>? = null,
        preserveScroll: Boolean = false,
        changedIndex: Int? = null,
        changedContents: List<String>? = null,
    ) {
        if (closed) return
        require(contents.size <= 4096) { "分词数量超过展示预算，请先编辑原文" }
        cancel()
        if (mode.isOCR) ocrEdited = true
        updateContentsForMode(mode, contents)
        refreshModeContent(
            mode = mode,
            contents = contents,
            selectedIndexes = selectedIndexes,
            preserveScroll = preserveScroll,
            changedIndex = changedIndex,
            changedContents = changedContents,
        )
    }

    fun setCustomContent(contents: List<String>) {
        if (closed) return
        require(contents.size <= 4096) { "分词数量超过展示预算，请先编辑原文" }
        cancel()
        contentView.setCustomContent(contents)
    }

    suspend fun applyEditedText(mode: InspireTokenContentMode, editedText: String) {
        if (closed) return
        cancel()
        val stamp = revision
        if (mode.isOCR) ocrEdited = true
        val segmented = contentLoader.segmentOcrText(editedText)
        currentCoroutineContext().ensureActive()
        if (closed || revision != stamp) return
        replaceModeContent(mode, segmented)
    }

    private suspend fun ensureOcrSegmentedContent(targetMode: InspireTokenContentMode, stamp: Long) {
        contentView.ocrContents?.let {
            contentView.switchToMode(targetMode)
            return
        }
        ocrRawText?.let { rawText ->
            val contents = if (rawText.isBlank()) {
                emptyList()
            } else {
                contentLoader.segmentOcrText(rawText)
            }
            currentCoroutineContext().ensureActive()
            if (closed || revision != stamp) return
            contentView.ocrContents = contents
            contentView.switchToMode(targetMode)
            return
        }
    }

    private suspend fun ensureAccessibilityContent(stamp: Long) {
        if (contentView.accessibilityContents != null) {
            contentView.switchToMode(InspireTokenContentMode.ACCESSIBILITY)
            return
        }
        val accessibilityContents = contentLoader.buildAccessibilityContents()
        currentCoroutineContext().ensureActive()
        if (closed || revision != stamp) return
        contentView.accessibilityContents = accessibilityContents
        contentView.switchToMode(InspireTokenContentMode.ACCESSIBILITY)
    }

    fun close() {
        closed = true
        cancel()
        ocrRawText = null
    }

    private fun updateContentsForMode(
        mode: InspireTokenContentMode,
        contents: List<String>,
    ) {
        when (mode) {
            InspireTokenContentMode.OCR -> contentView.ocrContents = contents
            InspireTokenContentMode.ACCESSIBILITY -> contentView.accessibilityContents = contents
            InspireTokenContentMode.OTHER -> Unit
        }
    }

    private fun refreshModeContent(
        mode: InspireTokenContentMode,
        contents: List<String>,
        selectedIndexes: Set<Int>? = null,
        preserveScroll: Boolean = false,
        changedIndex: Int? = null,
        changedContents: List<String>? = null,
    ) {
        if (mode == InspireTokenContentMode.OTHER) {
            contentView.setCustomContent(
                contents = contents,
                preserveScroll = preserveScroll,
                changedIndex = changedIndex,
                changedContents = changedContents,
                selectedIndexes = selectedIndexes,
            )
            return
        }
        contentView.setContent(
            contents,
            isSelected = false,
            selectedIndexes = selectedIndexes,
            preserveScroll = preserveScroll,
            changedIndex = changedIndex,
            changedContents = changedContents,
        )
    }
}
