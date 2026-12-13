package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ExternalTriggersTest {
    @Test fun multipleShareTextPreservesOrderAndSingleTextCompatibility() {
        assertEquals("甲\n乙😀\n\n丙",ExternalTriggers.shareText(listOf("甲",StringBuilder("乙😀"),"",null,"丙"),true))
        assertEquals("单文本",ExternalTriggers.shareText("单文本",true))
        assertEquals("单文本",ExternalTriggers.shareText(StringBuilder("单文本"),false))
        assertEquals("",ExternalTriggers.shareText(null,true))
        assertEquals("",ExternalTriggers.shareText(emptyList<String>(),true))
    }
    @Test fun shareTextLimitsIncludeSeparatorsAndRejectWrongTypes() {
        val full="x".repeat(ExternalTriggers.MAX_TEXT)
        assertEquals(full,ExternalTriggers.shareText(full,false))
        assertEquals(full.dropLast(1)+"\n",ExternalTriggers.shareText(listOf(full.dropLast(1),""),true))
        listOf(full+"x",listOf(full,""),listOf("a",42),List(ExternalTriggers.MAX_TEXT+2){""},42).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { ExternalTriggers.shareText(value,true) }
        }
        assertThrows(IllegalArgumentException::class.java) { ExternalTriggers.shareText(listOf("text"),false) }
        val oversized=object:CharSequence {
            override val length=ExternalTriggers.MAX_TEXT+1
            override fun get(index:Int):Char=error("Must reject before copying")
            override fun subSequence(startIndex:Int,endIndex:Int):CharSequence=error("Must reject before copying")
            override fun toString():String=error("Must reject before copying")
        }
        assertThrows(IllegalArgumentException::class.java) { ExternalTriggers.shareText(oversized,true) }
    }

    @Test fun callParametersRemainIndependentAndPublicUriRedactsToken() {
        val params=buildJsonObject { put("url","private");put("nested",buildJsonObject { put("n",4) }) }
        val value=ExternalTriggers.parseCall(ExternalTriggers.callLink("测试 + &","secret-token",params))
        assertEquals("测试 + &",value.tag);assertEquals(params,value.params)
        assertFalse(value.publicUri.contains("secret-token"));assertFalse(value.publicUri.contains("token="))
        val spec=TriggerSpec(ExternalTriggers.CALL,configuration=mapOf("tag" to JsonPrimitive(value.tag)))
        assertTrue(ExternalTriggers.matches(spec,TriggerEvent(provider=spec.provider,userId=0,values=mapOf("callTag" to JsonPrimitive(value.tag)))))
    }
    @Test fun malformedCallsAndBrowserFieldsAreRejected() {
        listOf("hukori://trigger?tag=a&tag=b&token=t","hukori://run?tag=a&token=t","hukori://trigger?tag=a&token=t&params=[]", "hukori://trigger?tag=a&token=t#x").forEach {
            assertThrows(Exception::class.java) { ExternalTriggers.parseCall(it) }
        }
        listOf("file:///etc/a","javascript:alert(1)","https:///path","https://").forEach {
            assertThrows(Exception::class.java) { ExternalTriggers.browserValues(it) }
        }
        val values=ExternalTriggers.browserValues("https://example.com/a?q=1#fragment")
        assertEquals(JsonPrimitive("example.com"),values["host"])
        ExternalTriggers.validateEvent(TriggerEvent(provider=ExternalTriggers.BROWSER,userId=0,values=values))
        assertThrows(IllegalArgumentException::class.java) { ExternalTriggers.validateEvent(TriggerEvent(provider=ExternalTriggers.BROWSER,userId=0,values=values+("host" to JsonPrimitive("forged")))) }
    }
    @Test fun orderingCombinesSystemAndCustomAndPreservesUnknownItems() {
        val order=listOf("hukori:entry","android:16908321","android:16908319")
        val settings=ContextMenuSettings(entries=listOf(ContextMenuEntry("entry","自定义")),order=order,applicationOrders=mapOf("app" to order.reversed()))
        settings.validate()
        val items=listOf("unknown-a","android:16908319","unknown-b","hukori:entry","android:16908321")
        assertEquals(order+listOf("unknown-a","unknown-b"),ContextMenuSettings.sorted(items,settings.orderFor("other")){it})
        assertEquals(order.reversed()+listOf("unknown-a","unknown-b"),ContextMenuSettings.sorted(items,settings.orderFor("app")){it})
    }
}
