package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SystemBarMigrationTest {
    private val preserve=JsonPrimitive("PRESERVE")
    private val extend=JsonPrimitive("EXTEND")
    private fun spec(node:ScriptNode)=SystemBars.spec(SystemControls.parse(node))
    private fun rule(node:ScriptNode)=RuleDefinition(hook=null,actions=listOf(node))
    @Test fun legacyMissingAndExplicitDefaultsMigrateOnce() {
        for(values in listOf(emptyMap(),mapOf("cutout" to preserve),mapOf("cutout" to extend))) {
            val original=ScriptNode(provider=SystemBars.STATUS_HIDE,configuration=values)
            val current=InputReferences.normalize(original)
            assertEquals(extend,current.configuration["cutout"])
            assertEquals(JsonPrimitive(2),current.configuration[SystemBars.LAYOUT_VERSION])
            assertEquals(current,InputReferences.normalize(current))
            assertEquals(SystemBarCutout.EXTEND,spec(original).cutout)
            assertEquals(values,original.configuration)
            val explicit=current.copy(configuration=current.configuration+("cutout" to preserve))
            val restored=Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(ScriptNode.serializer(),explicit))
            assertEquals(SystemBarCutout.PRESERVE,spec(InputReferences.normalize(restored)).cutout)
        }
    }
    @Test fun boundValuesMigrateAndNewExplicitPreserveWins() {
        val old=ScriptNode(provider=SystemBars.STATUS_HIDE,boundParameters=mapOf("cutout" to preserve))
        assertEquals(SystemBarCutout.EXTEND,spec(old).cutout)
        val current=old.copy(configuration=SystemBars.currentConfiguration)
        assertEquals(SystemBarCutout.PRESERVE,spec(current).cutout)
        assertEquals(preserve,current.boundParameters["cutout"])
    }
    @Test fun builtinInstancesDoNotInheritTemplateVersionBeforeMigration() {
        val definition=SystemBars.definitions.single{it.script?.provider==SystemBars.STATUS_HIDE}
        val original=ScriptNode(component=CapabilityRef(definition.id,definition.version,arguments=mapOf("cutout" to preserve)))
        val old=CapabilityRules.resolve(rule(original)){definition}.actions.single()
        assertEquals(SystemBarCutout.EXTEND,spec(old).cutout)
        val current=original.copy(configuration=SystemBars.currentConfiguration)
        val explicit=CapabilityRules.resolve(rule(current)){definition}.actions.single()
        assertEquals(SystemBarCutout.PRESERVE,spec(explicit).cutout)
        assertFalse(explicit.component!!.arguments.containsKey(SystemBars.LAYOUT_VERSION))
    }
    @Test fun customComponentsWithConstantConfigDoNotGainPublicArguments() {
        val d=CapabilityDefinition(id="test.custom.status",name="constant status",kind=CapabilityKind.ACTION,
            script=ScriptNode(provider=SystemBars.STATUS_HIDE,configuration=mapOf("cutout" to preserve)))
        val instance=ScriptNode(component=CapabilityRef(d.id,d.version))
        val migrated=CapabilityRules.resolve(rule(instance)){d}.actions.single()
        assertEquals(SystemBarCutout.EXTEND,spec(migrated).cutout)
        assertTrue(migrated.component!!.arguments.isEmpty())
        assertTrue(migrated.boundParameters.isEmpty())
        val explicit=CapabilityRules.resolve(rule(instance.copy(configuration=SystemBars.currentConfiguration))){d}.actions.single()
        assertEquals(SystemBarCutout.PRESERVE,spec(explicit).cutout)
    }
    @Test fun versionedCustomTemplateKeepsItsExplicitPreserveChoice() {
        val definition=CapabilityDefinition(id="custom.current.status",name="current preserve",kind=CapabilityKind.ACTION,
            script=ScriptNode(provider=SystemBars.STATUS_HIDE,configuration=SystemBars.currentConfiguration+("cutout" to preserve)))
        val instance=ScriptNode(component=CapabilityRef(definition.id,definition.version))
        val resolved=CapabilityRules.resolve(rule(instance)){definition}.actions.single()
        assertEquals(SystemBarCutout.PRESERVE,spec(resolved).cutout)
        assertTrue(resolved.component!!.arguments.isEmpty())
    }
    @Test fun metadataIsStrictAndNeverAcceptedAsAnArgument() {
        for(value in listOf(JsonNull,JsonPrimitive("2"),JsonPrimitive(0),JsonPrimitive(3),JsonPrimitive(true))) {
            assertThrows(IllegalArgumentException::class.java){spec(ScriptNode(provider=SystemBars.STATUS_HIDE,
                configuration=mapOf(SystemBars.LAYOUT_VERSION to value)))}
        }
        assertThrows(IllegalArgumentException::class.java){spec(ScriptNode(provider=SystemBars.STATUS_HIDE,
            boundParameters=SystemBars.currentConfiguration))}
        assertThrows(IllegalArgumentException::class.java){spec(ScriptNode(provider=SystemBars.NAVIGATION_HIDE,
            configuration=SystemBars.currentConfiguration))}
    }
    @Test fun unrelatedNodesAndMalformedCutoutValuesKeepTheirValidation() {
        val other=ScriptNode(provider=SystemBars.NAVIGATION_HIDE)
        assertEquals(other,InputReferences.normalize(other))
        for(value in listOf(JsonNull,JsonPrimitive(false),JsonPrimitive("invalid"))) {
            assertThrows(IllegalArgumentException::class.java){spec(ScriptNode(provider=SystemBars.STATUS_HIDE,
                configuration=mapOf("cutout" to value)))}
        }
    }
}
