package com.hewei.hukori.hook

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import com.hewei.hukori.model.GlobalClipboardLimits
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ClipboardHistoryCaptureTest {
    @Test fun textBudgetIncludesMimeAndAllItemsWithoutTruncating() {
        val clip = ClipData.newPlainText("", "x".repeat(GlobalClipboardLimits.CAPTURE_BYTES / 2 - "text/plain".length))
        assertEquals(GlobalClipboardLimits.CAPTURE_BYTES, ClipboardHistoryCapture.snapshot(clip)!!.bytes)
        clip.addItem(ClipData.Item("x"))
        assertThrows(IllegalArgumentException::class.java) { ClipboardHistoryCapture.snapshot(clip) }
    }

    @Test fun intentScalarFieldsRoundTripWithoutLosingSelectorOrUnicode() {
        val intent = Intent("example.ACTION", Uri.parse("https://example.org/a"))
            .putExtra("message", "剪贴板 / \u0001")
        intent.selector = Intent("example.SELECT").putExtra("count", 4)
        assertEquals(intent.toUri(Intent.URI_INTENT_SCHEME), ClipboardHistoryCapture.boundedIntent(intent, 8192))
    }

    @Test fun oversizedIntentIsRejectedBeforeItsUriSerializerRuns() {
        var serialized = false
        val intent = object : Intent("example.ACTION") {
            override fun toUri(flags: Int): String { serialized = true; return super.toUri(flags) }
        }.putExtra("large", "x".repeat(100_000))
        assertThrows(IllegalArgumentException::class.java) { ClipboardHistoryCapture.boundedIntent(intent, 8192) }
        assertFalse(serialized)
    }
}
