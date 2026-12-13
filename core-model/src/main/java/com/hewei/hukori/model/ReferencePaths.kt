package com.hewei.hukori.model

/** Data navigation only: no reflection, method calls, or expression evaluation. */
object ReferencePaths {
    data class Value(val value: Any?)
    private val part = Regex("(?:^|\\.)([a-zA-Z_][a-zA-Z0-9_]*)|\\[([0-9]+)\\]")
    fun read(root: Any?, path: String): Value? {
        if(path.isEmpty()) return Value(root)
        var position = 0; var current = root
        for(match in part.findAll(path)) {
            if(match.range.first != position) return null
            current = if(match.groupValues[1].isNotEmpty()) {
                val map = current as? Map<*, *> ?: return null; val key = match.groupValues[1]
                if(!map.containsKey(key))return null
                map[key]
            } else {
                val index = match.groupValues[2].toIntOrNull() ?: return null
                val list = current as? List<*> ?: return null
                if(index !in list.indices)return null
                list[index]
            }
            position = match.range.last+1
        }
        return if(position == path.length)Value(current)else null
    }
    fun binding(bindings: Map<String, Any?>, path: String): Value? {
        if(bindings.containsKey(path))return Value(bindings[path])
        return read(bindings,path)
    }
}
