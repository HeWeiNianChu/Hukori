package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

internal object DictionaryHandlers {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost) {
        for(provider in DictionaryCapabilities.providers)handlers.registerPrepared(provider,{node->
            DictionaryCapabilities.validate(node)
            val config=InputReferences.normalize(provider,node.configuration+node.boundParameters)
            fun text(key:String,default:String="")=(config[key] as? JsonPrimitive)?.content ?: default
            val name=text("name");val key=text("key");val op=provider.substringAfterLast('.')
            val comparison=text("operation","EqualTo")
            val raw=config["value"] ?: JsonPrimitive(if(op in listOf("create","set"))"{}" else "null")
            val dynamic=raw is JsonPrimitive && raw.isString && InputReferences.mayReference(raw.content)
            val needsValue=op in listOf("create","set","setEntry","compareEntry") && !(op=="compareEntry" && comparison in listOf("NotSet","HasBeenSet","IsEmpty","IsNotEmpty","IsExists","IsNotExists"))
            val literal=if(needsValue && !dynamic) {
                DictionaryCapabilities.literal(raw, op in listOf("create","set"))
            }else null
            PreparedScript{bindings,token->
                token.check();val r=host.variables ?: error("变量服务不可用")
                val scope=if(provider.startsWith("dictionary.command."))r.space(VariableInvocation.current()?.owner ?: error("缺少指令作用域"))else r.global
                fun operand():DictionaryValue {
                    literal?.let{return it}
                    if(dynamic) {
                        val resolved=InputReferences.resolve((raw as JsonPrimitive).content,RuntimeInputReferences(host,bindings))
                        if(resolved.wholeReference) return if(text("object")=="true") DictionaryValues.objectValue(DictionaryInputs.unwrap(resolved.value)) else DictionaryInputs.encode(resolved.value)
                        require(text("object")!="true"){"对象实例必须使用有效变量引用"}
                        return DictionaryValues.fromJson(resolved.value as String)
                    }
                    return DictionaryValue(DictionaryKind.NULL)
                }
                when(op) {
                    "create"->{r.create(scope,name,VariableKind.DICTIONARY,operand());true}
                    "set"->{r.set(scope,name,operand(),expectedKind=VariableKind.DICTIONARY);true}
                    "get"->r.dictionary(scope,name).value
                    "getEntry"->r.dictionaryEntry(scope,name,key)?.let{DictionaryValues.decode(it)}
                    "setEntry"->{r.setDictionaryEntry(scope,name,key,operand());true}
                    "deleteEntry"->r.removeDictionaryEntry(scope,name,key)
                    "listKeys"->r.dictionary(scope,name).definition.dictionary?.keys() ?: emptyList<String>()
                    "size"->(r.dictionary(scope,name).definition.dictionary?.entries?.size ?: 0).toLong()
                    "containsKey", "compareEntry" -> {
                        val cell = ObservedCells.cell(r,scope,name,bindings) ?: error("变量不存在：$name")
                        require(cell.definition.type == VariableType.DICTIONARY) { "需要 Dictionary" }
                        val entry = cell.definition.dictionary?.entries?.get(key)
                        if (op == "containsKey") entry != null else DictionaryValues.compare(entry,comparison,operand())
                    }
                    "clear"->{r.clearDictionary(scope,name);true}
                    "delete"->{r.deleteDictionary(scope,name)}
                    else->error("未知字典操作")
                }
            }
        },ConditionHandler{it as? Boolean ?: false})
    }
}
