package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** Bounded variable subset of ShortX 2.0-prc; never treats local variables as persistent parameters. */
object ShortXVariableImport {
    val kinds=setOf("CreateGlobalVar","DeleteGlobalVar","WriteGlobalVar","EvaluateGlobalVar","CreateLocalVar","WriteLocalVar","EvaluateLocalVar")
    private val writes=listOf("Auto","AppendToLast","AppendToFirst","Override","DeleteValue","DeleteLast","DeleteFirst","Clear","Reverse","Shuffle","Plus1","Minus1","Invert","PlusDelta","MinusDelta","RemoveAtIndex")
    fun node(obj:JsonObject,condition:Boolean):ScriptNode {
        fun text(key:String)=(obj[key] as? JsonPrimitive)?.content.orEmpty()
        fun bool(key:String)=(obj[key] as? JsonPrimitive)?.booleanOrNull==true
        val kind=text("@type").substringAfterLast('/').substringAfterLast('.')
        require(kind in kinds && condition==kind.startsWith("Evaluate")){"变量动作/条件类型不匹配"}
        val local=kind.contains("Local")
        val op=when{kind.startsWith("Create")->"create";kind.startsWith("Delete")->"delete";kind.startsWith("Write")->"update";else->"compare"}
        val supported=setOf("@type","varName","globalVar","localVar","valueAsString","autoCreateIfMissing","op","payload","customContextDataKey","actionOnError","isDisabled","isInvert","note","id")
        obj.filterKeys{it !in supported}.forEach{(key,value)->require(value==JsonNull || value==JsonPrimitive(false) || value==JsonPrimitive(0) || value==JsonPrimitive("")){"变量配置未支持：$key"}}
        val mapping=obj["customContextDataKey"] as? JsonObject
        require(mapping==null || mapping.isEmpty() || (mapping["keys"] as? JsonArray).isNullOrEmpty()){ "变量条件/修改动作没有可映射的上下文输出" }
        val config=buildJsonObject {
            put("legacy",true);put("name",text("varName"));put("source","literal")
            when(op) {
                "create" -> {
                    val global=(obj[if(local)"localVar" else "globalVar"] as? JsonObject) ?: error("缺少变量声明")
                    val name=(global["name"] as? JsonPrimitive)?.content ?: error("缺少变量名称")
                    val type=type(global["type"] as? JsonObject ?: global["var"] as? JsonObject ?: error("缺少变量类型"))
                    val value=global["var"] as? JsonObject
                    put("secret",(global["isSecret"] as? JsonPrimitive)?.booleanOrNull==true)
                    put("name",name);put("type",type.label);put("hasValue",value!=null)
                    put("value",if(value==null)JsonNull else if(type.list)value["values"] ?: JsonArray(emptyList())else value["value"] ?: when(type.element){VariableType.INT64->JsonPrimitive(0L);VariableType.BOOLEAN->JsonPrimitive(false);else->JsonPrimitive("")})
                    put("declaration",Wire.json.encodeToJsonElement(VariableValue.serializer(),type.empty()))
                }
                "update" -> {
                    val raw=text("op").substringAfterLast('_')
                    val index=if(local)0 else raw.toIntOrNull() ?: writes.indexOf(raw.ifEmpty{"Auto"})
                    require(index in writes.indices){"未知 ShortX 写入操作：$raw"}
                    put("legacyOp",index);put("operation",writes[index]);put("value",text("valueAsString"));put("autoCreate",bool("autoCreateIfMissing"))
                }
                "compare" -> {
                    val raw=text("op");val index=raw.toIntOrNull() ?: VariableOperations.comparisons.indexOf(raw.ifEmpty{"GreaterThan"})
                    require(index in 0..12){"未知 ShortX 比较操作：$raw"}
                    put("operation",VariableOperations.comparisons[index]);put("value",(obj["payload"] as? JsonObject)?.get("value") ?: JsonPrimitive(""))
                }
            }
        }
        return ScriptNode(provider="variable.${if(local)"local" else "global"}.$op",configuration=config,enabled=!bool("isDisabled"),invert=bool("isInvert"),
            continueOnError=!condition && text("actionOnError") in listOf("","Continue","0"),note=text("note"))
    }
    private fun type(obj:JsonObject):VariableKind=when((obj["@type"] as? JsonPrimitive)?.content?.substringAfterLast('/')?.substringAfterLast('.')) {
        "StringVar"->VariableKind.STRING;"StringListVar"->VariableKind.STRING_LIST;"Int64Var"->VariableKind.INT;"Int64ListVar"->VariableKind.INT_LIST
        "BoolVar"->VariableKind.BOOLEAN;"BoolListVar"->VariableKind.BOOLEAN_LIST;else->error("不支持的 ShortX 变量类型")
    }
}
