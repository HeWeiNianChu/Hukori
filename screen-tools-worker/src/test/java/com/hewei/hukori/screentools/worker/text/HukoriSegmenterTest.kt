package com.hewei.hukori.screentools.worker.text

import org.junit.Assert.*
import org.junit.Test

class HukoriSegmenterTest {
    private fun segmenter() = HukoriSegmenter.fromLines(sequenceOf("应弦 100000", "中国 1000", "你好 1000", "测试 1000"))
    @Test fun preservesUnicodeUrlsNumbersAndWhitespace() {
        val text = "应弦 你好\r\nhttps://example.test/a?x=1, 👨‍👩‍👧‍👦 café 123.45%"
        val result=segmenter().segment(text)
        assertEquals(text.replace("\r\n","\n"), result.joinToString(""))
        assertTrue("应弦" in result); assertTrue("https://example.test/a?x=1" in result)
        assertTrue("123.45%" in result)
        assertFalse(result.any { it.length == 1 && it[0].isSurrogate() })
    }
    @Test fun budgetDoesNotSilentlyTruncateText() {
        assertThrows(IllegalArgumentException::class.java) { segmenter().segment("a".repeat(HukoriSegmenter.MAX_TEXT_UNITS+1)) }
    }

    @Test fun tokensKeepTheirBoundariesAwayFromTheStartOfTheInput() {
        val input = "你好 https://example.test/path?q=1, mail+tag@example.test +123.45% www.example.test."
        val result = segmenter().segment(input)
        assertEquals(input, result.joinToString(""))
        for (token in listOf("https://example.test/path?q=1", "mail+tag@example.test", "+123.45%", "www.example.test")) {
            assertTrue("Missing complete token $token in $result", token in result)
        }
        assertTrue("," in result)
        assertEquals(".", result.last())
    }
}
