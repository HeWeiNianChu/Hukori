package com.hewei.hukori.model

import kotlinx.serialization.json.*

object CommandControls {
    const val ENABLED = "system.rule.enabled.set"
    const val STOP_ALL = "system.runtime.cancel.all"
    const val STOP_RULE = "system.runtime.cancel.rule"
    val providers = setOf(ENABLED, STOP_ALL, STOP_RULE)
    val definitions = providers.map { id -> CapabilityDefinition(
        id = "builtin.$id", name = when(id) { ENABLED -> "开关自动指令"; STOP_ALL -> "停止所有指令"; else -> "停止指定指令" },
        category = "指令", icon = "material:" + if(id == ENABLED) "ToggleOn" else "StopCircle",
        description = if(id == ENABLED) "设置自动指令是否接收新触发，不停止已经运行的实例。" else "取消此刻正在运行的实例，包含自身；不禁用指令，也不影响之后启动的实例。",
        parameters = buildList {
            if(id != STOP_ALL) add(ParameterField("ruleId", "指令", required = true, defaultValue = JsonPrimitive("")))
            if(id == ENABLED) add(ParameterField("operation", "操作", ParameterType.CHOICE, defaultValue = JsonPrimitive("ENABLE"), choices = listOf("ENABLE", "DISABLE", "TOGGLE")))
        }, script = ScriptNode(provider = id), outputs = "result：Map，保存的启用状态或请求取消的实例数；取消请求不等于资源已退出", createdAt = 0)
    }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val d = definitions.single { it.script?.provider == node.provider }
        val raw = d.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        val values = raw.mapValues { (key,value) -> require(value is JsonPrimitive && value != JsonNull) { "$key 需要简单值" }; value.content }
        if(node.provider != STOP_ALL && !template) require(values["ruleId"].orEmpty().isNotBlank() && values.getValue("ruleId").length <= 256) { "请选择指令" }
        if(node.provider == ENABLED) require(values["operation"] in setOf("ENABLE", "DISABLE", "TOGGLE")) { "启用操作无效" }
        return SystemControlPlan(node.provider,node.id,values)
    }
}

object ScreenTimeControls {
    const val READ = "system.screen.on_time.read"
    const val MATCH = "system.screen.on_time.condition"
    val actions = setOf(READ)
    val conditions = setOf(MATCH)
    val providers = actions + conditions
    val definitions = listOf(
        CapabilityDefinition(id="builtin.$READ",name="获取亮屏时间",category="屏幕",icon="material:Timer",description="读取当前连续亮屏或本次开机累计亮屏秒数。历史不完整时报告不可用。",
            parameters=listOf(ParameterField("mode","统计范围",ParameterType.CHOICE,defaultValue=JsonPrimitive("CONTINUOUS"),choices=listOf("CONTINUOUS","BOOT_TOTAL"))),script=ScriptNode(provider=READ),outputs="result：Long，完整亮屏秒数",createdAt=0),
        CapabilityDefinition(id="builtin.$MATCH",kind=CapabilityKind.CONDITION,name="亮屏时长",category="屏幕",icon="material:Timer",description="当前连续亮屏时间达到指定秒数。熄屏时不满足，无法确认起点时报告不可用。",
            parameters=listOf(ParameterField("seconds","至少亮屏秒数",defaultValue=JsonPrimitive("30"))),script=ScriptNode(provider=MATCH),outputs="result：Boolean",createdAt=0))
    fun parse(node:ScriptNode,deferred:Boolean=false):SystemControlPlan {
        val d=definitions.single { it.script?.provider==node.provider }
        val raw=d.parameters.associate { it.key to it.defaultValue }+node.configuration+node.boundParameters
        val values=raw.mapValues { (_,v)->require(v is JsonPrimitive && v!=JsonNull);v.content }
        if(node.provider==READ)require(values["mode"] in setOf("CONTINUOUS","BOOT_TOTAL"))
        else if(!(deferred && InputReferences.mayDeferValidation(values.getValue("seconds"))))require(values["seconds"]?.toLongOrNull()?.let{it in 0..Long.MAX_VALUE/1000}==true){"亮屏秒数无效"}
        return SystemControlPlan(node.provider,node.id,values)
    }
}

object QuickSettingsTiles {
    const val CLICK="system.quick_settings.tile.click"
    const val STATE="system.quick_settings.tile.state"
    val actions=setOf(CLICK)
    val conditions=setOf(STATE)
    val providers=actions+conditions
    val definitions=providers.map { id -> CapabilityDefinition(id="builtin.$id",kind=if(id==STATE)CapabilityKind.CONDITION else CapabilityKind.ACTION,
        name=if(id==STATE)"磁贴状态" else "点击磁贴",category="通知面板",icon="material:Dashboard",
        description=if(id==STATE)"按准确 tileSpec 读取磁贴状态，区分不可用、未激活和已激活。" else "按准确 tileSpec 提交一次点击；提交不代表磁贴状态已经改变。",
        parameters=listOf(ParameterField("tileSpec","磁贴 tileSpec",required=true,defaultValue=JsonPrimitive("")))+
            if(id==STATE)listOf(ParameterField("state","状态",ParameterType.CHOICE,defaultValue=JsonPrimitive("ACTIVE"),choices=listOf("ACTIVE","INACTIVE","UNAVAILABLE")))else emptyList(),
        script=ScriptNode(provider=id),outputs=if(id==STATE)"result：Boolean" else "result：Map，status=SUBMITTED、tileSpec",createdAt=0) }
    fun parse(node:ScriptNode,deferred:Boolean=false,template:Boolean=false):SystemControlPlan {
        val d=definitions.single { it.script?.provider==node.provider }
        val raw=d.parameters.associate{it.key to it.defaultValue}+node.configuration+node.boundParameters
        val values=raw.mapValues { (_,v)->require(v is JsonPrimitive && v!=JsonNull);v.content }
        if(!template)require(values["tileSpec"].orEmpty().isNotBlank() && values.getValue("tileSpec").length<=1024){"请输入准确的 tileSpec"}
        if(node.provider==STATE)require(values["state"] in setOf("ACTIVE","INACTIVE","UNAVAILABLE"))
        return SystemControlPlan(node.provider,node.id,values)
    }
}
