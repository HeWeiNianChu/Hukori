package com.hewei.hukori.model

import kotlinx.serialization.json.*

object NfcTriggers {
    const val ID = "system.nfc.tag"
    const val PACKAGE = "com.android.nfc"
    val definition=CapabilityDefinition(id="builtin.trigger.nfc.tag",kind=CapabilityKind.TRIGGER,name="NFC 标签",
        description="系统发现 NFC 标签时触发；只匹配 UID，不改变系统读卡策略",category="设备",keywords=listOf("NFC","标签","读卡","UID"),
        icon="material:Nfc",script=null,trigger=TriggerSpec(ID),createdAt=0)
    fun normalize(value:String):String {
        require(value.length<=256){"NFC UID 过长"}
        val hex=value.filterNot{it.isWhitespace() || it==':' || it=='-'}.uppercase(java.util.Locale.ROOT)
        require(hex.length<=128 && hex.length%2==0 && hex.all{it in '0'..'9' || it in 'A'..'F'}){"UID 应为完整的十六进制字节"}
        return hex
    }
    fun uid(spec:TriggerSpec)=normalize((spec.configuration["uid"] as? JsonPrimitive)?.content.orEmpty())
    fun validate(spec:TriggerSpec,template:Boolean=false) {
        require(spec.configuration.keys.all{it=="uid"}){"未知 NFC 参数"}
        spec.configuration["uid"]?.let{require(it is JsonPrimitive && it.isString){"UID 应为文本"}}
        if(!(template && (spec.configuration["uid"] as? JsonPrimitive)?.content=="{{uid}}"))uid(spec)
    }
    fun matches(spec:TriggerSpec,event:TriggerEvent):Boolean {
        if(event.provider!=ID || event.truncated)return false
        val raw=(event.values["uid"] as? JsonPrimitive)?.contentOrNull ?: return false
        val actual=runCatching{normalize(raw)}.getOrNull()?.takeIf{it.isNotEmpty()} ?: return false
        return uid(spec).let{it.isEmpty() || it==actual}
    }
}
