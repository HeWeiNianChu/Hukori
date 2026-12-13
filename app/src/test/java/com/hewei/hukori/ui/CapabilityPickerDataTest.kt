package com.hewei.hukori.ui

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CapabilityPickerDataTest {
    @Test fun helpAffordanceUsesMeaningfulDescriptionsAndStableBuiltinProviders() {
        val custom = CapabilityCard("custom.wifi", 1, CapabilityKind.TRIGGER, "无线网络", "仅家庭网络生效", provider = StateTriggers.WIFI)
        assertEquals("仅家庭网络生效", pickerDescription(custom))
        assertNull(pickerDescription(custom.copy(id = "builtin.wifi")))
        assertEquals("仅家庭网络生效", meaningfulPickerDescription(custom.copy(id = "builtin.wifi")))
        for (text in listOf("", "  ", "暂无说明", "无线网络。", "无线网络")) {
            assertNull(pickerDescription(custom.copy(description = text)))
        }
        assertEquals("默认跟随上网卡", pickerDescription(custom.copy(id = "builtin.mobile", provider = StateTriggers.MOBILE_DATA, description = "默认跟随上网卡")))
        assertEquals("判断息屏运行控制状态", pickerDescription(custom.copy(id = "builtin.screen", provider = DeviceCapabilities.SCREEN_MATCH, description = "判断息屏运行控制状态")))
        val catalog = PickerCatalog(1, listOf(custom.copy(id = "builtin.wifi")))
        assertEquals(1, catalog.groups(PICKER_ALL, "家庭网络", emptyList()).single().cards.size)
    }

    private fun card(id: String, category: String = "工具", name: String = id, kind: CapabilityKind = CapabilityKind.ACTION) =
        CapabilityCard(id, 1, kind, name, category = category)

    @Test fun categoriesAndSearchIncludeTheLastPageAndCacheOnlyTheRequestedGeneration() = runBlocking<Unit> {
        val rows = (0..204).map { card("item.$it", if (it >= 200) "最后一页分类" else "工具") }
        var generation = 7L
        var calls = 0
        val loader = CapabilityPickerCatalog { q ->
            calls++
            assertEquals(CapabilityKind.ACTION, q.kind)
            assertEquals(100, q.limit)
            val offset = q.cursor.toIntOrNull() ?: 0
            CapabilityPage(rows.drop(offset).take(q.limit), if (offset + q.limit < rows.size) "${offset + q.limit}" else "", generation)
        }
        val catalog = loader.load(CapabilityKind.ACTION, generation)
        assertEquals(205, catalog.cards.size)
        assertEquals(3, calls)
        assertEquals(listOf("item.204"), catalog.groups(PICKER_ALL, "204", emptyList()).flatMap { it.cards }.map { it.id })
        assertEquals(5, catalog.groups(pickerCategoryKey("最后一页分类"), "", emptyList()).single().cards.size)
        assertSame(catalog, loader.load(CapabilityKind.ACTION, generation))
        assertEquals(3, calls)
        generation++
        assertNotSame(catalog, loader.load(CapabilityKind.ACTION, generation))
        assertEquals(6, calls)
    }

    @Test fun mixedGenerationsAndRepeatedCursorsNeverBecomeCachedCatalogs() = runBlocking<Unit> {
        var broken = true
        var calls = 0
        val loader = CapabilityPickerCatalog { q ->
            calls++
            CapabilityPage(listOf(card(if (q.cursor.isEmpty()) "first" else "last")),
                if (q.cursor.isEmpty()) "next" else "", if (broken && q.cursor.isNotEmpty()) 2L else 1L)
        }
        assertThrows(IllegalStateException::class.java) { runBlocking { loader.load(CapabilityKind.ACTION, 1) } }
        broken = false
        assertEquals(2, loader.load(CapabilityKind.ACTION, 1).cards.size)
        assertEquals(4, calls)
        val repeated = CapabilityPickerCatalog { CapabilityPage(listOf(card("same")), "repeat", 1) }
        assertThrows(IllegalStateException::class.java) { runBlocking { repeated.load(CapabilityKind.ACTION, 1) } }
    }

    @Test fun cancellationAfterBlockingReadDoesNotPublishAPartialSnapshot() = runBlocking<Unit> {
        var calls = 0
        lateinit var reading: Job
        val loader = CapabilityPickerCatalog {
            calls++
            if (calls == 1) reading.cancel()
            CapabilityPage(listOf(card("complete")), generation = 1)
        }
        reading = launch(start = CoroutineStart.LAZY) { loader.load(CapabilityKind.ACTION, 1); fail("Cancelled load returned") }
        reading.start()
        reading.join()
        assertEquals(listOf("complete"), loader.load(CapabilityKind.ACTION, 1).cards.map { it.id })
        assertEquals(2, calls)
    }

    @Test fun searchRespectsCategoryAndRecentOrderWithoutChangingTheCategoryRail() {
        val catalog = PickerCatalog(1, listOf(
            card("one", "全部", "WiFi").copy(description = "连接网络", keywords = listOf("WLAN")),
            card("two", "工具", "网络"), card("three", "工具", "屏幕")))
        val categories = catalog.categories
        assertEquals(listOf("one"), catalog.groups(pickerCategoryKey("全部"), "wLaN", emptyList()).single().cards.map { it.id })
        assertTrue(catalog.groups(pickerCategoryKey("工具"), "wlan", emptyList()).isEmpty())
        assertEquals(listOf("one", "two"), catalog.groups(PICKER_RECENT, "网络", listOf("missing", "three", "one", "two", "one"))
            .single().cards.map { it.id })
        assertEquals(categories, catalog.categories)
        assertTrue(catalog.groups(PICKER_ALL, "不存在的词", emptyList()).isEmpty())
    }

    @Test fun allMetadataFieldsUseTheExistingUnicodeCaseFolding() {
        val catalog = PickerCatalog(1, listOf(card("unicode", "系统", "İSTANBUL").copy(description = "检查😀通知", keywords = listOf("Σ"))))
        for (query in listOf("istanbul", "😀", "系统", "ς")) {
            assertEquals("unicode", catalog.groups(PICKER_ALL, query, emptyList()).single().cards.single().id)
        }
    }

    @Test fun recentIsDeduplicatedBeforeTruncationAndTypesAndArchivesAreExcluded() = runBlocking<Unit> {
        val previous = (0..199).map { "item.$it" }
        val moved = pickerRecent("item.199", previous)
        assertEquals("item.199", moved.first())
        assertEquals(200, moved.size)
        assertEquals(previous.toSet(), moved.toSet())
        val loader = CapabilityPickerCatalog { CapabilityPage(listOf(card("action"), card("condition", kind = CapabilityKind.CONDITION),
            card("archived").copy(archived = true), card("action")), generation = 1) }
        assertEquals(listOf("action"), loader.load(CapabilityKind.ACTION, 1).groups(PICKER_RECENT, "", listOf("condition", "archived", "action"))
            .single().cards.map { it.id })
    }

    @Test fun searchTrimsTokenizesIgnoresHyphensAndSupportsFavoritesAndTotalMatches() {
        val catalog = PickerCatalog(1, listOf(
            card("wifi.toggle", "连接", "Wi-Fi 开关").copy(description = "切换无线网络"),
            card("bt.toggle", "连接", "蓝牙开关"),
            card("screen.lock", "屏幕", "锁屏"),
        ))
        assertEquals(listOf("wifi.toggle"), catalog.groups(PICKER_ALL, "  wifi  开关 ", emptyList()).single().cards.map { it.id })
        assertEquals(1, catalog.totalMatches("wifi"))
        assertTrue(catalog.groups(pickerCategoryKey("屏幕"), "wifi", emptyList()).isEmpty())
        assertEquals(listOf("screen.lock", "wifi.toggle"), catalog.groups(PICKER_FAVORITE, "", emptyList(), listOf("screen.lock", "wifi.toggle")).single().cards.map { it.id })
    }
}
