package com.hewei.hukori.runtime

import com.hewei.hukori.model.DictionaryValue
import com.hewei.hukori.model.DictionaryValues
import com.hewei.hukori.model.DictionaryView
import kotlinx.serialization.json.*
import java.util.IdentityHashMap

/** Shell receives JSON data. Live objects must never silently turn into toString() output. */
internal object ShellInputParameters {
    fun encode(parameters: Map<String, Any?>): String {
        val visiting = IdentityHashMap<Any, Boolean>()
        var nodes = 0
        fun json(input: Any?, depth: Int): JsonElement {
            require(depth <= 32 && ++nodes <= 100_000) { "Shell 参数超过大小或深度限制" }
            val value = DictionaryInputs.unwrap(input)
            return when (value) {
                null -> JsonNull
                is JsonElement -> value
                is DictionaryView -> DictionaryValues.json(value.dictionaryNode)
                is DictionaryValue -> DictionaryValues.json(value)
                is String -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                is Number -> {
                    require(value.toDouble().isFinite()) { "Shell 参数需要有限数值" }
                    JsonPrimitive(value)
                }
                is Map<*, *>, is Iterable<*>, is Array<*> -> {
                    check(visiting.put(value, true) == null) { "Shell 参数不能包含循环引用" }
                    try {
                        when (value) {
                            is Map<*, *> -> JsonObject(value.entries.associate { (key, child) ->
                                require(key is String) { "Shell 参数对象的键必须是文本" }
                                key to json(child, depth + 1)
                            })
                            is Iterable<*> -> JsonArray(value.map { json(it, depth + 1) })
                            is Array<*> -> JsonArray(value.map { json(it, depth + 1) })
                            else -> error("不可达")
                        }
                    } finally { visiting.remove(value) }
                }
                else -> error("Shell 参数不能传递活对象：${value.javaClass.name}")
            }
        }
        return json(parameters, 0).toString().also {
            require(it.toByteArray().size <= 160 * 1024) { "Shell 参数超过 160 KiB" }
        }
    }
}
