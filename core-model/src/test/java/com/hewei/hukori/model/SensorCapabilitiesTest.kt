package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SensorCapabilitiesTest {
    private fun node(sensor: SensorCapabilities.Sensor, mode: String, vararg fields: Pair<String, String>) =
        ScriptNode(provider="system.sensor.${sensor.key}.$mode", configuration=fields.associate { it.first to JsonPrimitive(it.second) })
    @Test fun catalogHasAllTwelveNativeAndComponentContracts() {
        assertEquals(8, SensorCapabilities.actions.size); assertEquals(4, SensorCapabilities.conditions.size)
        SensorCapabilities.definitions.forEach { definition ->
            assertTrue(SystemControls.providers.contains(definition.script!!.provider))
            assertEquals("传感器", definition.category)
            val body = definition.script!!.let { if(SensorCapabilities.sensor(it.provider)==SensorCapabilities.Sensor.APP) it.copy(configuration=mapOf("packageName" to JsonPrimitive("com.example.sensor"))) else it }
            val parsed=SystemControls.parse(body)
            assertEquals(body.provider, parsed.provider)
            val output=NodeContextRegistry.rawFields(NodeFragment(definition.kind,node=body),null).single()
            assertEquals(if(definition.kind==CapabilityKind.ACTION) "sensorResult" else "result",output.key)
            assertEquals(if(definition.kind==CapabilityKind.ACTION) "Map" else "Boolean",output.type)
            val custom=NodeContextRegistry.rawFields(NodeFragment(definition.kind,node=body.copy(outputKey="chosen")),null).single()
            assertEquals("chosen",custom.key)
        }
    }
    @Test fun packageUserAndEnumValidationDoesNotTurnInvalidIntoDefaults() {
        val app=SensorCapabilities.Sensor.APP
        for(pkg in listOf("", "foo bar", "a/b", "com.a;id", "\nfoo")) assertThrows(IllegalArgumentException::class.java) { SensorCapabilities.parse(node(app,"read","packageName" to pkg)) }
        assertThrows(IllegalArgumentException::class.java) { SensorCapabilities.parse(node(app,"control","packageName" to "com.a","operation" to "DISABLE")) }
        for(user in listOf("-1","21475","1.2","")) assertThrows(IllegalArgumentException::class.java) { SensorCapabilities.parse(node(app,"read","packageName" to "com.a","user" to "SPECIFIC","userId" to user)) }
        val plan=SensorCapabilities.parse(node(app,"read","packageName" to "com.a"))
        assertEquals(10,SensorCapabilities.selectedUser(plan,10))
        assertEquals(0,SensorCapabilities.selectedUser(SensorCapabilities.parse(node(app,"read","packageName" to "com.a","user" to "SPECIFIC")),10))
        assertThrows(IllegalArgumentException::class.java) { SensorCapabilities.parse(node(SensorCapabilities.Sensor.ALL,"read","user" to "CURRENT")) }
    }
    @Test fun inputReferencesResolvePackageAndExplicitUserWithoutCoercingBadValues() {
        val source=object:InputReferences.Source {
            override fun names(kind:InputReferences.Kind)=setOf("pkg","user")
            override fun get(kind:InputReferences.Kind,name:String)=InputReferences.Value(if(name=="pkg") "com.example.app" else 10)
        }
        val value=node(SensorCapabilities.Sensor.APP,"read","packageName" to "{pkg}","user" to "SPECIFIC","userId" to "{user}")
        SensorCapabilities.parse(value,true)
        val resolved=SystemControls.resolve(value,source)
        assertEquals("com.example.app",resolved.text("packageName"));assertEquals(10,SensorCapabilities.selectedUser(resolved,0))
    }
    @Test fun unknownStateAndMalformedValuesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { SensorCapabilities.parse(node(SensorCapabilities.Sensor.CAMERA,"match","state" to "UNKNOWN")) }
        assertThrows(IllegalArgumentException::class.java) { SensorCapabilities.parse(node(SensorCapabilities.Sensor.CAMERA,"read").copy(configuration=mapOf("userId" to JsonPrimitive(0)))) }
    }
}
