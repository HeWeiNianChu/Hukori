package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SystemControlsTest {
    private fun node(id:String,vararg values:Pair<String,String>)=ScriptNode(provider=id,configuration=values.associate { it.first to JsonPrimitive(it.second) })
    private fun inputs(id:String):Map<String,JsonElement> = when(id) {
        ShareContent.ID -> mapOf("text" to JsonPrimitive("fixture"))
        CommandControls.ENABLED, CommandControls.STOP_RULE -> mapOf("ruleId" to JsonPrimitive("fixture-rule"))
        QuickSettingsTiles.CLICK, QuickSettingsTiles.STATE -> mapOf("tileSpec" to JsonPrimitive("fixture-tile"))
        AppInfoAction.PROVIDER -> AppInfoAction.configuration(AppInfoSpec(query = "com.hewei.hukori.fixture"))
        DeviceInteractions.OPEN -> mapOf("uri" to JsonPrimitive("https://example.com"))
        DeviceInteractions.SPEAK -> mapOf("text" to JsonPrimitive("fixture"))
        in SystemStateCapabilities.applications, StateConditions.APP -> mapOf("packageName" to JsonPrimitive("com.hewei.hukori.fixture"))
        SystemStateCapabilities.CONNECT -> mapOf("networkId" to JsonPrimitive("1"), "ssid" to JsonPrimitive("fixture"))
        in ApplicationCapabilities.providers -> mapOf("packageName" to JsonPrimitive("com.hewei.hukori.fixture"))
        NotificationHiding.RESTORE -> mapOf("hideId" to JsonPrimitive("fixture"))
        SystemControls.SEND_SMS -> mapOf("address" to JsonPrimitive("+15550000000"),"body" to JsonPrimitive("fixture only"))
        SystemControls.REMOVE -> mapOf("packageName" to JsonPrimitive("com.hewei.hukori.fixture"))
        SystemControls.REPLY -> mapOf("buttonLabel" to JsonPrimitive("回复"),"replyText" to JsonPrimitive("fixture"))
        SystemControls.BUTTON -> mapOf("buttonLabel" to JsonPrimitive("fixture"))
        in SensorCapabilities.providers -> if(SensorCapabilities.sensor(id)==SensorCapabilities.Sensor.APP) mapOf("packageName" to JsonPrimitive("com.hewei.hukori.fixture")) else emptyMap()
        in DeviceAppControls.batchActions -> mapOf("packages" to JsonPrimitive("com.hewei.hukori.fixture"))
        in DeviceAppControls.packageConditions -> mapOf("packageName" to JsonPrimitive("com.hewei.hukori.fixture"))
        in ApplicationActions.targeted -> mapOf("packages" to JsonPrimitive("com.hewei.hukori.fixture"))
        ApplicationActions.FINISH_ACTIVITY -> mapOf("packageName" to JsonPrimitive("com.hewei.hukori.fixture"), "activityClass" to JsonPrimitive(".MainActivity"))
        in ApplicationServices.packageActions, ApplicationServices.WINDOW_FOCUS -> mapOf("packages" to JsonPrimitive("com.hewei.hukori.fixture"))
        ApplicationServices.KILL -> mapOf("processes" to JsonPrimitive("com.hewei.hukori.fixture:worker"))
        ApplicationServices.START_SERVICE, ApplicationServices.START_ACTIVITY -> mapOf("component" to JsonPrimitive("com.hewei.hukori.fixture/.Target"))
        ApplicationServices.STOP_SERVICE, ApplicationServices.SERVICE_RUNNING, ApplicationServices.ACTIVITY_VISIBLE -> mapOf("components" to JsonPrimitive("com.hewei.hukori.fixture/.Target"))
        else->emptyMap()
    }
    @Test fun allSystemControlContractsResolveSerializeAndKeepTheirRolesAndOutputTypes() {
        assertEquals(33 + SensorCapabilities.actions.size + DeviceInteractions.actions.size + ApplicationActions.providers.size + SystemStateCapabilities.actions.size + ApplicationCapabilities.actions.size + ApplicationServices.actions.size +
            TextCapabilities.actions.size + CommandControls.providers.size + ScreenTimeControls.actions.size + QuickSettingsTiles.actions.size + DeviceAppControls.actions.size + GlobalClipboardCapabilities.actions.size + 1,
            SystemControls.actions.size)
        assertEquals(21 + SensorCapabilities.conditions.size + DeviceInteractions.conditions.size + StateConditions.providers.size + SystemStateCapabilities.conditions.size + ApplicationCapabilities.conditions.size + ApplicationServices.conditions.size +
            TextCapabilities.conditions.size + ScreenTimeControls.conditions.size + QuickSettingsTiles.conditions.size + DeviceAppControls.conditions.size + GlobalClipboardCapabilities.conditions.size, SystemControls.conditions.size)
        assertEquals(54 + SensorCapabilities.providers.size + DeviceInteractions.providers.size + StateConditions.providers.size + ApplicationActions.providers.size + SystemStateCapabilities.providers.size + ApplicationCapabilities.providers.size + ApplicationServices.providers.size +
            TextCapabilities.providers.size + CommandControls.providers.size + ScreenTimeControls.providers.size + QuickSettingsTiles.providers.size + DeviceAppControls.providers.size + GlobalClipboardCapabilities.providers.size + 1,
            SystemControls.definitions.size)
        val all=BuiltinCapabilities.definitions
        assertEquals("builtin IDs must be unique",all.size,all.map { it.id }.toSet().size)
        assertTrue(SystemControls.providers.intersect(DeviceCapabilities.providers).isEmpty())
        SystemControls.definitions.forEach { definition ->
            CapabilityRules.validate(definition)
            val id=definition.script!!.provider
            val n=ScriptNode(component=CapabilityRef(definition.id,definition.version,inputs(id)))
            val rule=RuleDefinition(hook=null,conditions=if(id in SystemControls.conditions)listOf(n)else emptyList(),actions=if(id in SystemControls.actions)listOf(n)else emptyList())
            val resolved=CapabilityRules.resolve(rule) { definition };Wire.validateRule(resolved)
            val body=(resolved.conditions+resolved.actions).single()
            SystemControls.parse(body,deferred=true)
            assertEquals(body,Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(body)))
            val expectedVersion = when (id) {
                in GlobalClipboardCapabilities.providers, DeviceInteractions.WRITE -> GlobalClipboardCapabilities.MIN_RUNTIME_VERSION
                in DeviceAppControls.providers -> DeviceAppControls.MIN_RUNTIME_VERSION
                AppInfoAction.PROVIDER -> AppInfoAction.MIN_RUNTIME_VERSION
                in ContentCommandCapabilities.providers -> ContentCommandCapabilities.MIN_RUNTIME_VERSION
                in ApplicationCapabilities.providers -> ApplicationCapabilities.MIN_RUNTIME_VERSION
                in SystemStateCapabilities.providers -> SystemStateCapabilities.MIN_RUNTIME_VERSION
                in ApplicationServices.providers -> ApplicationServices.MIN_RUNTIME_VERSION
                in ApplicationActions.providers -> ApplicationActions.MIN_RUNTIME_VERSION
                in StateConditions.providers -> StateConditions.MIN_RUNTIME_VERSION
                in DeviceInteractions.providers -> DeviceInteractions.MIN_RUNTIME_VERSION
                in NotificationPanels.providers, in NotificationHiding.providers -> NotificationPanels.MIN_RUNTIME_VERSION
                in SensorCapabilities.providers -> SensorCapabilities.MIN_RUNTIME_VERSION
                in SystemBars.providers -> SystemBars.MIN_RUNTIME_VERSION
                SystemControls.UPDATE, SystemControls.FINISH, SystemControls.REPLY, SystemControls.BUTTON -> 31
                else -> 30
            }
            assertEquals(id, expectedVersion, TriggerRuntimeRequirements.minimum(listOf(rule)) { definition })
            assertThrows(id,IllegalArgumentException::class.java) { Wire.validateRule(resolved.copy(conditions=resolved.actions,actions=resolved.conditions)) }
            val outputs=NodeContextRegistry.fields(NodeFragment(definition.kind,node=body.copy(component=null)))
            val expectedType = when (id) {
                in SystemControls.conditions -> "Boolean"
                TextCapabilities.PROCESS, TextCapabilities.REGEX_REPLACE -> "String"
                ScreenTimeControls.READ -> "Long"
                else -> "Map"
            }
            assertEquals(id,expectedType,outputs.single().type)
            assertEquals(definition.name,NodeFragment(definition.kind,node=body.copy(component=null)).title)
        }
    }
    @Test fun emptySmsAndUnfilteredRemovalRequireExplicitConfiguration() {
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.SEND_SMS)) }
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.REMOVE)) }
        assertEquals("ALL",SystemControls.parse(node(SystemControls.REMOVE,"selection" to "ALL","allowUnfiltered" to "ALLOW")).text("selection"))
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.BUTTON)) }
    }
    @Test fun boundedNumbersAndUnusedConditionalFieldsAreHandled() {
        for(value in listOf("-1","101","NaN","Infinity"))assertThrows(value,IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.BRIGHTNESS,"value" to value)) }
        for(value in listOf("0","1001","10.5","100.0"))assertThrows(value,IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.SMS,"limit" to value)) }
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.TIMEOUT,"seconds" to "2147484")) }
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.SMS,"after" to "20","before" to "10")) }
        SystemControls.parse(node(SystemControls.AWAKE,"operation" to "DISABLE","duration" to "TIMED","seconds" to "unfinished"))
        assertEquals(50.0,SystemControls.parse(node(SystemControls.BRIGHTNESS)).number("value"),0.0)
    }
    @Test fun multiLineAndRegexMatchersArePreparedAndFieldCombinationStaysAnd() {
        val plan=SystemControls.parse(node(SystemControls.HAS_NOTIFICATION,"title" to "hello\nworld","titleCombination" to "ALL","text" to "^ok$","textMode" to "REGEX_FULL"))
        assertTrue(plan.matches("title","hello world"));assertFalse(plan.matches("title","hello"))
        assertTrue(plan.matches("text","ok"));assertFalse(plan.matches("text","not ok"))
        assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node(SystemControls.HAS_SMS,"body" to "[","bodyMode" to "REGEX_FULL")) }
    }
    @Test fun dynamicNumbersAndTypedSmsResultsResolveOnlyAtExecution() {
        val data=mapOf<String,Any>("level" to 75,"sms" to mapOf("items" to listOf(mapOf("body" to "code 123")),"complete" to true))
        val source=object:InputReferences.Source {
            override fun names(kind:InputReferences.Kind)=if(kind==InputReferences.Kind.CONTEXT)data.keys else emptySet()
            override fun get(kind:InputReferences.Kind,name:String)=if(kind==InputReferences.Kind.CONTEXT && name in data)InputReferences.Value(data[name]) else null
        }
        val brightness=node(SystemControls.BRIGHTNESS,"value" to "{level}")
        SystemControls.parse(brightness,deferred=true)
        assertEquals(75.0,SystemControls.resolve(brightness,source).number("value"),0.0)
        assertSame(data["sms"],SystemControls.resolve(node(SystemControls.SMS_TEXT,"content" to "{sms}"),source).content)
        assertThrows(IllegalArgumentException::class.java) { SystemControls.resolve(node(SystemControls.BRIGHTNESS,"value" to "{missing}"),source) }
    }
}
