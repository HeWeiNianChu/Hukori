package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ShortcutCapabilitiesTest {
    private fun target(vararg extras: Pair<String, ShortcutExtra>) = ShortcutTarget(
        packageName="owned.example", userId=10, id="shortcut/一", label="测试",
        intents=listOf(ShortcutIntent(action="android.intent.action.VIEW", data="https://example.invalid/a", mimeType="text/plain",
            componentPackage="owned.example", componentClass="owned.example.Main", flags=0x10000000,
            categories=listOf("category.one", "category.two"), identifier="stable", sourceBounds=listOf(1,2,3,4),
            extras=mapOf(*extras), contentUserHint=10), ShortcutIntent(action="owned.example.DETAIL")))
    @Test fun portableWireKeepsFullStackTypesLongPrecisionAndNulls() {
        val value=target("long" to ShortcutExtra("LONG", Long.MAX_VALUE.toString()),
            "null" to ShortcutExtra("NULL"), "strings" to ShortcutExtra("STRING_ARRAY", items=listOf("",null,"一")),
            "nested" to ShortcutExtra("PERSISTABLE_BUNDLE", entries=mapOf("items" to ShortcutExtra("LONG_ARRAY",items=listOf("9007199254740993","-1")))))
        ShortcutCapabilities.validate(value)
        assertEquals(value, ShortcutCapabilities.parse(ShortcutCapabilities.configuration(value)))
        assertEquals(value, ShortcutCapabilities.parse(mapOf("shortcut" to Wire.json.encodeToJsonElement(value))))
        assertEquals(2, value.intents.size)
        val node=ScriptNode(provider=ShortcutCapabilities.PINNED,configuration=ShortcutCapabilities.configuration(value))
        Wire.validateRule(RuleDefinition(hook=null,actions=listOf(node)))
        assertThrows(IllegalArgumentException::class.java) { ShortcutCapabilities.validate(node.copy(provider=ShortcutCapabilities.APP)) }
    }
    @Test fun everySupportedScalarAndArrayHasUnambiguousPayload() {
        val scalars=mapOf("STRING" to "text", "BOOLEAN" to "true", "BYTE" to "-128", "SHORT" to "32767", "CHAR" to "字",
            "INT" to "2147483647", "LONG" to "9223372036854775807", "FLOAT" to "NaN", "DOUBLE" to "Infinity")
        scalars.forEach { (type,value) ->
            ShortcutCapabilities.validate(target("v" to ShortcutExtra(type,value)))
            ShortcutCapabilities.validate(target("v" to ShortcutExtra("${type}_ARRAY",items=listOf(value))))
        }
        val invalid=listOf(ShortcutExtra("NULL","not null"), ShortcutExtra("INT","9223372036854775807"),
            ShortcutExtra("BOOLEAN","yes"), ShortcutExtra("BYTE","128"), ShortcutExtra("CHAR","ab"),
            ShortcutExtra("INT_ARRAY",value="1",items=listOf("2")), ShortcutExtra("INT_ARRAY",items=listOf(null)),
            ShortcutExtra("BUNDLE",value="ignored"), ShortcutExtra("STRING",entries=mapOf("ignored" to ShortcutExtra("NULL"))),
            ShortcutExtra("PERSISTABLE_BUNDLE",entries=mapOf("float" to ShortcutExtra("FLOAT","1.0"))),
            ShortcutExtra("PERSISTABLE_BUNDLE",entries=mapOf("bundle" to ShortcutExtra("BUNDLE"))), ShortcutExtra("PARCEL"))
        invalid.forEach { assertThrows(it.toString(),IllegalArgumentException::class.java) { ShortcutCapabilities.validate(target("bad" to it)) } }
    }
    @Test fun budgetsAndIntentInvariantsFailBeforePlatformCalls() {
        val base=target()
        val invalid=listOf(base.copy(intents=List(17){ShortcutIntent()}),
            base.copy(intents=listOf(ShortcutIntent(packageName="owned.example",selector=ShortcutIntent()))),
            base.copy(intents=listOf(ShortcutIntent(componentPackage="owned.example"))),
            base.copy(intents=listOf(ShortcutIntent(extras=(0..256).associate { "$it" to ShortcutExtra("NULL") }))),
            target("large" to ShortcutExtra("STRING","x".repeat(ShortcutCapabilities.MAX_BYTES))),
            target("array" to ShortcutExtra("STRING_ARRAY",items=List(4097){"x"})))
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) { ShortcutCapabilities.validate(it) } }
        val nested="[".repeat(60)+"0"+"]".repeat(60)
        assertThrows(IllegalArgumentException::class.java) { ShortcutCapabilities.parse(mapOf("shortcut" to JsonPrimitive(nested))) }
        var tree:JsonElement=JsonNull
        repeat(60){tree=JsonArray(listOf(tree))}
        assertThrows(IllegalArgumentException::class.java) { ShortcutCapabilities.parse(mapOf("shortcut" to tree)) }
    }
    @Test fun catalogTemplatesValidateButUnconfiguredInstancesCannotBePublished() {
        (ShortcutCapabilities.definitions+TriggerTags.definition).forEach(CapabilityRules::validate)
        (ShortcutCapabilities.providers+TriggerTags.CONDITION).forEach { provider ->
            val node=ScriptNode(provider=provider)
            val rule=RuleDefinition(hook=null,conditions=if(provider==TriggerTags.CONDITION)listOf(node)else emptyList(),
                actions=if(provider==TriggerTags.CONDITION)emptyList()else listOf(node))
            assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule) }
        }
    }
}
