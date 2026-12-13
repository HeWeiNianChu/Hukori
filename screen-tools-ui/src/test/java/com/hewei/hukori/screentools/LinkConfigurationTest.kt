package com.hewei.hukori.screentools

import com.hewei.hukori.screentools.link.*
import com.hewei.hukori.screentools.search.config.*
import org.junit.Assert.*
import org.junit.Test

class LinkConfigurationTest {
    @Test fun importKeepsExistingRulesCountersAndPerSourceExemptions() {
        val existing = LinkDispatchRule(id = "original", pattern = "example.org", targetPackage = "owned.first", hitCount = 7, priority = 4)
        val source = LinkExemptDomain(id = "source", domain = "example.org", sourcePackage = "owned.source")
        val incoming = LinkConfigBackup(
            rules = listOf(existing.copy(id = "other", targetPackage = "owned.other", hitCount = 0), LinkDispatchRule(id = "new", pattern = "another.org", targetPackage = "owned.second")),
            exempts = listOf(source.copy(id = "duplicate"), source.copy(id = "global", sourcePackage = ""))
        )
        val (merged, counts) = LinkConfigCodec.merge(listOf(existing), listOf(source), emptyList(), incoming)
        assertEquals(existing, merged.rules.first())
        assertEquals(1, counts.rulesAdded)
        assertEquals(1, counts.exemptsAdded)
        assertEquals(5, merged.rules.last().priority)
        assertNotEquals("new", merged.rules.last().id)
        val repeated = LinkConfigCodec.merge(merged.rules, merged.exempts, merged.extracts, incoming)
        assertEquals(merged, repeated.first)
        assertEquals(0, repeated.second.rulesAdded)
        assertEquals(0, repeated.second.exemptsAdded)
    }
    @Test fun importingDefaultsDoesNotUndoEditedOrDisabledBuiltinExtracts() {
        val edited = LinkExtractPattern.builtinDefaults().first().copy(pattern = "https://owned.example/", isEnabled = false)
        val result = LinkConfigCodec.merge(emptyList(), emptyList(), listOf(edited), LinkConfigBackup(extracts = LinkExtractPattern.builtinDefaults()))
        assertEquals(edited, result.first.extracts.first())
        assertEquals(3, result.first.extracts.size)
        assertEquals(2, result.second.extractsAdded)
    }
    @Test fun emptyTargetRequiresExplicitShortLinkRedispatch() {
        val rule = LinkDispatchRule(pattern = "short.example", targetPackage = "")
        assertThrows(IllegalArgumentException::class.java) { HukoriLinkConfig.validateRuleEdit(rule) }
        assertThrows(IllegalArgumentException::class.java) { HukoriLinkConfig.validateRuleEdit(rule.copy(resolveShortLink = true, resolveStrategy = LinkResolveStrategy.DIRECT)) }
        HukoriLinkConfig.validateRuleEdit(rule.copy(resolveShortLink = true, resolveStrategy = LinkResolveStrategy.REDISPATCH))
        assertThrows(IllegalArgumentException::class.java) { HukoriLinkConfig.validateRuleEdit(rule.copy(pattern = "[", matchType = LinkMatchType.REGEX, targetPackage = "owned.target")) }
    }
    @Test fun exemptionsNormalizeUrlsWithoutTurningBlankInputIntoADomain() {
        assertEquals("example.org", HukoriLinkConfig.normalizeDomain(" HTTPS://WWW.Example.org/path?q=1 "))
        assertEquals("sub.example.org", HukoriLinkConfig.normalizeDomain("//sub.example.org:443/a"))
        assertEquals("example.org", HukoriLinkConfig.normalizeDomain("example.org."))
        for (invalid in listOf("", "localhost", "https://", "bad host.org"))
            assertThrows(IllegalArgumentException::class.java) { HukoriLinkConfig.normalizeDomain(invalid) }
    }
    @Test fun engineShareKeepsBehaviorButDoesNotExportPrivateIconUrisOrIdentity() {
        val original = SearchEngine().apply {
            name = "Test"; tag = "private-id"; iconType = IconType.URI; icon = "content://0@owned/images/secret"
            engineType = EngineType.EXTERN_JUMP_LINK; externJumpLink = "owned://search?q=%s"; externJumpPackage = "owned.dispatch"
            targetPackage = "owned.result"; targetActivity = "owned.result.Search"; autoInputEnter = false
            imageShareEnabled = true; imageTargetPackage = "owned.image"; mixedContentMode = SearchContentMode.ASK
        }
        val json = SearchEngine.toExportJsonList(listOf(original))
        assertFalse(json.contains("secret")); assertFalse(json.contains("private-id"))
        val restored = requireNotNull(SearchEngine.toModelList(json)).single()
        assertEquals(original.engineType, restored.engineType)
        assertEquals(original.targetActivity, restored.targetActivity)
        assertFalse(restored.autoInputEnter)
        assertEquals("owned.image", restored.imageShareTargetPackage())
        assertEquals(SearchContentMode.ASK, restored.resolveContentMode(true, true))
    }
}
