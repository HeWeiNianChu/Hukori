package com.hewei.hukori.runtime

import com.hewei.hukori.model.NotificationSpec
import com.hewei.hukori.model.NotificationTemplate
import kotlinx.serialization.json.*

/** Checked against HyperOS17's Template/ActionInfo and the receiving V3 view holders. */
internal object NativeNotificationFocusPayload {
    fun encode(spec:NotificationSpec,key:String,actionTitles:List<String>,island:Boolean):String {
        fun pic()=buildJsonObject { put("type",1);put("pic","miui.focus.pic_main") }
        return buildJsonObject {
            putJsonObject("param_v2") {
                put("protocol",3);put("business","hukori.${key}");put("updatable",true)
                put("ticker",spec.title.take(40));put("isShowNotification",true);put("enableFloat",false)
                putJsonObject("baseInfo") { put("type",1);put("title",spec.title);put("content",spec.text);put("picFunction","miui.focus.pic_main") }
                if(spec.template==NotificationTemplate.PROGRESS)putJsonObject("progressInfo") {
                    put("progress",((spec.progress.toLongOrNull() ?: 0)*100/(spec.progressMax.toLongOrNull()?.coerceAtLeast(1) ?: 100)).coerceIn(0,100))
                }
                if(actionTitles.isNotEmpty())putJsonArray("actions") { actionTitles.take(2).forEachIndexed { i,title->add(buildJsonObject {
                    put("type",1);put("actionTitle",title);put("action","miui.focus.action_$i")
                }) } }
                if(island)putJsonObject("param_island") {
                    put("islandProperty",1);put("islandPriority",2)
                    putJsonObject("smallIslandArea") { put("picInfo",pic()) }
                    putJsonObject("bigIslandArea") {
                        putJsonObject("imageTextInfoLeft") { put("type",1);put("picInfo",pic());putJsonObject("textInfo") { put("title",spec.title) } }
                        putJsonObject("textInfo") { put("title",spec.text) }
                    }
                }
            }
        }.toString()
    }
}
