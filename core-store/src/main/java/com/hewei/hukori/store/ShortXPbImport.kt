package com.hewei.hukori.store

import com.google.protobuf.CodedInputStream
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

/** Bounded compatibility reader for the documented 2.0-prc list messages. Never opens ShortX directories. */
object ShortXPbImport {
    private data class Field(val number:Int,val wire:Int,val bytes:ByteArray?=null,val scalar:Long=0)
    private fun fields(bytes:ByteArray):List<Field> {
        val input=CodedInputStream.newInstance(bytes);input.setSizeLimit(64*1024*1024);input.setRecursionLimit(32)
        val result=ArrayList<Field>()
        while(!input.isAtEnd) {
            val tag=input.readTag();require(tag!=0 && result.size<100000)
            val number=tag ushr 3
            result+=when(tag and 7){0->Field(number,0,scalar=input.readInt64());2->Field(number,2,input.readByteArray());1->Field(number,1,scalar=input.readFixed64());5->Field(number,5,scalar=input.readFixed32().toLong());else->error("不支持的 Proto wire type")}
        }
        return result
    }
    fun parse(data:ByteArray,name:String):ImportPreview {
        require(data.size<=64*1024*1024)
        val command=when(name.lowercase()){ "das.pb","directactions.pb"->true;"rules.pb"->false;else->error("二进制导入仅接受明确的 rules.pb 或 das.pb 文件") }
        val input=CodedInputStream.newInstance(data);val length=input.readRawVarint32()
        require(length>=0 && length<=64*1024*1024 && input.totalBytesRead+length==data.size){"需要 length-delimited ShortX 列表"}
        val entries=fields(input.readRawBytes(length));require(entries.all{it.number==1&&it.wire==2}){"未知列表结构"}
        val issues=ArrayList<String>();val rules=ArrayList<RuleDefinition>()
        entries.forEachIndexed { index,entry ->
            try {
                val objectValue=rule(entry.bytes!!,command,issues)
                val preview=CommandTransfer.parse(objectValue.toString()+"\n###------###\n{\"type\":\"${if(command)"da" else "rule"}\"}")
                rules+=preview.rules;issues+=preview.issues
            }catch(e:Exception){issues+="第 ${index+1} 条：${e.message}"}
        }
        return ImportPreview("ShortX $name",rules,issues=issues.distinct())
    }
    private fun rule(bytes:ByteArray,command:Boolean,issues:MutableList<String>):JsonObject {
        val names=if(command)mapOf(1 to "actions",2 to "id",3 to "lastUpdateTime",4 to "createTime",6 to "title",7 to "description",8 to "versionCode",9 to "conflictPolicy",11 to "directActionSetId",13 to "icon",17 to "asyncMode",18 to "actionAsyncMode",19 to "requireMinShortXProtoVersion",20 to "iconColor")
            else mapOf(1 to "facts",2 to "conditions",3 to "actions",4 to "id",6 to "lastUpdateTime",7 to "createTime",9 to "title",10 to "description",11 to "isEnabled",12 to "condOp",16 to "asyncMode",17 to "versionCode",18 to "conflictPolicy",20 to "ruleSetId",23 to "icon",24 to "actionAsyncMode",25 to "requireMinShortXProtoVersion",26 to "iconColor")
        val values=linkedMapOf<String,JsonElement>("conflictPolicy" to JsonPrimitive(0))
        for(f in fields(bytes)) {
            val name=names[f.number]
            if(name==null){if(f.scalar!=0L||f.bytes?.isNotEmpty()==true)issues+="不支持顶层字段 ${f.number}";continue}
            if(name in setOf("actions","conditions","facts")) values[name]=JsonArray((values[name] as? JsonArray).orEmpty()+any(f.bytes!!,issues))
            else values[name]=if(f.wire==2)JsonPrimitive(f.bytes!!.toString(Charsets.UTF_8)) else if(name=="isEnabled")JsonPrimitive(f.scalar!=0L) else JsonPrimitive(f.scalar)
        }
        return JsonObject(values)
    }
    private fun any(bytes:ByteArray,issues:MutableList<String>,depth:Int=0):JsonObject {
        require(depth<16){"Proto 嵌套过深"}
        val f=fields(bytes);val type=f.firstOrNull{it.number==1}?.bytes?.toString(Charsets.UTF_8).orEmpty();val kind=type.substringAfterLast('/').substringAfterLast('.')
        val data=f.firstOrNull{it.number==2}?.bytes ?: ByteArray(0)
        if(kind in ShortXVariableImport.kinds)return variable(kind,type,data,issues,depth)
        if(kind in setOf("StringVar","Int64Var","BoolVar","StringListVar","Int64ListVar","BoolListVar"))return typed(kind,type,data)
        val condition=kind in setOf("MatchJS","MatchMVEL","True","False")
        val allowed=condition || kind in setOf("ExecuteJS","ExecuteMVEL","ShellCommand","NoAction","MethodHook","MethodHookConstraintParamsType","MethodHookConstraintParamsCount","MethodHookConstraintReturnType")
        if(!allowed){issues+="未实现的 ShortX 类型：$type";return buildJsonObject{put("@type",type)}}
        val mapping=when(kind) {
            "MethodHook"->mapOf(1 to "packageName",2 to "className",3 to "methodName",4 to "beforeMethod",5 to "expressions",6 to "lifecycle",7 to "constraint",99 to "note",100 to "id")
            "MethodHookConstraintParamsType"->mapOf(1 to "type")
            "MethodHookConstraintParamsCount"->mapOf(1 to "count")
            "MethodHookConstraintReturnType"->mapOf(1 to "type")
            else->mapOf(1 to if(kind=="ShellCommand")"command" else "expression",2 to if(kind=="ShellCommand")"singleShot" else "context",96 to if(condition)"isDisabled" else "unsupportedMapping",97 to if(condition)"unsupportedMapping" else "actionOnError",98 to if(condition)"isInvert" else "isDisabled",99 to "note",100 to "id")
        }
        val result=linkedMapOf<String,JsonElement>("@type" to JsonPrimitive(type))
        for(field in fields(data)) {
            val name=mapping[field.number]
            if(name==null||name=="unsupportedMapping"){if(field.scalar!=0L||field.bytes?.isNotEmpty()==true)issues+="$kind 不支持字段 ${field.number}";continue}
            if(kind=="MethodHook"&&name=="lifecycle"&&field.scalar!=2L)issues+="只支持 LoadedPackage 生命周期"
            val value=if(name=="expressions")buildJsonObject{for(item in fields(field.bytes!!)){require(item.wire==2&&item.number in 1..2);put(if(item.number==1)"expressionMVEL" else "contextKey",item.bytes!!.toString(Charsets.UTF_8))}}
                else if(name=="constraint")any(field.bytes!!,issues,depth+1) else if(field.wire==2)JsonPrimitive(field.bytes!!.toString(Charsets.UTF_8)) else if(name in setOf("beforeMethod","singleShot","isDisabled","isInvert"))JsonPrimitive(field.scalar!=0L) else JsonPrimitive(field.scalar)
            if(name in setOf("constraint","expressions")||kind=="MethodHookConstraintParamsType")result[name]=JsonArray((result[name] as? JsonArray).orEmpty()+value) else result[name]=value
        }
        if(kind=="MethodHook" && result["lifecycle"]?.jsonPrimitive?.intOrNull!=2)issues+="MethodHook 需要 LoadedPackage 生命周期"
        return JsonObject(result)
    }
    private fun typed(kind:String,type:String,data:ByteArray):JsonObject = buildJsonObject {
        put("@type",type)
        val list=kind.contains("List")
        val members=ArrayList<JsonElement>()
        for(f in fields(data)) {
            require(f.number==1){"未知变量值字段"}
            if(kind.startsWith("String"))members+=JsonPrimitive(requireNotNull(f.bytes).toString(Charsets.UTF_8))
            else if(f.wire==2) {
                val input=CodedInputStream.newInstance(f.bytes!!)
                while(!input.isAtEnd)members+=if(kind.startsWith("Bool"))JsonPrimitive(input.readBool())else JsonPrimitive(input.readInt64())
            }else members+=if(kind.startsWith("Bool"))JsonPrimitive(f.scalar!=0L)else JsonPrimitive(f.scalar)
        }
        if(list)put("values",JsonArray(members))else if(members.isNotEmpty())put("value",members.last())
    }
    private fun variable(kind:String,type:String,data:ByteArray,issues:MutableList<String>,depth:Int):JsonObject = buildJsonObject {
        put("@type",type)
        val condition=kind.startsWith("Evaluate")
        val names=when {
            kind.startsWith("Create")->mapOf(1 to if(kind.contains("Local"))"localVar" else "globalVar")
            kind.startsWith("Evaluate")->mapOf(1 to "op",2 to "varName",3 to "payload")
            kind=="WriteLocalVar"->mapOf(1 to "varName",2 to "valueAsString",3 to "autoCreateIfMissing")
            kind.startsWith("Write")->mapOf(1 to "varName",2 to "valueAsString",3 to "op",4 to "autoCreateIfMissing")
            else->mapOf(1 to "varName")
        }+mapOf(96 to if(condition)"isDisabled" else "customContextDataKey",97 to if(condition)"customContextDataKey" else "actionOnError",98 to if(condition)"isInvert" else "isDisabled",99 to "note",100 to "id")
        for(f in fields(data)) {
            val name=names[f.number]
            if(name==null){if(f.scalar!=0L||f.bytes?.isNotEmpty()==true)issues+="$kind 不支持字段 ${f.number}";continue}
            when(name) {
                "globalVar","localVar"->put(name,buildJsonObject {
                    for(v in fields(f.bytes!!))when(v.number) {
                        1->put("name",v.bytes!!.toString(Charsets.UTF_8))
                        2,3->put(if(v.number==2)"var" else "type",any(v.bytes!!,issues,depth+1))
                        5->put("isSecret",v.scalar!=0L)
                        4,6,7->{} // creator/note/time metadata does not execute behavior
                        else->issues+="未知变量声明字段 ${v.number}"
                    }
                })
                "payload"->put(name,buildJsonObject{fields(f.bytes!!).forEach{require(it.number==1);put("value",it.bytes!!.toString(Charsets.UTF_8))}})
                "customContextDataKey"->if(f.bytes?.isNotEmpty()==true)issues+="变量动作/条件不支持非空输出映射"
                "isDisabled","isInvert","autoCreateIfMissing"->put(name,f.scalar!=0L)
                else->put(name,if(f.wire==2)JsonPrimitive(f.bytes!!.toString(Charsets.UTF_8))else JsonPrimitive(f.scalar))
            }
        }
    }

}
