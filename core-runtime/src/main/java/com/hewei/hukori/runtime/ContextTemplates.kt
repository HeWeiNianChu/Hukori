package com.hewei.hukori.runtime

/** Context stage from the documented ShortX contract; names are literal, not regex patterns. */
object ContextTemplates {
    private val reserved = setOf("context","shortx","hukori","hook","console","activity","ui","data","input","hw","battery")
    private val referencePath = Regex("\\{([a-zA-Z_][a-zA-Z0-9_]*(?:\\.[a-zA-Z_][a-zA-Z0-9_]*|\\[[0-9]+\\])+)\\}")
    fun inflate(source: String, bindings: Map<String,Any?>, quoted: Boolean): String {
        var result=source
        bindings.forEach { (key,value) ->
            if(key in reserved || key.startsWith("globalVarOf$") || key.startsWith("localVarOf$") || key.startsWith("argOf$")) return@forEach
            val token="{$key}"
            if(!result.contains(token)) return@forEach
            // JS/MVEL first turn values into quoted strings; index semantics then belong to the language.
            if(quoted) result=result.replace(token,if(value==null) "" else kotlinx.serialization.json.JsonPrimitive(value.toString()).toString())
            else {
                if(value is List<*>) value.forEachIndexed { index,entry ->
                    result=result.replace("$token[$index]",render(entry)).replace("$token.get($index)",render(entry))
                }
                result=result.replace(token,render(value))
            }
        }
        result=referencePath.replace(result) { match ->
            val path=match.groupValues[1]
            if(path.substringBefore('.').substringBefore('[') in reserved)match.value else {
                val found=com.hewei.hukori.model.ReferencePaths.binding(bindings,path)
                if(found==null)match.value else if(quoted)kotlinx.serialization.json.JsonPrimitive(render(found.value)).toString()else render(found.value)
            }
        }
        return result
    }
    private fun render(value:Any?):String = when(value) {
        null -> ""
        is List<*> -> value.joinToString(", ")
        else -> value.toString()
    }
}
