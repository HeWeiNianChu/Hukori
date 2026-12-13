package com.hewei.hukori.ui

import com.hewei.hukori.model.DictionaryKind
import com.hewei.hukori.model.VariableType
import com.hewei.hukori.model.VariableValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellAndLibraryRedesignTest {
    @Test fun sortNormalizationCanonicalizesLegacyLowercaseValues() {
        assertEquals(COMMAND_SORT_NAME, normalizeCommandSort("name", command = true))
        assertEquals(COMMAND_SORT_UPDATED, normalizeCommandSort("updated", command = true))
        assertEquals(COMMAND_SORT_CREATED, normalizeCommandSort("created", command = true))
        assertEquals(COMMAND_SORT_CREATED, normalizeCommandSort("enabled", command = true))
        assertEquals(COMMAND_SORT_ENABLED, normalizeCommandSort("enabled", command = false))
        assertEquals(COMMAND_SORT_CREATED, normalizeCommandSort("unknown", command = false))
    }

    @Test fun logicalRouteDeduplicationIgnoresRandomVisitIdsAndDraftKeys() {
        assertTrue(isSameLogicalRoute(Route.ApplicationSetManager("k1"), Route.ApplicationSetManager("k2")))
        assertTrue(isSameLogicalRoute(Route.ContextMenus(key = "a"), Route.ContextMenus(key = "b")))
        assertFalse(isSameLogicalRoute(Route.ContextMenus(key = "a", section = "global"), Route.ContextMenus(key = "b", section = "app")))
        assertTrue(isSameLogicalRoute(Route.Editor("rule-1", true, visitId = "v1"), Route.Editor("rule-1", true, visitId = "v2")))
        assertFalse(isSameLogicalRoute(Route.Editor("rule-1", true), Route.Editor("rule-2", true)))
        assertTrue(isSameLogicalRoute(Route.Logs("r1"), Route.Logs("r1")))
        assertTrue(isSameLogicalRoute(Route.Hook, Route.Hook))
        assertTrue(isSameLogicalRoute(Route.Gestures, Route.Gestures))
    }

    @Test fun dictionaryAndVariableSummariesUseReadableChineseLabels() {
        assertEquals("空值", dictionaryKindLabel(DictionaryKind.NULL))
        assertEquals("文本", dictionaryKindLabel(DictionaryKind.STRING))
        assertEquals("整数", dictionaryKindLabel(DictionaryKind.INT64))
        assertEquals("布尔", dictionaryKindLabel(DictionaryKind.BOOLEAN))
        assertEquals("列表", dictionaryKindLabel(DictionaryKind.LIST))
        assertEquals("子字典", dictionaryKindLabel(DictionaryKind.DICTIONARY))
        assertEquals("对象", dictionaryKindLabel(DictionaryKind.OBJECT))

        assertEquals("未赋值", formatVariablePreview(VariableValue(isSet = false), null))
        assertEquals("••••••", formatVariablePreview(VariableValue(scalar = "secret", secret = true), null))
        assertEquals("真（true）", formatVariablePreview(VariableValue(scalar = "true", type = VariableType.BOOLEAN), null))
        assertEquals("假（false）", formatVariablePreview(VariableValue(scalar = "false", type = VariableType.BOOLEAN), null))
    }

    @Test fun eventCounterLabelsTranslateRawKeysToChinese() {
        assertEquals("方法 Hook", formatEventCounterLabel("hook.callback"))
        assertEquals("系统广播", formatEventCounterLabel("broadcast.received"))
        assertEquals("通知事件", formatEventCounterLabel("notification.posted"))
        assertEquals("按键事件", formatEventCounterLabel("key.chord"))
    }
}
