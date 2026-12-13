package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.regex.PatternSyntaxException

/** Invalid syntax is a safe sentinel: strict editors reject it, runtime leaves it to its isolated worker. */
class InputRuntimeValidationTest {
    private val config = mapOf("target" to JsonPrimitive("NODE"), "editAction" to JsonPrimitive("COPY"),
        "matchText" to JsonPrimitive("["), "matchTextMode" to JsonPrimitive("REGEX_FULL"))
    private fun native() = ScriptNode(provider=InputActions.EDIT_NODE, configuration=config)
    private fun rule(node: ScriptNode) = RuleDefinition(hook=null, automatic=false, actions=listOf(node))

    @Test fun nativeRulesKeepEditorValidationAndDeferRuntimeCompilation() {
        val value=rule(native())
        assertThrows(PatternSyntaxException::class.java) { Wire.validateRule(value) }
        assertThrows(PatternSyntaxException::class.java) { Wire.validate(RuleSnapshot(rules=listOf(value))) }
        Wire.validateRuleForRuntime(value)
        Wire.validateForRuntime(RuleSnapshot(rules=listOf(value)))
        assertThrows(IllegalArgumentException::class.java) {
            Wire.validateRuleForRuntime(rule(native().copy(configuration=config + ("waitMs" to JsonPrimitive("-1")))))
        }
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRuleForRuntime(value.copy(id="")) }
    }

    @Test fun builtinReferencesDeferOnlyRegexAndRetainParameterAndReferenceChecks() {
        val definition=InputActions.definitions.single { it.id=="builtin.${InputActions.EDIT_NODE}" }
        val value=rule(ScriptNode(component=CapabilityRef(definition.id,definition.version,config)))
        assertThrows(PatternSyntaxException::class.java) { CapabilityRules.resolve(value) { definition } }
        val resolved=CapabilityRules.resolveForRuntime(value) { definition }
        assertEquals(config,resolved.actions.single().boundParameters)
        Wire.validateRuleForRuntime(resolved)
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.resolveForRuntime(value) { definition.copy(version=definition.version+1) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.resolveForRuntime(rule(ScriptNode(component=CapabilityRef(definition.id,definition.version,
                config + ("nodeIndex" to JsonPrimitive("-1")))))) { definition }
        }
    }

    @Test fun disabledNestedInputNodesKeepDeferredCompilationAndUniqueIds() {
        val child=native()
        fun nested(children: List<ScriptNode>)=rule(ScriptNode(provider=FlowCapabilities.IF,
            configuration=FlowCapabilities.config(FlowSpec(branches=listOf(FlowBranch(enabled=false,
                condition=FlowCondition(node=ScriptNode(source="true")),block=FlowBlock(children)))))))
        val value=nested(listOf(child))
        assertThrows(PatternSyntaxException::class.java) { Wire.validateRule(value) }
        Wire.validateRuleForRuntime(value)
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRuleForRuntime(nested(listOf(child,child))) }
    }

    @Test fun customComponentBodiesKeepTheSamePolicyThroughResolution() {
        val definition=CapabilityDefinition(id="custom.input.regex",name="Input",kind=CapabilityKind.ACTION,script=native())
        assertThrows(PatternSyntaxException::class.java) { CapabilityRules.validate(definition) }
        CapabilityRules.validateForRuntime(definition)
        val value=rule(ScriptNode(component=CapabilityRef(definition.id,definition.version)))
        assertThrows(PatternSyntaxException::class.java) { CapabilityRules.resolve(value) { definition } }
        val resolved=CapabilityRules.resolveForRuntime(value) { definition }
        Wire.validateRuleForRuntime(resolved)
        assertEquals("[",InputActions.parse(resolved.actions.single(),validatePatterns=false).target.text.patterns.single())
    }
}
