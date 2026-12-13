package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class FlowModelTest {
    private fun condition()=FlowCondition(children=listOf(FlowCondition(node=ScriptNode(language=Language.MVEL,source="true"))))
    private fun flow()=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(FlowBranch(condition=condition(),block=FlowBlock(listOf(ScriptNode(source="1"))))))))
    @Test fun deepCopyRegeneratesEveryIdentityWithoutChangingTheOriginal() {
        val original=flow();val copy=NodeFragment(CapabilityKind.ACTION,node=original).newInstance().node!!
        assertEquals(3,NodeTree.walk(listOf(copy)).size)
        assertTrue(NodeTree.walk(listOf(original)).map{it.id}.intersect(NodeTree.walk(listOf(copy)).map{it.id}.toSet()).isEmpty())
        assertNotEquals(FlowCapabilities.parse(original).branches.single().id,FlowCapabilities.parse(copy).branches.single().id)
        assertEquals(original,Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(original)))
    }
    @Test fun missingConditionsAndWrongRolesAreRejected() {
        assertThrows(IllegalArgumentException::class.java){Wire.validateRule(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=FlowCapabilities.IF))))}
        val bad=FlowBranch(condition=FlowCondition(node=ScriptNode(provider=ToastCapability.SHOW)))
        assertThrows(IllegalArgumentException::class.java){NodeTree.walk(listOf(ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(bad))))))}
    }
    @Test fun valueMatchingPreservesInt64AndTypes() {
        val max=Long.MAX_VALUE;val match=FlowMatch()
        assertTrue(FlowValues.matches(max,match,max,null));assertFalse(FlowValues.matches(max,match,max-1,null));assertFalse(FlowValues.matches("1",match,1L,null))
        assertTrue(FlowValues.matches(5L,FlowMatch(FlowOperator.RANGE),5L,9L))
        assertThrows(IllegalArgumentException::class.java){FlowValues.matches(5L,FlowMatch(FlowOperator.RANGE),9L,5L)}
        assertTrue(FlowValues.matches("应弦",FlowMatch(FlowOperator.REGEX_FULL),"应.*",null))
    }
    @Test fun nestedInsertionAndUpdatesUseStableIds() {
        val root=flow();val spec=FlowCapabilities.parse(root);val b=spec.branches.single()
        val rule=RuleDefinition(hook=null,actions=listOf(root))
        val target=InsertionTarget(CapabilityKind.CONDITION,containerId=root.id,branchId=b.id,groupId=b.condition.id)
        val next=rule.insertNode(target,NodeFragment(CapabilityKind.CONDITION,node=ScriptNode(source="false")))
        val added=FlowCapabilities.parse(next.actions.single()).branches.single().condition.children.last().node!!
        assertEquals(1,rule.actions.size);assertEquals(1,next.actions.size)
        val changed=next.updateNode(CapabilityKind.CONDITION,added.id){it.copy(node=it.node!!.copy(source="true"))}
        assertEquals("true",NodeTree.find(changed.actions,added.id)!!.source)
    }

    @Test fun mixedConditionRowsHonorAnchorsSortAndStaleTargets() {
        val leaf = FlowCondition(node = ScriptNode(source = "true"))
        val group = FlowCondition(children = listOf(FlowCondition(node = ScriptNode(source = "false"))))
        val branch = FlowBranch(condition = FlowCondition(children = listOf(leaf, group)))
        val owner = FlowCapabilities.withSpec(flow(), FlowSpec(branches = listOf(branch), fallback = FlowBlock()))
        val target = InsertionTarget(CapabilityKind.CONDITION, containerId = owner.id, branchId = branch.id, groupId = branch.condition.id)
        val before = ScriptNode(source = "before")
        val after = ScriptNode(source = "after")
        val first = FlowEditorLists.insert(owner, target.copy(anchorId = group.id, after = false), before)
        val second = FlowEditorLists.insert(first, target.copy(anchorId = before.id), after)
        val path = "branches/${branch.id}/condition/children"
        val rows = EditorCollections.entries(second, path)
        assertEquals(listOf(leaf.node!!.id, before.id, after.id, group.id), rows.map(FlowEditorLists::rowId))
        val reordered = FlowEditorLists.reorder(second, path, rows.reversed().map { it.id })
        val removed = FlowEditorLists.remove(reordered, target, before.id)
        assertEquals(listOf(group.id, after.id, leaf.node!!.id), EditorCollections.entries(removed, path).map(FlowEditorLists::rowId))
        assertEquals(group, FlowCapabilities.parse(removed).branches.single().condition.children.first())
        assertThrows(IllegalArgumentException::class.java) { FlowEditorLists.reorder(removed, path, rows.map { it.id }) }
        assertThrows(IllegalArgumentException::class.java) { FlowEditorLists.insert(removed, target.copy(anchorId = before.id), before) }
        assertThrows(IllegalArgumentException::class.java) { FlowEditorLists.insert(removed, target.copy(groupId = "removed"), before) }
        assertThrows(IllegalArgumentException::class.java) { FlowEditorLists.insert(removed, target.copy(branchId = "removed"), before) }
    }

    @Test fun legacyRootLeafKeepsScriptNameAndInversions() {
        val script = ScriptNode(language = Language.MVEL, source = "false", invert = true)
        val root = FlowCondition(node = script, mode = ConditionMode.ANY, invert = true, editor = EditorMetadata(name = "旧条件"))
        val branch = FlowBranch(condition = root)
        val owner = FlowCapabilities.withSpec(flow(), FlowSpec(branches = listOf(branch)))
        val target = InsertionTarget(CapabilityKind.CONDITION, containerId = owner.id, branchId = branch.id, groupId = root.id)
        assertEquals(listOf(root), FlowEditorLists.children(root))
        val renamed = FlowEditorLists.rename(owner, target, script.id, "新名称")
        assertEquals(root.copy(editor = root.editor.copy(name = "新名称")), FlowCapabilities.parse(renamed).branches.single().condition)
        val inserted = FlowEditorLists.insert(owner, target.copy(anchorId = script.id), ScriptNode(source = "true"))
        val group = FlowCapabilities.parse(inserted).branches.single().condition
        assertEquals(root.id, group.id)
        assertTrue(group.invert)
        assertEquals(root.mode, group.mode)
        assertEquals(root.editor, group.children.first().editor)
        assertEquals(script, group.children.first().node)
        assertEquals(root, FlowCapabilities.parse(owner).branches.single().condition)
    }

    @Test fun fallbackPasteClonesOnlyIntoItsOwnBlock() {
        val branch = FlowBranch(condition = condition(), block = FlowBlock(listOf(ScriptNode(source = "branch"))))
        val anchor = ScriptNode(source = "fallback")
        val owner = FlowCapabilities.withSpec(flow(), FlowSpec(branches = listOf(branch), fallback = FlowBlock(listOf(anchor))))
        val rule = RuleDefinition(hook = null, actions = listOf(owner))
        val target = InsertionTarget(CapabilityKind.ACTION, anchorId = anchor.id, after = false, containerId = owner.id, branchId = "default")
        val source = flow()
        val pasted = rule.insertNode(target, NodeFragment(CapabilityKind.ACTION, node = source))
        val spec = FlowCapabilities.parse(pasted.actions.single())
        assertEquals(branch, spec.branches.single())
        val actions = requireNotNull(spec.fallback).actions
        assertEquals(anchor, actions.last())
        assertNotEquals(source.id, actions.first().id)
        assertNotEquals(FlowCapabilities.parse(source).branches.single().id, FlowCapabilities.parse(actions.first()).branches.single().id)
        assertThrows(IllegalArgumentException::class.java) { rule.placeFlowNode(target.copy(anchorId = branch.block.actions.single().id), source) }
        assertThrows(IllegalArgumentException::class.java) { rule.placeFlowNode(target.copy(kind = CapabilityKind.CONDITION), source) }
    }

    @Test fun emptyNewEditorDefaultsLeavePinnedAndSavedTemplatesIntact() {
        FlowCapabilities.definitions.forEach { definition ->
            val spec = FlowCapabilities.parse(FlowEditorLists.newEditorScript(definition))
            assertTrue(spec.branches.single().condition.children.isEmpty())
            assertEquals(FlowPolicy.FIRST, spec.policy)
            val pinned=FlowCapabilities.parse(definition.script!!)
            if (definition.script.provider == FlowCapabilities.APPLICATION_SET) {
                assertEquals(FlowMode.APPLICATION_SET,spec.mode)
                assertTrue(spec.applicationSetId.isEmpty())
                assertEquals(FlowExecution.SEQUENTIAL,spec.branches.single().block.execution)
                assertTrue(spec.branches.single().block.actions.isEmpty())
                assertNull(spec.fallback)
                assertEquals(ApplicationSetCapabilities.ALL,pinned.applicationSetId)
            } else {
                assertEquals(FlowMode.CONDITIONS, spec.mode)
                assertEquals("false", FlowCapabilities.conditions(pinned.branches.single().condition).single().source)
            }
            assertEquals(definition.script, FlowEditorLists.newEditorScript(definition.copy(id = "user.saved.flow")))
        }
    }

    @Test fun valueCaseHidesDormantConditionOutputsFromNewActionInputs() {
        val hidden = ScriptNode(source = "true", outputKey = "inactive")
        val branch = FlowBranch(condition = FlowCondition(node = hidden))
        val before = ScriptNode(source = "1")
        val owner = FlowCapabilities.withSpec(ScriptNode(provider = FlowCapabilities.SWITCH), FlowSpec(mode = FlowMode.VALUE, branches = listOf(branch)))
        val target = InsertionTarget(CapabilityKind.ACTION, containerId = owner.id, branchId = branch.id)
        val action = ScriptNode(source = "2")
        val draft = RuleDefinition(hook = null, actions = listOf(before, owner)).placeFlowNode(target, action)
        assertEquals(listOf(before), NodeTree.preceding(draft, action.id).map { it.node })
        assertThrows(IllegalArgumentException::class.java) { FlowEditorLists.insert(owner, target.copy(kind = CapabilityKind.CONDITION, groupId = branch.condition.id), hidden) }
    }
    @Test fun allDescendantsCountTowardsBudgetAndProtocol() {
        val root=flow();assertEquals(FlowCapabilities.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(root)))){error("no refs")})
        val invalid=root.copy(configuration=FlowCapabilities.config(FlowSpec(branches=List(9){FlowBranch(condition=condition(),block=FlowBlock(List(64){ScriptNode(source="0")}))})))
        assertThrows(IllegalArgumentException::class.java){NodeTree.walk(listOf(invalid))}
    }
    @Test fun everyBuiltinActionAndConditionSurvivesNestedCopyAndRoundTrip() {
        BuiltinCapabilities.definitions.filter { it.kind!=CapabilityKind.TRIGGER }.forEach { definition ->
            val child=NodeTree.newInstance(requireNotNull(definition.script))
            val branch=if(definition.kind==CapabilityKind.CONDITION)FlowBranch(condition=FlowCondition(node=child))
                else FlowBranch(condition=condition(),block=FlowBlock(listOf(child)))
            val container=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(branch))))
            val tree=NodeTree.walk(listOf(container))
            assertTrue(definition.id,tree.any { it.id==child.id })
            val clone=NodeTree.newInstance(container)
            assertEquals(tree.size,NodeTree.walk(listOf(clone)).size)
            assertEquals(clone,Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(clone)))
            assertTrue(NodeTree.walk(listOf(clone)).none { it.id in tree.map(ScriptNode::id) })
            println("FLOW_COVERAGE\t${definition.id}\t${definition.name}\t${definition.kind}\tnested-copy-roundtrip")
        }
    }

    @Test fun inputToolsSeeOnlyPredecessorsAndHideParallelSiblings() {
        val before=ScriptNode(source="1",outputKey="before")
        val a=ScriptNode(source="2",outputKey="first");val b=ScriptNode(source="3",outputKey="second")
        val cond=condition();val branch=FlowBranch(condition=cond,block=FlowBlock(listOf(a,b)))
        fun rule(mode:FlowExecution):RuleDefinition {
            val spec=FlowSpec(branches=listOf(branch.copy(block=branch.block.copy(execution=mode))))
            return RuleDefinition(hook=null,actions=listOf(before,ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(spec)),ScriptNode(source="4",outputKey="future")))
        }
        assertEquals(listOf(before.id)+FlowCapabilities.conditions(cond).map{it.id}+a.id,NodeTree.preceding(rule(FlowExecution.SEQUENTIAL),b.id).map{it.node.id})
        assertEquals(listOf(before.id)+FlowCapabilities.conditions(cond).map{it.id},NodeTree.preceding(rule(FlowExecution.PARALLEL),b.id).map{it.node.id})
    }

    @Test fun pinnedBuiltinFlowResolvesBeforeTraversingItsTemplateChildren() {
        val definition=FlowCapabilities.definitions.first()
        val ref=CapabilityRef(definition.id,definition.version)
        val raw=RuleDefinition(hook=null,actions=listOf(ScriptNode(component=ref)))
        assertEquals(listOf(ref),raw.componentRefs())
        val resolved=CapabilityRules.resolve(raw){definition}
        Wire.validateRule(resolved);assertTrue(NodeTree.walk(resolved.actions).size>1)
    }

    @Test fun invalidStaticTextAndSetMatchersAreRejectedBeforeExecution() {
        for(operator in listOf(FlowOperator.CONTAINS,FlowOperator.REGEX_CONTAINS,FlowOperator.REGEX_FULL)) {
            assertThrows(IllegalArgumentException::class.java) { FlowValues.validate(FlowMatch(operator,JsonPrimitive(123))) }
            FlowValues.validate(FlowMatch(operator,JsonPrimitive("text")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlowValues.validate(FlowMatch(FlowOperator.ONE_OF,JsonArray(listOf(JsonObject(emptyMap())))))
        }
        FlowValues.validate(FlowMatch(FlowOperator.ONE_OF,JsonArray(listOf(JsonNull,JsonPrimitive(true),JsonPrimitive(1),JsonPrimitive("1")))))
        val original=flow()
        val spec=FlowCapabilities.parse(original)
        assertThrows(IllegalArgumentException::class.java) {
            FlowCapabilities.validate(original,spec.copy(branches=spec.branches.map { it.copy(id="default") }))
        }
    }

    @Test fun repeatedPinnedFlowComponentsHaveStableDistinctChildrenAndRuntimeGate() {
        val definition=FlowCapabilities.definitions.first().copy(id="test.component.flow")
        val ref=CapabilityRef(definition.id,definition.version)
        val raw=RuleDefinition(hook=null,actions=List(2){ScriptNode(component=ref)})
        val resolved=CapabilityRules.resolve(raw){definition}
        Wire.validateRule(resolved)
        val ids=NodeTree.walk(resolved.actions).map{it.id}
        assertEquals(ids.size,ids.distinct().size)
        assertEquals(resolved,CapabilityRules.resolve(resolved){definition})
        assertEquals(FlowCapabilities.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(raw)){definition})
        val copied=raw.duplicate()
        Wire.validateRule(CapabilityRules.resolve(copied){definition})
        assertTrue(resolved.actions.all { it.component?.arguments.orEmpty().isEmpty() })
        val pinned=ScriptNode(component=CapabilityRef(FlowCapabilities.definitions.first().id,FlowCapabilities.definitions.first().version))
        val instance=NodeTree.newInstance(pinned)
        Wire.validateRule(CapabilityRules.resolve(RuleDefinition(hook=null,actions=listOf(instance))){FlowCapabilities.definitions.first()})
    }

    @Test fun dialogComponentWithNestedFlowRemainsStableOnRepeatedResolution() {
        val definition=DialogCapabilities.definitions.first()
        val spec=DialogSpec(buttons=listOf(DialogButton(actions=listOf(DialogActionStep(node=flow())))))
        val ref=CapabilityRef(definition.id,definition.version,DialogCapabilities.config(spec))
        val raw=RuleDefinition(hook=null,actions=List(2){ScriptNode(component=ref)})
        val resolved=CapabilityRules.resolve(raw){definition}
        Wire.validateRule(resolved)
        assertEquals(resolved,CapabilityRules.resolve(resolved){definition})
        assertEquals(FlowCapabilities.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(raw)){definition})
    }

}
