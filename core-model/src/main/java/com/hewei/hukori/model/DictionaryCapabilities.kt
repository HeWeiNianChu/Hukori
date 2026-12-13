package com.hewei.hukori.model

import kotlinx.serialization.json.*

object DictionaryCapabilities {
    val operations=listOf("create","set","get","setEntry","getEntry","deleteEntry","listKeys","size","clear","delete","containsKey","compareEntry")
    val providers=operations.flatMap{listOf("dictionary.global.$it","dictionary.command.$it")}.toSet()
    val conditions=providers.filter{it.endsWith(".containsKey") || it.endsWith(".compareEntry")}.toSet()
    val definitions by lazy { providers.map{provider->
        val op=provider.substringAfterLast('.');val local=provider.startsWith("dictionary.command.")
        val title=mapOf("create" to "新建","set" to "替换","get" to "读取","setEntry" to "写入条目 / ","getEntry" to "读取条目 / ","deleteEntry" to "删除条目 / ","listKeys" to "获取全部键 / ","size" to "获取大小 / ","clear" to "清空","delete" to "删除","containsKey" to "包含键 / ","compareEntry" to "比较条目 / ")
        CapabilityDefinition(id="builtin.$provider",kind=if(provider in conditions)CapabilityKind.CONDITION else CapabilityKind.ACTION,
            name=title.getValue(op)+(if(local)"指令字典" else "全局字典"),description=if(local)"仅操作当前指令的字典参数" else "操作当前用户所有指令共享的字典",category=if(local)"指令参数" else "全局变量",
            keywords=listOf("字典","Dictionary","键","对象","GreaterThan"),icon=InputReferences.icon(op),parameters=buildList {
                add(ParameterField("name","字典名称",required=true))
                if(op in listOf("setEntry","getEntry","deleteEntry","containsKey","compareEntry"))add(ParameterField("key","键",required=true))
                if(op=="compareEntry")add(ParameterField("operation","比较方式",ParameterType.CHOICE,defaultValue=JsonPrimitive("EqualTo"),choices=VariableOperations.comparisons))
                if(op in listOf("create","set","setEntry","compareEntry")) {
                    add(ParameterField("value","内容（JSON 或变量引用）",defaultValue=JsonPrimitive(if(op in listOf("create","set"))"{}" else ""),multiline=true))
                    if(op=="setEntry")add(ParameterField("object","保管对象实例",ParameterType.BOOLEAN,defaultValue=JsonPrimitive(false)))
                }
            },outputs=if(provider in conditions)"Boolean" else "result：字典、条目、键列表或操作结果",script=ScriptNode(provider=provider),createdAt=0)
    }}
    /** Empty editor content has the same meaning as an omitted operand; explicit JSON stays intact. */
    fun literal(raw: JsonElement?, wholeDictionary: Boolean): DictionaryValue {
        val fallback = if(wholeDictionary) "{}" else "null"
        val value = raw ?: JsonPrimitive(fallback)
        return if(value is JsonPrimitive && value.isString) DictionaryValues.fromJson(value.content.ifBlank { fallback })
            else DictionaryValues.encode(CapabilityRules.plain(value))
    }
    fun validate(node:ScriptNode) {
        if(node.provider !in providers)return
        val definition=definitions.first{it.script?.provider==node.provider}
        val fields=definition.parameters.filterNot{it.key=="value"}
        val values=InputReferences.normalize(node.provider,node.configuration+node.boundParameters)
        val config=CapabilityRules.arguments(definition.copy(parameters=fields),values.filterKeys{k->fields.any{it.key==k}})+values
        fun text(key:String)=(config[key] as? JsonPrimitive)?.content.orEmpty()
        VariableValues.name(text("name"))
        if(fields.any{it.key=="key"})VariableValues.name(text("key"))
        val op=node.provider.substringAfterLast('.')
        if(op=="compareEntry")require(text("operation") in VariableOperations.comparisons)
        if(op in listOf("create","set","setEntry","compareEntry") && !InputReferences.mayDeferValidation(text("value"))) {
            require(config["object"]!=JsonPrimitive(true)){"对象实例必须使用变量引用"}
            if(op=="compareEntry" && text("operation") in listOf("NotSet","HasBeenSet","IsEmpty","IsNotEmpty","IsExists","IsNotExists"))return
            val value=literal(config["value"], op in listOf("create","set"))
            if(op in listOf("create","set"))require(value.kind==DictionaryKind.DICTIONARY){"需要 JSON 对象"}
        }
    }
}
