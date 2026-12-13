package com.hewei.hukori.model

import kotlinx.serialization.json.*

object VariableTriggers {
    const val ID = "variable.global.changed"
    val definition = CapabilityDefinition(id="builtin.trigger.variable.changed",kind=CapabilityKind.TRIGGER,
        name="全局变量变更",description="新增、值或类型改变、删除时触发；同值写入和启动加载不触发",category="变量",
        keywords=listOf("全局变量","变更","字典"),icon="material:DataObject",script=null,
        trigger=TriggerSpec(ID),createdAt=0)
    fun name(spec:TriggerSpec)=(spec.configuration["name"] as? JsonPrimitive)?.content.orEmpty()
    fun validate(spec:TriggerSpec,template:Boolean=false) {
        require(spec.configuration.keys.all{it=="name"}){"未知变量触发器参数"}
        spec.configuration["name"]?.let{require(it is JsonPrimitive && it.isString){"变量名称应为文本"}}
        val name=name(spec)
        if(name.isNotEmpty() && !(template && name=="{{name}}"))VariableValues.name(name)
    }
    fun matches(spec:TriggerSpec,event:TriggerEvent):Boolean {
        if(event.provider!=ID)return false
        val name=name(spec)
        return name.isEmpty() || listOf("name","oldName").any{(event.values[it] as? JsonPrimitive)?.contentOrNull==name}
    }
}
