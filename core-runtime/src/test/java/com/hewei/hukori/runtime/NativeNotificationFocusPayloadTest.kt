package com.hewei.hukori.runtime

import com.hewei.hukori.model.NotificationSpec
import com.hewei.hukori.model.NotificationTemplate
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NativeNotificationFocusPayloadTest {
    @Test fun focusPayloadOmitsIslandAndPreservesNotificationActions() {
        val payload=NativeNotificationFocusPayload.encode(NotificationSpec(title="订单",text="运输中"),"owned-key",listOf("查看","取消","超额"),false)
        val root=Json.parseToJsonElement(payload).jsonObject.getValue("param_v2").jsonObject
        assertFalse(root.containsKey("param_island"))
        assertEquals("订单",root.getValue("baseInfo").jsonObject.getValue("title").jsonPrimitive.content)
        val actions=root.getValue("actions").jsonArray
        assertEquals(2,actions.size)
        actions.forEachIndexed { index,element ->
            val action=element.jsonObject
            assertEquals("miui.focus.action_$index",action.getValue("action").jsonPrimitive.content)
            // The plugin parses these as URI strings and mints another PendingIntent.
            // A Bundle reference must only use 'action' to retain the existing callback.
            assertFalse(action.containsKey("actionIntent"));assertFalse(action.containsKey("actionIntentType"))
        }
    }
    @Test fun progressAndIslandPreserveResourceReferencesAndDoNotCreateButtons() {
        val spec=NotificationSpec(title="下载",text="进度",template=NotificationTemplate.PROGRESS,progress="35",progressMax="200")
        val root=Json.parseToJsonElement(NativeNotificationFocusPayload.encode(spec,"key",emptyList(),true)).jsonObject.getValue("param_v2").jsonObject
        assertEquals(17,root.getValue("progressInfo").jsonObject.getValue("progress").jsonPrimitive.int)
        assertFalse(root.containsKey("actions"))
        assertEquals("miui.focus.pic_main",root.getValue("param_island").jsonObject.getValue("smallIslandArea").jsonObject
            .getValue("picInfo").jsonObject.getValue("pic").jsonPrimitive.content)
    }
}
