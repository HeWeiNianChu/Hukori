package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

object EventContextBindings {
    fun from(event: TriggerEvent): Map<String, Any?> = buildMap {
        put("eventId", event.id); put("eventProvider", event.provider); put("userId", event.userId)
        put("eventTime", event.timestamp); put("eventTruncated", event.truncated)
        put("triggerIds",event.triggerIds); put("triggerTags",event.triggerTags)
        NodeContextRegistry.eventFields(event.provider).filter { it !in NodeContextRegistry.common }.forEach { field ->
            val value = if(field.key == "pkgName") event.values["packageName"] else event.values[field.key]
            put(field.key, value?.let(CapabilityRules::plain))
        }
    }
    /** Project only the producers which matched this occurrence; routing consumes the raw event. */
    fun forExecution(rule: RuleDefinition, event: TriggerEvent?, values: Map<String, Any?>): Map<String, Any?> {
        if(event == null) return values
        val producers=rule.triggerInstances().filter { it.enabled && it.id in event.triggerIds && it.spec.provider == event.provider }
        if(producers.none { it.contextKeyOverrides.isNotEmpty() }) return values
        val fields=producers.associateWith { NodeContextRegistry.rawFields(NodeFragment(CapabilityKind.TRIGGER, trigger=it)) }
        val consumed=fields.values.flatten().map { it.key }.toSet()
        val result=LinkedHashMap(values.filterKeys { it !in consumed })
        val origins=HashMap<String, String>()
        val producerValues = values["__hukori_context_producers"] as? Map<*, *>
        producers.forEach { producer ->
            val own = producerValues?.get(producer.id) as? Map<*, *>
            val expressionKeys = producer.spec.hook?.expressions.orEmpty().map { it.contextKey }.toSet()
            fields.getValue(producer).forEach { field ->
                val source = if(own != null && field.key in expressionKeys) own else values
                if(source.containsKey(field.key)) {
                    val key=ContextOutputNames.effective(field.key, producer.contextKeyOverrides)
                    val old=origins.putIfAbsent(key, field.key)
                    require(old == null || old == field.key) { "同次触发的上下文变量冲突：$key" }
                    result[key]=source[field.key]
                }
            }
        }
        return result
    }

}
