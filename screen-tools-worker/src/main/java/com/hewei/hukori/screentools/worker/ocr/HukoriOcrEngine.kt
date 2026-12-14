package com.hewei.hukori.screentools.worker.ocr

import android.content.Context
import android.graphics.Bitmap
import android.os.Process
import com.hewei.hukori.model.ScreenToolImageLimits

/**
 * Thrown when an OCR operation is requested while no external OCR extension package is installed
 * or bound. Main Hukori APKs intentionally omit bundled ONNX Runtime, OpenCV, and PP-OCR models;
 * see `docs/ocr-extension-externalization.md`.
 */
internal class OcrExtensionUnavailableException(
    message: String = DEFAULT_MESSAGE,
) : IllegalStateException(message) {
    companion object {
        const val DEFAULT_MESSAGE = "OCR 能力已从主包剥离，请安装应弦 OCR 扩展包后使用"
    }
}

/**
 * Extension contract implemented by an external OCR provider (e.g., bound extension-package client).
 */
internal interface HukoriOcrProvider : AutoCloseable {
    fun recognize(bitmap: Bitmap, request: OcrRequest, boxesOnly: Boolean = false): List<HukoriOcrEngine.Region>
    fun line(bitmap: Bitmap, request: OcrRequest): String
    fun warm(request: OcrRequest)
}

/**
 * Constructed lazily on the application worker's model lane, never in a window/system process.
 *
 * Bundled ONNX Runtime / OpenCV / PP-OCRv5 models were intentionally removed from the main APK to
 * reduce package size (~40 MB APK / ~70 MB unpacked). By default this engine delegates to
 * [UnavailableOcrProvider] until an external OCR extension package is integrated.
 */
internal class HukoriOcrEngine @JvmOverloads constructor(
    private val context: Context,
    private val provider: HukoriOcrProvider = UnavailableOcrProvider,
) : AutoCloseable {
    init {
        check(Process.myUid() % 100000 >= 10000 && Process.myUid() == context.applicationInfo.uid) {
            "OCR 仅允许应弦自有应用进程"
        }
    }

    data class Region(val corners: List<Double>, val text: String)

    fun recognize(bitmap: Bitmap, request: OcrRequest, boxesOnly: Boolean = false): List<Region> {
        ScreenToolImageLimits.bytes(bitmap.width, bitmap.height)
        request.ensureActive()
        val regions = provider.recognize(bitmap, request, boxesOnly)
        require(regions.size <= MAX_REGIONS) { "OCR 结果超过预算，请缩小选区" }
        return regions
    }

    fun line(bitmap: Bitmap, request: OcrRequest): String {
        ScreenToolImageLimits.bytes(bitmap.width, bitmap.height)
        request.ensureActive()
        return provider.line(bitmap, request)
    }

    fun warm(request: OcrRequest) {
        request.ensureActive()
        provider.warm(request)
    }

    override fun close() {
        provider.close()
    }

    private object UnavailableOcrProvider : HukoriOcrProvider {
        override fun recognize(bitmap: Bitmap, request: OcrRequest, boxesOnly: Boolean): List<Region> {
            request.ensureActive()
            throw OcrExtensionUnavailableException()
        }

        override fun line(bitmap: Bitmap, request: OcrRequest): String {
            request.ensureActive()
            throw OcrExtensionUnavailableException()
        }

        override fun warm(request: OcrRequest) {
            request.ensureActive()
            throw OcrExtensionUnavailableException()
        }

        override fun close() = Unit
    }

    companion object {
        const val MAX_REGIONS = 1000
    }
}
