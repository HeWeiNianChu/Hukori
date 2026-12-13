package com.hewei.hukori.screentools.inspire

import com.hewei.hukori.screentools.utils.UrlDetector
import org.junit.Assert.*
import org.junit.Test

class HukoriUrlCorrectionTest {
    @Test fun importedPatternsAcceptMixedCaseAndSpacedUrls() {
        assertEquals("https://EXAMPLE.COM/a?x=1", UrlDetector.normalizeForOpening("HtTpS : // EXAMPLE . COM / a ? x = 1"))
        assertEquals(listOf("WWW.Example.COM"), UrlDetector.findUrls("入口 WWW.Example.COM，结束"))
        assertNull(UrlDetector.normalizeForOpening("report.pdf"))
        assertNull(UrlDetector.normalizeForOpening("com.hewei.hukori"))
    }

    @Test fun ocrUrlCorrectionKeepsNodeEvidenceAndNoEvidenceSeparate() {
        val original = "HTTPS：／／example.com/path"
        val expected = "https://example.com/path"
        val correction = AccessibilityTextCorrection.correctUrlTextWithResult(original, expected)
        assertTrue(correction.corrected)
        assertEquals(expected, correction.text)
        assertEquals(original, AccessibilityTextCorrection.correctUrlText(original, null))
        assertEquals("普通文字", AccessibilityTextCorrection.correctUrlText("普通文字", expected))
    }
}
