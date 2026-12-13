package com.hewei.hukori.ui

import com.hewei.hukori.ui.icons.IconEntry
import org.junit.Assert.*
import org.junit.Test

class IconCategoriesTest {
    private fun entry(id:String,name:String,family:String="Material") = IconEntry(id,name,family) { error("Filtering must not load vector drawings") }
    private val icons=listOf(entry("material:ContentCopy","ContentCopy"),entry("material:Wifi","Wifi"),
        entry("tabler:wifi","wifi","Tabler"),entry("app://example","中文应用","应用"))

    @Test fun searchesOriginalNamesAndChineseSynonymsAcrossCategoriesAndSources() {
        assertEquals(listOf("material:ContentCopy"),IconCategories.filter(icons,"全部","时间与日程"," CoNtEnT  copy ",emptyList()).map{it.id})
        assertEquals(listOf("material:ContentCopy"),IconCategories.filter(icons,"全部","全部","复制",emptyList()).map{it.id})
        assertEquals(listOf("app://example"),IconCategories.filter(icons,"全部","常用","中文",emptyList()).map{it.id})
        assertEquals(listOf("material:Wifi","tabler:wifi"),IconCategories.filter(icons,"Tabler","常用","WiFi",emptyList()).map{it.id})
    }

    @Test fun blankQueryRetainsCommonSourceAndRecentChoices() {
        assertEquals(listOf("material:ContentCopy","material:Wifi"),IconCategories.filter(icons,"全部","常用","  ",emptyList()).map{it.id})
        assertEquals(listOf("tabler:wifi","material:ContentCopy"),IconCategories.filter(icons,"全部","最近使用","",listOf("missing","tabler:wifi","material:ContentCopy")).map{it.id})
        assertTrue(IconCategories.filter(icons,"Miuix","最近使用","",listOf("tabler:wifi")).isEmpty())
        assertEquals(listOf("material:Wifi","tabler:wifi"),IconCategories.filter(icons,"全部","网络与连接","",emptyList()).map{it.id})
    }
    @Test fun glassSourceRetainsOriginalNamesAndIndependentRecentIdentity() {
        val library = listOf(entry("miuix:WiFi", "WiFi", "miuix"), entry("miuix-glass:WiFi", "WiFi", "glass"))
        assertEquals(listOf("miuix:WiFi", "miuix-glass:WiFi"), IconCategories.filter(library, "Glass", "全部", "wifi", emptyList()).map { it.id })
        assertEquals(listOf("miuix-glass:WiFi"), IconCategories.filter(library, "Glass", "全部", "", emptyList()).map { it.id })
        assertEquals(listOf("miuix-glass:WiFi", "miuix:WiFi"), IconCategories.filter(library, "全部", "最近使用", "",
            listOf("miuix-glass:WiFi", "miuix:WiFi")).map { it.id })
        assertEquals(listOf("miuix:WiFi", "miuix-glass:WiFi"), IconCategories.filter(library, "Glass", "全部", "网络", emptyList()).map { it.id })
    }

}
