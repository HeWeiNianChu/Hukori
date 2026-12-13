package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class ControlWallpaperModelTest {
    private fun enabled(id:String) = ScriptNode(provider=ControlCapabilities.RULE_ENABLED,configuration=mapOf("ruleId" to JsonPrimitive(id)))
    private fun waitFor(node:ScriptNode)=ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT),WaitUntilSpec(condition=FlowCondition(node=node)))
    private fun event()=TriggerInstance(spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(setOf("hukori.test.WAKE"))))
    @Test fun newCapabilitiesHaveMatchingKindsAndRuntimeGates() {
        (ControlCapabilities.definitions+WallpaperAction.definitions).forEach { definition ->
            assertEquals(definition,BuiltinCapabilities.find(definition.id,definition.version))
            val node=when(definition.script!!.provider) {
                ControlCapabilities.WAIT -> waitFor(enabled("other"))
                ControlCapabilities.RULE_ENABLED -> enabled("other")
                WallpaperAction.PROVIDER -> WallpaperAction.withSpec(definition.script,WallpaperSpec("https://example.test/image.jpg"))
                else -> definition.script
            }
            val rule=RuleDefinition(hook=null,conditions=if(definition.kind==CapabilityKind.CONDITION)listOf(node)else emptyList(),
                actions=if(definition.kind==CapabilityKind.ACTION)listOf(node)else emptyList())
            Wire.validateRule(rule)
            assertEquals(ControlCapabilities.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(rule)) { requireNotNull(BuiltinCapabilities.find(it.id,it.version)) })
        }
    }
    @Test fun opaqueConditionsRequireAnExplicitWakeAndMutationHooksCannotBeUsed() {
        val opaque=waitFor(ScriptNode(language=Language.MVEL,source="false"))
        assertThrows(IllegalArgumentException::class.java) { ControlCapabilities.validate(opaque,false) }
        val valid=ControlCapabilities.withWait(opaque,ControlCapabilities.parseWait(opaque).copy(wakeEvents=listOf(event())))
        Wire.validateRule(RuleDefinition(hook=null,actions=listOf(valid)))
        val mutate=event().copy(spec=TriggerSpec(hook=HookSpec(mode=HookMode.MUTATE)))
        assertThrows(IllegalArgumentException::class.java) {
            ControlCapabilities.validate(ControlCapabilities.withWait(opaque,ControlCapabilities.parseWait(opaque).copy(wakeEvents=listOf(mutate))),false)
        }
        assertThrows(IllegalArgumentException::class.java) { ControlCapabilities.timeout("0") }
        assertEquals(0,ControlCapabilities.timeout(""));assertEquals(1500,ControlCapabilities.timeout("1500"))
    }
    @Test fun waitDependenciesOnlyReadReferencedNamespacesAndKeepMissingNames() {
        var reads=0
        val source=object:InputReferences.Source {
            override fun names(kind:InputReferences.Kind):Collection<String> {
                assertEquals(InputReferences.Kind.GLOBAL,kind);reads++
                return listOf("flag","flag-long")
            }
            override fun get(kind:InputReferences.Kind,name:String):InputReferences.Value?=error("dependency discovery must not read values")
        }
        assertTrue(InputReferences.observedDependencies("literal",source).isEmpty());assertEquals(0,reads)
        assertEquals(setOf(InputReferences.Kind.GLOBAL to "flag-long",InputReferences.Kind.GLOBAL to "future"),
            InputReferences.observedDependencies("globalVarOf\$flag-long globalVarOf\$future",source))
        assertEquals(1,reads)
    }
    @Test fun freshCopiesIncludeWaitChildrenEventIdsAndCollectionNames() {
        val leaf=enabled("external")
        val original=ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT),WaitUntilSpec(
            condition=FlowCondition(children=listOf(FlowCondition(node=leaf))),wakeEvents=listOf(event())))
        val entry=EditorCollections.entries(original,"condition/children").single()
        val named=original.copy(editor=original.editor.copy(collections=mapOf("condition/children/${entry.id}/children" to "子条件")))
        val copy=NodeTree.newInstance(named)
        val a=ControlCapabilities.parseWait(original);val b=ControlCapabilities.parseWait(copy)
        assertNotEquals(a.condition.children.single().id,b.condition.children.single().id)
        assertNotEquals(leaf.id,NodeTree.children(copy).single().node.id)
        assertNotEquals(a.wakeEvents.single().id,b.wakeEvents.single().id)
        assertEquals(EditorCollections.Type.EVENT,EditorCollections.type(copy,"wakeEvents"))
        assertTrue(copy.editor.collections.keys.single().contains(b.condition.children.single().id))
    }
    @Test fun observableCustomConditionsAreCheckedAfterResolution() {
        val definition=CapabilityDefinition(id="custom.rule.state",kind=CapabilityKind.CONDITION,name="开关状态",script=enabled("target"))
        val wait=waitFor(ScriptNode(component=CapabilityRef(definition.id,definition.version)))
        val rule=RuleDefinition(hook=null,actions=listOf(wait))
        Wire.validateRule(rule)
        val resolved=CapabilityRules.resolve(rule) { definition }
        ControlCapabilities.validate(resolved.actions.single(),false)
        assertEquals(ControlCapabilities.RULE_ENABLED,ControlCapabilities.parseWait(resolved.actions.single()).condition.node!!.provider)
    }
    @Test fun structuredBuiltinWaitArgumentsAreNotTruncatedAtOrdinaryTextBudget() {
        val spec=WaitUntilSpec(condition=FlowCondition(children=List(7) { FlowCondition(node=ScriptNode(source="/*${"x".repeat(6000)}*/false")) }),wakeEvents=listOf(event()))
        val node=ControlCapabilities.withWait(ScriptNode(component=CapabilityRef("builtin.action.${ControlCapabilities.WAIT}",1)),spec)
        val rule=RuleDefinition(hook=null,actions=listOf(node))
        Wire.validateRule(rule)
        val resolved=CapabilityRules.resolve(rule) { requireNotNull(BuiltinCapabilities.find(it.id,it.version)) }
        assertEquals(7,ControlCapabilities.parseWait(resolved.actions.single()).condition.children.size)
    }
    @Test fun importRemapsNativeAndComponentRuleReferencesWithoutChangingExternalIds() {
        val automatic=Samples.screen().copy(id="target",name="target")
        val definition=CapabilityDefinition(id="custom.state",kind=CapabilityKind.CONDITION,name="状态",script=enabled(automatic.id),
            parameters=listOf(ParameterField("ruleId","自动指令",defaultValue=JsonPrimitive(automatic.id))))
        val command=RuleDefinition(id="command",hook=null,automatic=true,actions=listOf(waitFor(enabled("target")),waitFor(enabled("external"))),
            conditions=listOf(ScriptNode(component=CapabilityRef(definition.id,definition.version))))
        val copy=CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(listOf(automatic,command),components=listOf(definition))))
        val target=copy.rules.first { it.name=="target" }.id
        val imported=copy.rules.last()
        assertEquals(target,ControlCapabilities.text(ControlCapabilities.parseWait(imported.actions[0]).condition.node!!,"ruleId"))
        assertEquals("external",ControlCapabilities.text(ControlCapabilities.parseWait(imported.actions[1]).condition.node!!,"ruleId"))
        val component=copy.components.single()
        assertNotEquals(definition.id,component.id)
        assertEquals(target,ControlCapabilities.text(component.script!!,"ruleId"))
        assertEquals(target,component.parameters.single().defaultValue.jsonPrimitive.content)
        assertEquals(component.id,imported.conditions.single().component!!.id)
    }
    @Test fun menusNestedInWakeEventsTravelWithTheShareAndGetFreshIds() {
        val menu=TriggerInstance(spec=TriggerSpec(ExternalTriggers.MENU,configuration=mapOf("menuId" to JsonPrimitive("menu"),"menuTitle" to JsonPrimitive("菜单"))))
        val node=ControlCapabilities.withWait(waitFor(enabled("external")),WaitUntilSpec(condition=FlowCondition(node=enabled("external")),wakeEvents=listOf(menu)))
        val copy=CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(listOf(RuleDefinition(hook=null,actions=listOf(node))),
            contextMenus=listOf(ContextMenuEntry("menu","菜单")))))
        val id=copy.contextMenus.single().id
        assertNotEquals("menu",id)
        assertEquals(id,ExternalTriggers.text(ControlCapabilities.parseWait(copy.rules.single().actions.single()).wakeEvents.single().spec,"menuId"))
    }
    @Test fun importedComponentsKeepStructuredDefaultsAndDoNotInventUndeclaredArguments() {
        val target=Samples.screen().copy(id="target",name="target")
        val state=CapabilityDefinition(id="custom.fixed-state",kind=CapabilityKind.CONDITION,name="固定目标",script=enabled("target"))
        val spec=WaitUntilSpec(condition=FlowCondition(node=ScriptNode(component=CapabilityRef(state.id,state.version))))
        val wait=ControlCapabilities.definitions.single { it.script?.provider==ControlCapabilities.WAIT }.copy(id="custom.wait",name="等待目标",
            parameters=listOf(ParameterField("spec","等待配置",multiline=true,defaultValue=JsonPrimitive(Wire.json.encodeToString(spec)))))
        val command=RuleDefinition(hook=null,actions=listOf(ScriptNode(component=CapabilityRef(wait.id,wait.version))))
        val imported=CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(listOf(target,command),components=listOf(state,wait))))
        val definitions=imported.components.associateBy { it.key }
        val resolved=CapabilityRules.resolve(imported.rules.last()) { definitions.getValue(it.key) }
        val condition=ControlCapabilities.parseWait(resolved.actions.single()).condition.node!!
        assertEquals(imported.rules.first().id,ControlCapabilities.text(condition,"ruleId"))
        assertTrue(condition.component!!.arguments.isEmpty())
        assertNotEquals(state.id,condition.component!!.id)
        CommandTransfer.export(imported.rules,components=imported.components)
    }
    @Test fun fixedWaitBodiesResolveAndScopeChildrenWithoutExposingArguments() {
        val state = CapabilityDefinition(id = "custom.wait-state", kind = CapabilityKind.CONDITION,
            name = "固定目标", script = enabled("target"))
        val source = VariableTriggers.definition
        val spec = WaitUntilSpec(
            condition = FlowCondition(node = ScriptNode(component = CapabilityRef(state.id, state.version))),
            wakeEvents = listOf(TriggerInstance(component = CapabilityRef(source.id, source.version))))
        val fixed = CapabilityDefinition(id = "custom.fixed-wait", kind = CapabilityKind.ACTION,
            name = "等待目标", script = ControlCapabilities.withWait(ScriptNode(provider = ControlCapabilities.WAIT), spec))
        val definitions = listOf(state, source, fixed).associateBy { it.key }
        val first = ScriptNode(component = CapabilityRef(fixed.id, fixed.version))
        val second = ScriptNode(component = CapabilityRef(fixed.id, fixed.version))
        val rule = RuleDefinition(hook = null, actions = listOf(first, second))
        val resolved = CapabilityRules.resolve(rule) { definitions.getValue(it.key) }
        val waits = resolved.actions.map(ControlCapabilities::parseWait)
        for ((action, wait) in resolved.actions.zip(waits)) {
            assertTrue(action.component!!.arguments.isEmpty())
            assertTrue(action.boundParameters.isEmpty())
            ControlCapabilities.validate(action, template = false)
            assertEquals("target", ControlCapabilities.text(wait.condition.node!!, "ruleId"))
            assertEquals(VariableTriggers.ID, wait.wakeEvents.single().spec.provider)
        }
        assertNotEquals(waits[0].condition.node!!.id, waits[1].condition.node!!.id)
        assertNotEquals(waits[0].wakeEvents.single().id, waits[1].wakeEvents.single().id)
        assertEquals(resolved, CapabilityRules.resolve(rule) { definitions.getValue(it.key) })
        // Supplying the same field explicitly still violates the component's public contract.
        val forged = first.copy(component = first.component!!.copy(arguments = mapOf(
            "spec" to JsonPrimitive(Wire.json.encodeToString(spec)))))
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.resolve(rule.copy(actions = listOf(forged))) { definitions.getValue(it.key) }
        }
    }
    @Test fun originalAssetsAreSeparateValidatedAndSharedByHash() {
        val bytes=byteArrayOf(1,2,3,4);val hash=WallpaperAction.hash(bytes)
        val image=ImageAsset(hash,Base64.getEncoder().encodeToString(bytes))
        val node=WallpaperAction.withSpec(ScriptNode(provider=WallpaperAction.PROVIDER),WallpaperSpec(WallpaperAction.ASSET_PREFIX+hash))
        val rule=RuleDefinition(hook=null,actions=listOf(node))
        val preview=CommandTransfer.parse(CommandTransfer.export(listOf(rule),images=listOf(image)))
        assertEquals(listOf(image),preview.images);assertEquals(setOf(hash),WallpaperAction.references(preview.rules))
        assertEquals(WallpaperTarget.BOTH,WallpaperAction.parse(node).target)
        assertThrows(IllegalArgumentException::class.java) { CommandTransfer.export(listOf(rule)) }
        assertThrows(IllegalArgumentException::class.java) { WallpaperAction.decodeAsset(image.copy(data="AQ==")) }
        assertThrows(IllegalArgumentException::class.java) { WallpaperAction.assetId("hukori-image:../file") }
        assertThrows(IllegalArgumentException::class.java) { WallpaperAction.parse(node.copy(configuration=mapOf("image" to JsonPrimitive("ftp://example.test/x")))) }
    }
    @Test fun componentDefaultImagesAndLegacySharesRemainSupported() {
        val bytes=byteArrayOf(9);val hash=WallpaperAction.hash(bytes)
        val image=ImageAsset(hash,Base64.getEncoder().encodeToString(bytes))
        val component=WallpaperAction.definitions.single().copy(id="custom.wallpaper",parameters=listOf(ParameterField("image","图片",defaultValue=JsonPrimitive(WallpaperAction.ASSET_PREFIX+hash))))
        assertEquals(setOf(hash),WallpaperAction.references(emptyList(),listOf(component)))
        assertEquals(listOf(image),CommandTransfer.parse(CommandTransfer.export(emptyList(),components=listOf(component),images=listOf(image))).images)
        for(version in 1..6) assertTrue(CommandTransfer.parse("""{"format":"hukori","version":$version,"rules":[],"collections":[{"name":"旧集合","command":true}]}""").canImport)
    }
}
