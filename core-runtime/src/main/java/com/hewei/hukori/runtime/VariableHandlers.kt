package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

object VariableHandlers {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost) {
        DictionaryHandlers.register(handlers,host)
        for(provider in VariableCapabilities.providers-DictionaryCapabilities.providers)handlers.registerPrepared(provider,{node->
            val config=InputReferences.normalize(provider,node.configuration+node.boundParameters)
            fun text(key:String,default:String="")=(config[key] as? JsonPrimitive)?.content ?: default
            val local=provider.startsWith("variable.command.")
            val op=provider.substringAfterLast('.')
            val name=text("name");if(op!="names")VariableValues.name(name)
            val operation=text("operation",if(op=="compare")"EqualTo" else "Set")
            val legacy=(config["legacy"] as? JsonPrimitive)?.booleanOrNull==true
            val raw=config["value"] ?: JsonPrimitive("")
            PreparedScript { bindings,token ->
                token.check()
                val registry=if(provider.startsWith("variable.local."))bindings["__hukori_locals"] as VariableRegistry else host.variables ?: error("变量服务不可用")
                val scope=if(local)registry.space(VariableInvocation.current()?.owner ?: error("缺少指令作用域"))else registry.global
                val before=ObservedCells.cell(registry,scope,name,bindings)
                fun operand():Any? {
                    val resolved=if(raw is JsonPrimitive && raw.isString) InputReferences.resolve(raw.content, RuntimeInputReferences(host,bindings))
                        else InputReferences.Result(CapabilityRules.plain(raw))
                    val value=resolved.value
                    if(legacy) return value
                    if(op=="update" && operation !in listOf("Set","Override","AppendToLast","AppendToFirst","DeleteValue"))return value
                    val kind=if(op=="create")VariableKind.parse(text("type","String"))else before?.definition?.let(VariableKind::of) ?: return value
                    if(resolved.wholeReference)return DictionaryInputs.unwrap(value)
                    if(kind==VariableKind.OBJECT) { require(value==null || value==""){"Object 初值必须来自真实上下文对象"};return null }
                    val scalar=value as? String ?: return value
                    if(op=="compare" && operation in listOf("NotSet","HasBeenSet","IsEmpty","IsNotEmpty","IsExists","IsNotExists"))return null
                    if((kind.list || kind==VariableKind.DICTIONARY) && !(op=="update" && operation in listOf("AppendToLast","AppendToFirst","DeleteValue")))return CapabilityRules.plain(Wire.json.parseToJsonElement(scalar))
                    return when(kind.element){VariableType.INT64->scalar.toLong();VariableType.BOOLEAN->scalar.toBooleanStrict();else->scalar}
                }
                when(op) {
                    "create" -> {
                        val kind=VariableKind.parse(text("type","String"));val initial=if((config["hasValue"] as? JsonPrimitive)?.booleanOrNull==true)operand()else null
                        if(legacy && before!=null)registry.delete(scope,name)
                        if(legacy) {
                            val values=if(kind.list)(initial as? List<*>)?.map{it.toString()}.orEmpty()else null
                            registry.define(scope,name,VariableValue(initial?.toString().orEmpty(),values,kind.element,initial!=null,text("secret","false")=="true"))
                        }else registry.create(scope,name,kind,initial)
                        true
                    }
                    "set" -> {registry.set(scope,name,operand());true}
                    "clear" -> {registry.clear(scope,name);true}
                    "delete" -> registry.delete(scope,name)
                    "read" -> (before ?: error("变量不存在：$name")).value
                    "names" -> registry.names(scope)
                    "describe" -> registry.info(scope,name)?.let { mapOf("name" to it.name,"kind" to it.kind,"isSet" to it.isSet,"saved" to it.saved,"objectClass" to it.objectClass,"references" to it.references,"error" to it.error) }
                    "update" -> {
                        if(legacy) {
                            val index=text("legacyOp").toInt()
                            check(before!=null || text("autoCreate","false")=="true"){"变量不存在：$name"}
                            val target=if(provider.startsWith("variable.local."))object:RuntimeHost by host {override val variables=registry}else host
                            ShortXBridge(target){it.id}.writeGlobalVarWithOp(name,operand()?.toString().orEmpty(),index)
                        }else registry.modify(scope,name,operation,operand())
                        true
                    }
                    "compare" -> VariableOperations.compare(before?.definition,before?.value,operation,operand(),legacy).let{if(legacy && before==null && node.invert)!it else it}
                    else -> error("不支持的变量动作")
                }
            }
        },ConditionHandler{it as? Boolean ?: false})
    }
}
