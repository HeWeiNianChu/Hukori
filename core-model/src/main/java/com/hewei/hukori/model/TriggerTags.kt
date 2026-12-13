package com.hewei.hukori.model

import kotlinx.serialization.json.*

object TriggerTags {
    const val CONDITION="trigger.tag"
    val definition=CapabilityDefinition(id="builtin.condition.trigger.tag",kind=CapabilityKind.CONDITION,name="触发器标签",
        description="本次执行由指定标签的触发器触发；同一事件命中的多个标签均可匹配",category="运行上下文",keywords=listOf("触发器","标签","来源"),
        icon="material:Label",parameters=listOf(ParameterField("tag","触发器标签",required=true,defaultValue=JsonPrimitive(""))),
        script=ScriptNode(provider=CONDITION),createdAt=0)
    fun validate(node:ScriptNode,complete:Boolean=true) {
        val value=(node.configuration+node.boundParameters)["tag"]
        if (!complete && (value==null || value==JsonNull || value is JsonPrimitive && value.isString && value.content.isBlank())) return
        require(value is JsonPrimitive && value.isString && value.content.isNotBlank() && value.content.length<=256){"请填写触发器标签（最多 256 字符）"}
    }
    /** Only a trusted router may assign provenance; never accept caller-supplied tag strings. */
    fun matched(rule:RuleDefinition,event:TriggerEvent):TriggerEvent {
        val selected=rule.triggerInstances().filter{it.enabled && it.id in event.triggerIds && it.spec.provider==event.provider}
        return event.copy(triggerIds=selected.map{it.id},triggerTags=selected.map{it.tag}.filter(String::isNotBlank).distinct())
    }
}
