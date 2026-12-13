package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** The two picker pages retain independent choices; matching uses their union. */
data class ApplicationTargetSelection(val packages: Set<String>, val setIds: Set<String>) {
    companion object {
        const val SET_IDS = "applicationSetIds"
        fun from(spec: TriggerSpec) = ApplicationTargetSelection(
            ApplicationTriggers.strings(spec, "apps"), ApplicationTriggers.strings(spec, SET_IDS))
        fun validate(spec: TriggerSpec, template: Boolean = false) {
            val value = spec.configuration[SET_IDS] ?: return
            if (template && value is JsonPrimitive && value.isString && value.content.startsWith("{{") && value.content.endsWith("}}")) return
            require(value is JsonArray && value.size <= ApplicationSetCapabilities.MAX_ACTION_SET_IDS && value.all {
                it is JsonPrimitive && it.isString && ApplicationReference.set(it.content) != null
            } && value.distinct().size == value.size) { "应用集选择无效或重复" }
        }
        fun summary(spec: TriggerSpec): String {
            val selection = from(spec)
            if (selection.packages.isEmpty() && selection.setIds.isEmpty()) return "任意应用"
            return buildList {
                if (selection.packages.isNotEmpty()) add("${selection.packages.size} 个应用")
                if (selection.setIds.isNotEmpty()) add("${selection.setIds.size} 个应用集")
            }.joinToString(" / ")
        }
    }
}
