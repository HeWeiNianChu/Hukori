package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

/** Reusing a validation walk must still cover dormant content and nested contracts. */
class RuleValidationTraversalTest {
    private fun leaf()=ScriptNode(language=Language.MVEL,source="true")
    private fun flow(children:List<ScriptNode>,enabled:Boolean=true)=ScriptNode(
        provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
            FlowBranch(enabled=enabled,condition=FlowCondition(node=leaf()),block=FlowBlock(children))))))
    private fun rule(node:ScriptNode)=RuleDefinition(hook=null,actions=listOf(node))

    @Test fun duplicateIdsInDisabledNestedActionsRemainInvalid() {
        val repeated=leaf()
        val valid=flow(listOf(repeated,leaf()),enabled=false)
        Wire.validateRule(rule(valid))
        assertThrows(IllegalArgumentException::class.java) {
            Wire.validateRule(rule(flow(listOf(repeated,repeated),enabled=false)))
        }
    }

    @Test fun disabledNestedOutputMappingsAreStillValidated() {
        val valid=flow(listOf(leaf()),enabled=false)
        Wire.validateRule(rule(valid))
        val invalid=flow(listOf(leaf().copy(contextKeyOverrides=mapOf("unknown" to "renamed"))),enabled=false)
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule(invalid)) }
        assertThrows(IllegalArgumentException::class.java) { ContextOutputNames.validateRule(rule(invalid)) }
    }

    @Test fun nestedComponentReferencesRetainTheirOwnValidation() {
        val component=leaf().copy(component=CapabilityRef("owned.component",1))
        Wire.validateRule(rule(flow(listOf(component),enabled=false)))
        assertThrows(IllegalArgumentException::class.java) {
            Wire.validateRule(rule(flow(listOf(component.copy(component=CapabilityRef("invalid id",1))),enabled=false)))
        }
    }

    @Test fun singleParseStillValidatesFlowAndDomainStructure() {
        val emptyFlow=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=emptyList())))
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule(emptyFlow)) }
        val wrongRole=ScriptNode(provider=ExecutionDomains.CONDITION,configuration=ExecutionDomains.config(ExecutionDomainSpec()))
        val domain=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(actions=listOf(wrongRole))))
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule(domain)) }
        val condition=FlowCondition(children=listOf(FlowCondition(id="same",node=leaf()),FlowCondition(id="same",node=leaf())))
        val duplicateGroups=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(FlowBranch(condition=condition)))))
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule(duplicateGroups)) }
    }

    @Test fun conflictingProviderAndComponentCannotSkipEitherExistingValidator() {
        val node=ScriptNode(provider=FlowCapabilities.IF,
            component=CapabilityRef("builtin.action.${ExecutionDomains.ACTION}",1),
            configuration=ExecutionDomains.config(ExecutionDomainSpec(actions=listOf(leaf()))))
        // A valid domain body must not bypass the original Flow IF condition check.
        assertThrows(IllegalArgumentException::class.java) { NodeTree.walk(listOf(node)) }
    }

    @Test fun dormantSubtreesStillCountTowardsTheAggregateBudget() {
        val branches=List(9) { FlowBranch(enabled=false,condition=FlowCondition(node=leaf()),block=FlowBlock(List(64){leaf()})) }
        val node=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=branches)))
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule(node)) }
    }

    @Test fun validationDoesNotCacheAcrossRuleRevisionsOrRewriteNodes() {
        val original=rule(flow(listOf(leaf())))
        val frozen=Wire.json.encodeToString(RuleDefinition.serializer(),original)
        Wire.validateRule(original)
        val changed=original.copy(actions=listOf(original.actions.single().copy(outputKey="context")))
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(changed) }
        Wire.validateRule(original)
        assertEquals(frozen,Wire.json.encodeToString(RuleDefinition.serializer(),original))
    }
}
