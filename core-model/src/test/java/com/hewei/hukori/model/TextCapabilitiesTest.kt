package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CancellationException

class TextCapabilitiesTest {
    private fun plan(provider: String, vararg values: Pair<String, String>) =
        TextCapabilities.parse(ScriptNode(provider = provider, configuration = values.associate { it.first to JsonPrimitive(it.second) }))
    private fun execute(provider: String, text: String, vararg values: Pair<String, String>): Any =
        TextCapabilities.execute(TextCapabilities.compile(plan(provider, *values, "text" to text)))

    @Test fun trimTruncationPinyinAndCaseHaveTheConfirmedOrder() {
        assertEquals("😀HAN", execute(TextCapabilities.PROCESS, "\u00a0😀汉字\u2003", "trimSpace" to "true", "maxLength" to "2", "toPinyin" to "true", "case" to "UPPER"))
        assertEquals("😀汉", execute(TextCapabilities.PROCESS, "😀汉字", "maxLength" to "2"))
        assertEquals("a\u0301", execute(TextCapabilities.PROCESS, "a\u0301b", "maxLength" to "2"))
    }
    @Test fun pinyinPreservesLatinPunctuationEmojiAndExistingWhitespace() {
        assertEquals("han zi，ABC😀 zhong wen!", execute(TextCapabilities.PROCESS, "汉字，ABC😀 中文!", "toPinyin" to "true"))
        assertEquals("abc 123，😀", execute(TextCapabilities.PROCESS, "abc 123，😀", "toPinyin" to "true"))
    }
    @Test fun caseUsesRootLocaleAndExposesBothTitleChoices() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("I ISTANBUL", execute(TextCapabilities.PROCESS, "i istanbul", "case" to "UPPER"))
            assertEquals("Hello World", execute(TextCapabilities.PROCESS, "hELLo woRLD", "case" to "TITLE"))
            assertEquals("Hello world", execute(TextCapabilities.PROCESS, "hello world", "case" to "SENTENCE"))
        } finally { Locale.setDefault(old) }
    }
    @Test fun titleUsesTheConfirmedNonLetterDigitBoundaries() {
        assertEquals("Foo_Bar O'Neil Foo-Bar", execute(TextCapabilities.PROCESS,
            "fOO_bAR o'NEIL fOO-bAR", "case" to "TITLE"))
        assertEquals("Ος I", execute(TextCapabilities.PROCESS, "ΟΣ i", "case" to "TITLE"))
        assertEquals("😀Hello/World", execute(TextCapabilities.PROCESS,
            "😀hELLO/wORLD", "case" to "TITLE"))
    }
    @Test fun paragraphInitialChangesOnlyItsFirstCodePoint() {
        assertEquals("HELLo WORLD", execute(TextCapabilities.PROCESS, "hELLo WORLD", "case" to "SENTENCE"))
        assertEquals(" hELLo WORLD", execute(TextCapabilities.PROCESS, " hELLo WORLD", "case" to "SENTENCE"))
        assertEquals("😀hELLo", execute(TextCapabilities.PROCESS, "😀hELLo", "case" to "SENTENCE"))
        assertEquals("𐐀tail", execute(TextCapabilities.PROCESS, "𐐨tail", "case" to "SENTENCE"))
        assertEquals("", execute(TextCapabilities.PROCESS, "", "case" to "SENTENCE"))
    }
    @Test fun matchReturnsEveryHitInsteadOfTheOldHundredItemSample() {
        val result = execute(TextCapabilities.REGEX_MATCH, (1..1201).joinToString(" ") { "a$it" }, "pattern" to "a\\d+") as Map<*, *>
        assertEquals(1201, result["count"])
        assertEquals((1..1201).map { "a$it" }, result["matches"])
        assertEquals(true, result["matched"])
        assertFalse(result.containsKey("truncated"))
    }
    @Test fun matchAndConditionUseStandardRegexIncludingLookaroundAndBackreferences() {
        assertEquals(true, execute(TextCapabilities.REGEX_CONDITION, "xabab!", "pattern" to "(?<=x)(ab)\\1(?=!)"))
        assertEquals(false, execute(TextCapabilities.REGEX_CONDITION, "prefix-42", "pattern" to "\\d+", "mode" to "FULL"))
        assertEquals(true, execute(TextCapabilities.REGEX_CONDITION, "42", "pattern" to "\\d+", "mode" to "FULL"))
        assertEquals(listOf("", ""), (execute(TextCapabilities.REGEX_MATCH, "x", "pattern" to "") as Map<*, *>)["matches"])
    }
    @Test fun replaceAllHasNoThousandHitCutoffAndUsesJavaGroupsAndEscapes() {
        assertEquals("b".repeat(1500), execute(TextCapabilities.REGEX_REPLACE, "a".repeat(1500), "pattern" to "a", "replacement" to "b"))
        assertEquals("before [ab] $ tail", execute(TextCapabilities.REGEX_REPLACE, "before ab tail", "pattern" to "(a)(b)", "replacement" to "[\$0] \\\$"))
        assertEquals("a9", execute(TextCapabilities.REGEX_REPLACE, "ab", "pattern" to "(a)(b)", "replacement" to "\$19"))
        assertEquals("2/a", execute(TextCapabilities.REGEX_REPLACE, "a2", "pattern" to "(?<letter>a)(\\d)", "replacement" to "\$2/\${letter}"))
        assertEquals("-x-", execute(TextCapabilities.REGEX_REPLACE, "x", "pattern" to "", "replacement" to "-"))
    }
    @Test fun regexGrammarWinsOverCoincidentallyNamedContextOutputs() {
        val context=mapOf("letter" to "WRONG", "L" to "WRONG", "2" to "WRONG", "suffix" to "ok", "literal" to "WRONG", "input" to "ab{literal}", "pattern" to "(?<letter>a)")
        val source=object:InputReferences.Source {
            override fun names(kind:InputReferences.Kind)=context.keys
            override fun get(kind:InputReferences.Kind,name:String)=context[name]?.let(InputReferences::Value)
        }
        val node=ScriptNode(provider=TextCapabilities.REGEX_REPLACE,configuration=mapOf(
            "text" to JsonPrimitive("a"), "pattern" to JsonPrimitive("{pattern}"),
            "replacement" to JsonPrimitive("\${letter}/{suffix}")))
        val resolved=TextCapabilities.resolve(node,source)
        assertEquals("\${letter}/ok",resolved.text("replacement"))
        assertEquals("a/ok",TextCapabilities.execute(TextCapabilities.compile(resolved)))
        val properties=node.copy(provider=TextCapabilities.REGEX_CONDITION,configuration=mapOf(
            "text" to JsonPrimitive("{input}"),"pattern" to JsonPrimitive("\\p{L}{2}\\Q{literal}\\E")))
        val propertyPlan=TextCapabilities.resolve(properties,source)
        assertEquals("ab{literal}",propertyPlan.text("text"))
        assertEquals("\\p{L}{2}\\Q{literal}\\E",propertyPlan.text("pattern"))
        assertEquals(true,TextCapabilities.execute(TextCapabilities.compile(propertyPlan)))
        assertFalse(TextCapabilities.mayReference("replacement","\${letter}"))
        assertFalse(TextCapabilities.mayReference("pattern","\\p{L}{2}"))
    }
    @Test fun replacementAgreesWithJavaForGroupsUnmatchedBranchesAndEmptyMatches() {
        val cases=listOf(
            Triple("(?<a>a)?(b)","ab b","\${a}:$2:$0"),
            Triple("(a)","a a","$01/$19/\\$/$0"),
            Triple("(?=a)|$","aba","<$0>"),
            Triple("(a)(b)","ab","$0002\\\\$1"))
        for((pattern,input,replacement) in cases) {
            val expected=java.util.regex.Pattern.compile(pattern).matcher(input).replaceAll(replacement)
            assertEquals(expected,execute(TextCapabilities.REGEX_REPLACE,input,"pattern" to pattern,"replacement" to replacement))
        }
    }
    @Test fun invalidInputsFailInsteadOfBecomingFalseOrPartialSuccess() {
        assertThrows(IllegalArgumentException::class.java) { plan(TextCapabilities.REGEX_CONDITION, "pattern" to "(") }
        assertThrows(IllegalArgumentException::class.java) { plan(TextCapabilities.REGEX_REPLACE, "pattern" to "(a)", "replacement" to "\$2") }
        assertThrows(IllegalArgumentException::class.java) { plan(TextCapabilities.REGEX_REPLACE, "pattern" to "a", "replacement" to "\\") }
        assertThrows(IllegalArgumentException::class.java) { execute(TextCapabilities.REGEX_REPLACE, "a".repeat(TextCapabilities.MAX_INPUT_CHARS), "pattern" to "a", "replacement" to "aa") }
        assertThrows(IllegalArgumentException::class.java) { plan(TextCapabilities.PROCESS, "maxLength" to "-1") }
    }
    @Test fun cancellationInterruptsBoundedProcessingAndMatchCollection() {
        var checks = 0
        val compiled = TextCapabilities.compile(plan(TextCapabilities.REGEX_MATCH, "text" to "a".repeat(10000), "pattern" to "a"))
        assertThrows(CancellationException::class.java) {
            TextCapabilities.execute(compiled) { if (++checks == 20) throw CancellationException() }
        }
        assertEquals(20, checks)
    }
}
