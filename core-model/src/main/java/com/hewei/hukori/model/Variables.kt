package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import java.math.BigInteger
import java.util.Collections

/** Stable names are used in scripts and shares; the existing wire type ordinals stay unchanged. */
enum class VariableKind(val element: VariableType, val list: Boolean = false, val label: String) {
    STRING(VariableType.STRING, label="String"), STRING_LIST(VariableType.STRING,true,"String List"),
    INT(VariableType.INT64,label="Int"), INT_LIST(VariableType.INT64,true,"Int List"),
    BOOLEAN(VariableType.BOOLEAN,label="Boolean"), BOOLEAN_LIST(VariableType.BOOLEAN,true,"Boolean List"),
    OBJECT(VariableType.OBJECT,label="Object"), DICTIONARY(VariableType.DICTIONARY,label="Dictionary");
    fun empty() = VariableValue(type=element,items=if(list) emptyList() else null,isSet=false)
    companion object {
        fun parse(name:String):VariableKind = entries.firstOrNull { it.name == name.uppercase().replace(' ','_') || it.label.equals(name,true) }
            ?: when(name.uppercase()) { "INT64" -> INT; "INT64_LIST" -> INT_LIST; else -> error("未知变量类型：$name") }
        fun of(value:VariableValue)=entries.first { it.element==value.type && it.list==(value.items!=null) }
    }
}

@Serializable data class VariableInfo(val name:String,val kind:String,val isSet:Boolean,val revision:Long,
    val saved:Boolean=true,val objectClass:String="",val references:Int=0,val cleanup:String="",val error:String="",val entryCount:Int=0,val objectCount:Int=0)

/** Values on the wire are data only. A live Object is never serialized into VariableValue. */
object VariableValues {
    fun name(value:String):String {
        require(value.isNotBlank() && value.length<=128 && value.none { it.isISOControl() }) { "变量名称须为 1–128 个非空白字符，不能含控制字符" }
        return value
    }
    fun long(value:Any):Long = when(value) {
        is BigInteger -> value.longValueExact()
        is Byte, is Short, is Int, is Long -> (value as Number).toLong()
        is Double -> { require(value.isFinite() && value % 1.0 == 0.0 && kotlin.math.abs(value)<=9007199254740991.0) { "整数精度无效；大整数请使用 BigInt" };value.toLong() }
        is Float -> { require(value.isFinite() && value % 1f==0f && kotlin.math.abs(value)<=16777215f);value.toLong() }
        is String -> value.toLong()
        else -> error("需要整数")
    }
    fun encode(kind:VariableKind,value:Any?):VariableValue {
        if(value==null)return kind.empty()
        if(kind==VariableKind.DICTIONARY) {
            val node=DictionaryValues.encode(value);DictionaryValues.validateRoot(node)
            return VariableValue(type=VariableType.DICTIONARY,dictionary=node)
        }
        require(kind!=VariableKind.OBJECT) { "对象实例不能编码为持久值" }
        fun scalar(v:Any?):String = when(kind.element) {
            VariableType.STRING -> { require(v is String) { "需要 String" };v }
            VariableType.INT64 -> long(requireNotNull(v)).toString()
            VariableType.BOOLEAN -> { require(v is Boolean) { "需要 Boolean" };v.toString() }
            VariableType.OBJECT,VariableType.DICTIONARY -> error("对象或字典不能转换为标量")
        }
        return if(kind.list) {
            val list=when(value) { is List<*> -> value;is Array<*> -> value.toList();else -> error("需要列表") }
            VariableValue(items=list.map(::scalar),type=kind.element)
        }else VariableValue(scalar=scalar(value),type=kind.element)
    }
    fun decode(value:VariableValue):Any? {
        if(!value.isSet || value.type==VariableType.OBJECT)return null
        if(value.type==VariableType.DICTIONARY)return DictionaryValues.decode(requireNotNull(value.dictionary))
        fun item(text:String):Any=when(value.type) {
            VariableType.STRING -> text
            VariableType.INT64 -> text.toLong()
            VariableType.BOOLEAN -> text.toBooleanStrict()
            VariableType.OBJECT,VariableType.DICTIONARY -> error("对象或字典不能转换为标量")
        }
        return value.items?.let { Collections.unmodifiableList(it.map(::item)) } ?: item(value.scalar)
    }
    fun validate(value:VariableValue) {
        if(value.type==VariableType.DICTIONARY) {
            require(value.items==null && value.scalar.isEmpty()) { "字典不能携带标量内容" }
            if(value.isSet) {val tree=requireNotNull(value.dictionary);require(tree.kind==DictionaryKind.DICTIONARY);DictionaryValues.validate(tree);DictionaryValues.validateRoot(tree)}
            else require(value.dictionary==null){"未赋值字典不能携带内容"}
        } else if(value.type==VariableType.OBJECT)require(value.items==null && value.scalar.isEmpty()) { "Object 仅保存声明" }
        else if(value.isSet) decode(value)
    }
    fun durable(value:VariableValue)=when(value.type) {
        VariableType.OBJECT -> value.copy(isSet=false,scalar="",items=null)
        VariableType.DICTIONARY -> value.copy(dictionary=value.dictionary?.let(DictionaryValues::durable))
        else -> value
    }
}

/** All typed operations are pure; the repository applies them atomically to one cell. */
object VariableOperations {
    val comparisons=listOf("GreaterThan","GreaterThanOrEQ","LessThan","LessThanOrEQ","EqualTo","Contains","DoesNotContain",
        "NotSet","HasBeenSet","IsEmpty","IsNotEmpty","IsExists","IsNotExists","NotEqualTo","SameInstance")
    val writes=listOf("Set","AppendToLast","AppendToFirst","DeleteValue","DeleteLast","DeleteFirst","Clear","Reverse","Shuffle","Plus1","Minus1","Invert","PlusDelta","MinusDelta","RemoveAtIndex")
    fun compare(value:VariableValue?,live:Any?,op:String,expected:Any?,legacy:Boolean=false):Boolean {
        if(value?.type==VariableType.DICTIONARY && !legacy)return DictionaryValues.compare(value.dictionary ?: DictionaryValues.empty(),op,expected,value.isSet)
        require(op in comparisons) { "未知比较操作：$op" }
        if(op=="IsExists")return value!=null
        if(op=="IsNotExists")return value==null
        if(value==null)return false
        val set=if(legacy)value.isSet && (value.items?.isNotEmpty()!=false)else value.isSet
        if(op=="HasBeenSet")return set
        if(op=="NotSet")return !set
        if(!set)return legacy && op=="IsEmpty"
        if(value.type==VariableType.OBJECT) {
            require(op in listOf("EqualTo","NotEqualTo","SameInstance")) { "对象仅支持实例身份、存在和赋值判断" }
            return if(op=="NotEqualTo")live!==expected else live===expected
        }
        val actual=live ?: VariableValues.decode(value)
        val empty=actual=="" || actual is List<*> && actual.isEmpty()
        if(op=="IsEmpty")return empty
        if(op=="IsNotEmpty")return !empty
        if(op in listOf("GreaterThan","GreaterThanOrEQ","LessThan","LessThanOrEQ")) {
            if(value.type!=VariableType.INT64 || value.items!=null)return false
            val n=runCatching { VariableValues.long(requireNotNull(expected)) }.getOrNull() ?: return false
            val lhs=value.scalar.toLong()
            return when(op){"GreaterThan"->lhs>n;"GreaterThanOrEQ"->lhs>=n;"LessThan"->lhs<n;else->lhs<=n}
        }
        if(legacy) {
            val rhs=expected?.toString().orEmpty()
            val left=value.items
            if(left==null && value.type!=VariableType.STRING && op in listOf("Contains","DoesNotContain"))return false
            return when(op) {
                "EqualTo" -> if(left!=null)left==rhs.lines().map(String::trim)else value.scalar==rhs
                "NotEqualTo" -> if(left!=null)left!=rhs.lines().map(String::trim)else value.scalar!=rhs
                "Contains" -> if(left!=null)rhs.lines().map(String::trim).all{it in left}else value.scalar.contains(rhs,true)
                "DoesNotContain" -> if(left!=null)rhs.lines().map(String::trim).none{it in left}else !value.scalar.contains(rhs,true)
                else -> false
            }
        }
        val rhs=if(value.items!=null && expected !is List<*>)listOf(expected)else expected
        return when(op) {
            "EqualTo","NotEqualTo" -> {
                val equal=runCatching { VariableValues.decode(VariableValues.encode(VariableKind.of(value),rhs))==actual }.getOrDefault(false)
                if(op=="EqualTo")equal else !equal
            }
            "Contains","DoesNotContain" -> {
                val contains=if(actual is List<*>) {
                    val wanted=VariableValues.decode(VariableValues.encode(VariableKind.of(value),rhs)) as List<*>
                    if(op=="Contains")wanted.all{it in actual}else wanted.none{it in actual}
                }else {
                    require(actual is String && expected is String) { "包含比较需要字符串或列表" }
                    if(op=="Contains")actual.contains(expected)else !actual.contains(expected)
                };contains
            }
            else -> false
        }
    }
    fun modify(before:VariableValue,op:String,operand:Any?):VariableValue {
        val kind=VariableKind.of(before)
        if(op=="Clear")return kind.empty()
        require(kind!=VariableKind.OBJECT) { "对象请直接写入、清空或删除" }
        if(op in listOf("Set","Override"))return VariableValues.encode(kind,operand)
        val value=VariableValues.decode(before)
        if(op in listOf("Plus1","Minus1","PlusDelta","MinusDelta")) {
            require(kind==VariableKind.INT && value is Long) { "增减需要已赋值的 Int" }
            val delta=if(op.endsWith("1"))1L else VariableValues.long(requireNotNull(operand))
            return VariableValues.encode(kind,if(op.startsWith("Plus"))Math.addExact(value,delta)else Math.subtractExact(value,delta))
        }
        if(op=="Invert") {
            require(kind==VariableKind.BOOLEAN || kind==VariableKind.BOOLEAN_LIST) { "取反需要 Boolean" }
            return VariableValues.encode(kind,if(kind.list)(value as? List<*>)?.map{!(it as Boolean)} ?: error("变量未赋值")else !(value as? Boolean ?: error("变量未赋值")))
        }
        if(kind.list) {
            val list=(value as? List<*>)?.toMutableList() ?: mutableListOf<Any?>()
            fun item()=(VariableValues.decode(VariableValues.encode(kind,listOf(operand))) as List<*>).single()
            when(op) {
                "AppendToLast" -> list.add(item());"AppendToFirst" -> list.add(0,item());"DeleteValue" -> list.remove(item())
                "DeleteLast" -> if(list.isNotEmpty())list.removeAt(list.lastIndex)
                "DeleteFirst" -> if(list.isNotEmpty())list.removeAt(0)
                "RemoveAtIndex" -> { val index=VariableValues.long(requireNotNull(operand));require(index in 0 until list.size.toLong()) { "列表下标越界" };list.removeAt(index.toInt()) }
                "Reverse" -> list.reverse();"Shuffle" -> list.shuffle();else -> error("不支持的列表操作：$op")
            }
            return VariableValues.encode(kind,list)
        }
        require(kind==VariableKind.STRING && operand is String) { "需要字符串" }
        val text=value as? String ?: ""
        return VariableValues.encode(kind,when(op){"AppendToLast"->text+operand;"AppendToFirst"->operand+text;"DeleteValue"->text.replace(operand,"");else->error("不支持的操作：$op")})
    }
}

/** Management/peer transport carries values and descriptions, never live references. */
@Serializable data class VariableRequest(val operation:String,val owner:String="",val name:String="",val nextName:String="",
    val value:VariableValue?=null,val expectedRevision:Long?=null,val createOnly:Boolean=false,val after:String="",val limit:Int=50,
    val deadlineNanos:Long=0,val hookOwner:String="",val comparison:String="",val operand:kotlinx.serialization.json.JsonElement=kotlinx.serialization.json.JsonNull,val requestId:String="",val key:String="",val entry:DictionaryValue?=null,val metadataOnly:Boolean=false)
@Serializable data class VariableStatus(val pendingWrites:Int=0,val liveObjects:Int=0,val pendingCleanup:Int=0,
    val saveError:String="",val cleanupErrors:Map<String,String> = emptyMap())
@Serializable data class VariableReply(val values:Map<String,VariableValue> = emptyMap(),val info:Map<String,VariableInfo> = emptyMap(),
    val next:String="",val result:Boolean=false,val error:String="",val status:VariableStatus=VariableStatus(),val names:List<String> = emptyList(),val generation:Long=0,val entry:DictionaryValue?=null,val count:Int=0,val revision:Long=0,val entries:Map<String,DictionaryValue> = emptyMap())
