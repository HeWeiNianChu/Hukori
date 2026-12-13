package com.hewei.hukori.model

import kotlinx.serialization.json.*

object VariableCapabilities {
    val operations=listOf("create","set","update","clear","delete","read","names","describe","compare")
    val providers=operations.flatMap{op->listOf("variable.global.$op","variable.command.$op")}.toSet()+DictionaryCapabilities.providers+setOf("variable.local.create","variable.local.update","variable.local.compare")
    val conditions=providers.filter{it.endsWith(".compare") || it in DictionaryCapabilities.conditions}.toSet()
    val actions=providers-conditions
    fun definition(provider:String):CapabilityDefinition? = definitions.firstOrNull { it.script?.provider == provider }
        ?: if(provider.startsWith("variable.local.") && provider in providers) {
            definitions.first { it.script?.provider == provider.replace("variable.local.", "variable.global.") }.let {
                it.copy(id="builtin.$provider", name=it.name.replace("全局变量", "局部变量"), description="仅在本次执行内可用，保留 ShortX 局部变量语义", script=it.script!!.copy(provider=provider))
            }
        } else null
    /** Validate an instance at confirmation; catalog templates may intentionally have no name. */
    fun validateConfiguration(node:ScriptNode) {
        if(node.provider in DictionaryCapabilities.providers){DictionaryCapabilities.validate(node);return}
        val definition=definition(node.provider) ?: return
        val values=InputReferences.normalize(node.provider,node.configuration+node.boundParameters)
        val legacy=(values["legacy"] as? JsonPrimitive)?.booleanOrNull==true
        val fields=definition.parameters.filterNot{it.key=="value" || legacy && it.key=="operation"}
        val config=CapabilityRules.arguments(definition.copy(parameters=fields),values.filterKeys{key->fields.any{it.key==key}})+values
        fun text(key:String)=(config[key] as? JsonPrimitive)?.content.orEmpty()
        val op=node.provider.substringAfterLast('.')
        if(op!="names")VariableValues.name(text("name"))
        if(legacy && op=="update")require((config["legacyOp"] as? JsonPrimitive)?.intOrNull in 0..15){"未知 ShortX 修改方式"}
        if(legacy && op=="compare")require(text("operation") in VariableOperations.comparisons.take(13)){"未知 ShortX 比较方式"}
        if(op=="create" && (config["hasValue"] as? JsonPrimitive)?.booleanOrNull==true && !InputReferences.mayDeferValidation(text("value"))) {
            val kind=VariableKind.parse(text("type"))
            val value=config["value"] ?: JsonNull
            if(legacy) {
                if(kind.list)require(value is JsonArray){"列表初值需要 JSON 数组"}
            } else {
                val plain=if((kind.list || kind==VariableKind.DICTIONARY) && value is JsonPrimitive)CapabilityRules.plain(Wire.json.parseToJsonElement(value.content))else CapabilityRules.plain(value)
                if(kind.list)require(plain is List<*>){"列表初值需要 JSON 数组"}
                if(kind==VariableKind.OBJECT)require(plain==null || plain==""){"对象初值须来自上下文实例"}
                else VariableValues.encode(kind,if(kind==VariableKind.BOOLEAN && plain is String)plain.toBooleanStrict()else plain)
            }
        }
    }
    val definitions:List<CapabilityDefinition> by lazy {
        buildList {
            addAll(DictionaryCapabilities.definitions)
            for(local in listOf(false,true))for(op in operations) {
                val scope=if(local)"指令参数" else "全局变量"
                val provider="variable.${if(local)"command" else "global"}.$op"
                fun choice(key:String,label:String,values:List<String>,default:String)=ParameterField(key,label,ParameterType.CHOICE,defaultValue=JsonPrimitive(default),choices=values)
                val fields=buildList {
                    if(op!="names")add(ParameterField("name","名称",required=true))
                    if(op=="create")add(choice("type","类型",VariableKind.entries.map{it.label},"String"))
                    if(op=="update")add(choice("operation","修改方式",VariableOperations.writes,"Set"))
                    if(op=="compare")add(choice("operation","比较方式",VariableOperations.comparisons,"EqualTo"))
                    if(op in listOf("create","set","update","compare")) {
                        add(ParameterField("value","内容（支持变量引用；列表使用 JSON）",defaultValue=JsonPrimitive(""),multiline=true))
                        if(op=="create")add(ParameterField("hasValue","设置初值",ParameterType.BOOLEAN,defaultValue=JsonPrimitive(false)))
                    }
                }
                val verb=when(op){"create"->"新建";"set"->"写入";"update"->"修改";"clear"->"清空";"delete"->"删除";"read"->"读取";"names"->"获取全部名称 / ";"describe"->"查询状态 / ";else->"比较"}
                add(CapabilityDefinition(id="builtin.$provider",kind=if(op=="compare")CapabilityKind.CONDITION else CapabilityKind.ACTION,
                    name=verb+scope,description=if(local)"仅操作当前指令长期保存的参数" else "操作当前用户所有指令共享的变量",category=scope,
                    keywords=listOf("变量","参数","对象","实例","比较","GreaterThan"),icon=InputReferences.icon(op),parameters=fields,
                    outputs=if(op=="compare")"Boolean" else "result：实际值或操作结果，可自定义上下文键",script=ScriptNode(provider=provider),createdAt=0))
            }
        }
    }
}
