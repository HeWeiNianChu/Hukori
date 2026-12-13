package com.hewei.hukori.runtime

import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.Undefined
import org.mozilla.javascript.Wrapper

/** Convert only the script boundary. SQL integers and BLOBs stay typed across the worker pipe. */
internal object SqlInputs {
    fun normalize(value:Any?):Any? = normalize(value,0)
    private fun normalize(value:Any?,depth:Int):Any? {
        require(depth<=32){"SQL 参数嵌套过深或存在循环引用"}
        fun nested(item:Any?)=normalize(item,depth+1)
        return when(value) {
        null, Undefined.instance -> null
        is Wrapper -> nested(value.unwrap())
        is NativeArray -> { require(value.length <= 1_000_000) { "SQL 数组过大，请分批处理" }; (0 until value.length.toInt()).map { nested(value.get(it,value)) } }
        is NativeObject -> value.ids.associate { key -> key.toString() to nested(value.get(key.toString(),value)) }
        is Map<*,*> -> value.entries.associate { (key,v) -> require(key is String) { "SQL 配置键必须是文本" }; key to nested(v) }
        is ByteArray -> value
        is Array<*> -> value.map(::nested)
        is Iterable<*> -> value.map(::nested)
        is CharSequence -> value.toString()
        is Double -> { require(value.isFinite()) { "SQL 数字必须有限" };if(value==kotlin.math.floor(value)) { require(kotlin.math.abs(value)<=9_007_199_254_740_991.0) { "大整数请使用 getSql().int64(十进制文本)" };value.toLong() }else value }
        is Float -> nested(value.toDouble())
        is Int,is Short,is Byte -> (value as Number).toLong()
        is java.math.BigInteger -> value.longValueExact()
        is Number,is Boolean -> value
        else -> error("不支持的 SQL 参数类型：${value.javaClass.name}")
    }
    }
}
