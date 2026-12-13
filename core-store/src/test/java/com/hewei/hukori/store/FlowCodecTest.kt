package com.hewei.hukori.store

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class FlowCodecTest {
    @Test fun executionDomainsKeepIdentityAndPolicyThroughStorageSharingAndDuplication() {
        val action=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(
            ExecutionDomainSpec(execution=FlowExecution.SEQUENTIAL,actions=listOf(ScriptNode(language=Language.MVEL,source="1")))))
        val condition=ScriptNode(provider=ExecutionDomains.CONDITION,configuration=ExecutionDomains.config(
            ExecutionDomainSpec(condition=FlowCondition(mode=ConditionMode.ANY,children=listOf(FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")))))))
        val rule=RuleDefinition(hook=HookSpec(),automatic=true,conditions=listOf(condition),actions=listOf(action))
        assertEquals(rule,RuleCodec.decode(RuleCodec.encode(rule)))
        val preview=CommandTransfer.parse(CommandTransfer.export(listOf(rule)))
        assertTrue(preview.issues.toString(),preview.canImport)
        val imported=CommandTransfer.materialize(preview).rules.single()
        val old=NodeTree.walk(rule.conditions+rule.actions).map {it.id}.toSet()
        assertTrue(NodeTree.walk(imported.conditions+imported.actions).none {it.id in old})
        assertNotEquals(ExecutionDomains.parse(condition).condition.id,ExecutionDomains.parse(imported.conditions.single()).condition.id)
        assertEquals(FlowExecution.SEQUENTIAL,ExecutionDomains.parse(imported.actions.single()).execution)
        assertEquals(ConditionMode.ANY,ExecutionDomains.parse(imported.conditions.single()).condition.mode)
        Wire.validateRule(imported)
    }
    @Test fun nestedFlowsRoundTripThroughStorageShareAndDuplication() {
        val inner=FlowCapabilities.definitions.first().script!!
        val branch=FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(listOf(inner),FlowExecution.PARALLEL))
        val flow=ScriptNode(provider=FlowCapabilities.SWITCH,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(branch),fallback=FlowBlock())))
        val rule=RuleDefinition(hook=null,actions=listOf(flow))
        assertEquals(rule,RuleCodec.decode(RuleCodec.encode(rule)))
        val preview=CommandTransfer.parse(CommandTransfer.export(listOf(rule)))
        assertTrue(preview.issues.toString(),preview.canImport);assertEquals(rule.commandContent(),preview.rules.single())
        val imported=CommandTransfer.materialize(preview).rules.single()
        val old=NodeTree.walk(rule.actions).map{it.id}.toSet()
        assertTrue(NodeTree.walk(imported.actions).none{it.id in old})
        Wire.validateRule(imported)
    }
}
