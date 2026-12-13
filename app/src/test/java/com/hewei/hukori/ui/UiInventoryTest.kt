package com.hewei.hukori.ui

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Enumerates the actual registry, including native and component entry paths. */
class UiInventoryTest {
    @Test fun maintainedInventoryMatchesEveryNativeAndComponentPresentation() {
        val file=File("../docs/product/ui-interactions-20261113.json")
        val rows=Wire.json.parseToJsonElement(file.readText()).jsonObject.getValue("capabilities").jsonArray.map{it.jsonObject}
        assertEquals(BuiltinCapabilities.definitions.map{it.id}.toSet(),rows.map{it.getValue("id").jsonPrimitive.content}.toSet())
        for(d in BuiltinCapabilities.definitions) {
            val native=if(d.kind==CapabilityKind.TRIGGER)NodeFragment(d.kind,trigger=TriggerInstance(spec=d.trigger!!))else NodeFragment(d.kind,node=d.script!!)
            val component=if(d.kind==CapabilityKind.TRIGGER)NodeFragment(d.kind,trigger=TriggerInstance(component=CapabilityRef(d.id,d.version)))else NodeFragment(d.kind,node=ScriptNode(component=CapabilityRef(d.id,d.version)))
            val record=rows.single{it.getValue("id").jsonPrimitive.content==d.id}
            assertEquals(d.id,nodePresentation(native,null).name,record.getValue("presentation").jsonPrimitive.content)
            assertEquals(d.id,nodePresentation(component,d).name,record.getValue("componentPresentation").jsonPrimitive.content)
        }
    }
    @Test fun exportCurrentUiRegistry() {
        val definitions = BuiltinCapabilities.definitions
        assertEquals(definitions.size, definitions.map { it.id }.distinct().size)
        val rows = definitions.map { definition ->
            val fragment = if (definition.kind == CapabilityKind.TRIGGER)
                NodeFragment(definition.kind, trigger = TriggerInstance(spec = requireNotNull(definition.trigger)))
            else NodeFragment(definition.kind, node = requireNotNull(definition.script))
            val component = if (definition.kind == CapabilityKind.TRIGGER)
                NodeFragment(definition.kind, trigger = TriggerInstance(component = CapabilityRef(definition.id, definition.version)))
            else NodeFragment(definition.kind, node = ScriptNode(component = CapabilityRef(definition.id, definition.version)))
            buildJsonObject {
                put("id", definition.id); put("name", definition.name); put("kind", definition.kind.name)
                put("provider", definition.trigger?.provider ?: definition.script?.provider.orEmpty())
                put("presentation", nodePresentation(fragment, null).name)
                put("componentPresentation", nodePresentation(component, definition).name)
            }
        }
        val directory = File("build/reports/ui-inventory").apply { mkdirs() }
        File(directory, "registry.json").writeText(Json { prettyPrint = true }.encodeToString(JsonArray(rows)))
    }
}
