package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DeviceCapabilitiesTest {
    private fun node(provider: String, vararg args: Pair<String,JsonElement>) = ScriptNode(provider=provider,configuration=mapOf(*args))
    @Test fun nativeDefinitionsResolveWithTypedDefaultsAndRoundTrip() {
        assertEquals(4,DeviceCapabilities.definitions.size)
        DeviceCapabilities.definitions.forEach { d ->
            CapabilityRules.validate(d)
            val source = ScriptNode(component=CapabilityRef(d.id,d.version))
            val rule = RuleDefinition(hook=null,conditions=if(d.kind==CapabilityKind.CONDITION) listOf(source) else emptyList(),actions=if(d.kind==CapabilityKind.ACTION) listOf(source) else emptyList())
            val resolved=CapabilityRules.resolve(rule) { d }; Wire.validateRule(resolved)
            val body=(resolved.conditions+resolved.actions).single()
            DeviceCapabilities.parse(body)
            assertEquals(body,Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(body)))
            val parsed=CommandTransfer.parse(CommandTransfer.export(listOf(rule)))
            assertTrue(parsed.issues.isEmpty())
        }
        assertEquals(DevicePlan.Touch(TouchIdleSpec()),DeviceCapabilities.parse(node(DeviceCapabilities.TOUCH_READ)))
    }
    @Test fun validatesThresholdTypesSelectionsIdsAndPlacement() {
        for(value in listOf(JsonPrimitive(-1),JsonPrimitive(1.5),JsonPrimitive("5"),JsonNull)) {
            assertThrows(IllegalArgumentException::class.java) { DeviceCapabilities.parse(node(DeviceCapabilities.TOUCH_MATCH,"threshold" to value)) }
        }
        assertThrows(IllegalArgumentException::class.java) { DeviceCapabilities.parse(node(DeviceCapabilities.TOUCH_READ,"scope" to JsonPrimitive("SELECTED"))) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCapabilities.parse(node(DeviceCapabilities.SCREEN_CONTROL,"operation" to JsonPrimitive("TOGGLE"))) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCapabilities.parse(node(DeviceCapabilities.SCREEN_MATCH,"matchMode" to JsonPrimitive("INVALID"))) }
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(RuleDefinition(hook=null,conditions=listOf(node(DeviceCapabilities.SCREEN_CONTROL)))) }
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(RuleDefinition(hook=null,actions=listOf(node(DeviceCapabilities.TOUCH_MATCH)))) }
        Language.entries.forEach { language ->
            assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(RuleDefinition(hook=null,actions=listOf(node(Providers.script(language))))) }
        }
        assertEquals(DevicePlan.ScreenControl(DisplaySelection(),ScreenOperation.DISABLE),DeviceCapabilities.parse(node(DeviceCapabilities.SCREEN_CONTROL,"operation" to JsonPrimitive("DISABLE"))))
        assertEquals(DevicePlan.ScreenMatch(DisplaySelection(),ScreenRunState.ON,ScreenMatchMode.ALL),DeviceCapabilities.parse(node(DeviceCapabilities.SCREEN_MATCH)))
    }
    @Test fun screenCatalogHasOneActionAndOneConditionWithoutUserManagedResources() {
        val screen = DeviceCapabilities.definitions.filter { it.category == "屏幕" }
        assertEquals(listOf(CapabilityKind.ACTION,CapabilityKind.CONDITION),screen.map { it.kind })
        assertTrue(screen.flatMap { it.parameters }.none { it.key in setOf("instanceId","keepAwake") })
        LegacyScreenCapabilities.definitions.forEach { old ->
            assertNotNull(BuiltinCapabilities.find(old.id))
            assertTrue(BuiltinCapabilities.definitions.none { it.id == old.id })
            CapabilityRules.validate(old)
            assertEquals(DevicePlan.RetiredScreen,DeviceCapabilities.parse(requireNotNull(old.script)))
        }
    }
    @Test fun physicalScopesAndClipboardPreserveParameters() {
        val displays=listOf(DeviceDisplay("physical:1","main",0,1,true,true),DeviceDisplay("physical:2","secondary",2,2,false,true),DeviceDisplay("physical:3","external",3,3,false,false))
        assertEquals(listOf("physical:1"),DisplaySelection().select(displays).map { it.id })
        assertEquals(3,DisplaySelection(DisplayScope.ALL).select(displays).size)
        assertEquals(2,DisplaySelection(DisplayScope.INTERNAL).select(displays).size)
        assertEquals(listOf("physical:3"),DisplaySelection(DisplayScope.EXTERNAL).select(displays).map { it.id })
        val original=node(DeviceCapabilities.TOUCH_READ,"scope" to JsonPrimitive("SELECTED"),"displayIds" to JsonPrimitive("physical:3, physical:1,physical:3"))
        val plan=DeviceCapabilities.parse(original) as DevicePlan.Touch
        assertEquals(setOf("physical:1","physical:3"),plan.spec.displays.ids)
        val clipboard=NodeClipboard(); val copy=clipboard.copy(NodeFragment(CapabilityKind.ACTION,node=original)).fragment.newInstance()
        assertEquals(original.configuration,copy.node!!.configuration); assertNotEquals(original.id,copy.node.id)
        assertEquals("获取触摸空闲时长",copy.title)
    }
}
