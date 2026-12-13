package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class ExecutionDomainsTest {
    private fun action()=ScriptNode(language=Language.MVEL,source="1")
    private fun condition()=ScriptNode(language=Language.MVEL,source="true")
    private fun domain(spec:ExecutionDomainSpec,condition:Boolean=false)=ScriptNode(provider=if(condition)ExecutionDomains.CONDITION else ExecutionDomains.ACTION,configuration=ExecutionDomains.config(spec))
    @Test fun domainsRoundTripAndDescendantIdentity() {
        val a=action();val b=condition()
        val group=FlowCondition(children=listOf(FlowCondition(node=b)))
        val root=domain(ExecutionDomainSpec(actions=listOf(a,domain(ExecutionDomainSpec(condition=group),true))))
        // Kinds are checked even for hidden nested content.
        assertThrows(IllegalArgumentException::class.java) { NodeTree.walk(listOf(root)) }
        val rule=RuleDefinition(hook=null,conditions=listOf(domain(ExecutionDomainSpec(condition=group),true)),actions=listOf(domain(ExecutionDomainSpec(actions=listOf(a)))))
        Wire.validateRule(rule)
        val decoded=Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(RuleDefinition.serializer(),rule))
        assertEquals(rule,decoded)
        val copy=NodeTree.newInstance(rule.conditions.single())
        assertTrue(NodeTree.walk(listOf(copy)).map { it.id }.toSet().intersect(NodeTree.walk(rule.conditions).map { it.id }.toSet()).isEmpty())
        assertNotEquals(group.id,ExecutionDomains.parse(copy).condition.id)
    }
    @Test fun editorUsesStableCollectionsAndIndependentKinds() {
        val node=domain(ExecutionDomainSpec(),true)
        val spec=ExecutionDomains.parse(node)
        val target=InsertionTarget(CapabilityKind.CONDITION,containerId=node.id,groupId=spec.condition.id)
        val child=condition()
        val edited=FlowEditorLists.insert(node,target,child)
        assertEquals(child,ExecutionDomains.parse(edited).condition.children.single().node)
        assertTrue(ExecutionDomains.parse(node).condition.children.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { FlowEditorLists.insert(node,target.copy(kind=CapabilityKind.ACTION),action()) }
    }
    @Test fun parallelSiblingsDoNotAdvertiseUnavailableOutputs() {
        val a=action();val b=action();val after=action()
        val parallel=domain(ExecutionDomainSpec(actions=listOf(a,b)))
        val rule=RuleDefinition(hook=null,actions=listOf(parallel,after))
        assertFalse(NodeTree.preceding(rule,b.id).any { it.node.id==a.id })
        assertEquals(listOf(a.id,b.id,parallel.id),NodeTree.preceding(rule,after.id).map { it.node.id })
        val nested=domain(ExecutionDomainSpec(actions=listOf(parallel)))
        assertEquals(listOf(a.id,b.id,parallel.id,nested.id),NodeTree.preceding(rule.copy(actions=listOf(nested,after)),after.id).map { it.node.id })
        val sequential=ExecutionDomains.withSpec(parallel,ExecutionDomains.parse(parallel).copy(execution=FlowExecution.SEQUENTIAL))
        assertTrue(NodeTree.preceding(rule.copy(actions=listOf(sequential,after)),b.id).any { it.node.id==a.id })
    }
    @Test fun appParametersNeverAllowAnEmptyOrAmbiguousTarget() {
        for(id in ApplicationCapabilities.providers) {
            assertThrows(IllegalArgumentException::class.java) { ApplicationCapabilities.parse(ScriptNode(provider=id)) }
            ApplicationCapabilities.parse(ScriptNode(provider=id,configuration=mapOf("packageName" to JsonPrimitive("com.example.app"))))
        }
        assertThrows(IllegalArgumentException::class.java) { ApplicationCapabilities.parse(ScriptNode(provider=ApplicationCapabilities.START_PROCESS,configuration=mapOf("packageName" to JsonPrimitive("com.a\ncom.b")))) }
        assertEquals("com.a:worker",ApplicationCapabilities.processName("com.a",":worker"))
    }
    @Test fun aggregateConditionGroupsCannotBypassTreeDepthAndCount() {
        fun deep(node:ScriptNode):ScriptNode {
            var group=FlowCondition(node=node)
            repeat(8) { group=FlowCondition(children=listOf(group)) }
            return domain(ExecutionDomainSpec(condition=group),true)
        }
        assertThrows(IllegalArgumentException::class.java) { NodeTree.walk(listOf(deep(deep(condition())))) }
        val wide=List(9) { domain(ExecutionDomainSpec(condition=FlowCondition(children=List(64) { FlowCondition() })),true).copy(enabled=false) }
        assertThrows(IllegalArgumentException::class.java) { NodeTree.walk(wide) }
    }
    @Test fun componentDomainsResolveNestedBodiesAndKeepEachInstanceIdentity() {
        val definition=ExecutionDomains.definitions.first {it.kind==CapabilityKind.ACTION}
        val spec=ExecutionDomainSpec(actions=listOf(action()))
        val instance=ExecutionDomains.withSpec(ScriptNode(component=CapabilityRef(definition.id,definition.version)),spec)
        val copied=NodeTree.newInstance(instance)
        val rule=CapabilityRules.resolve(RuleDefinition(hook=null,actions=listOf(instance,copied))) {definition}
        Wire.validateRule(rule)
        val children=rule.actions.map {ExecutionDomains.parse(it).actions.single()}
        assertEquals(spec.actions.single().source,children.first().source)
        assertNotEquals(children.first().id,children.last().id)
        assertEquals(rule,CapabilityRules.resolve(rule) {definition})
    }
    @Test fun newlyIntegratedActionsCannotHideInsideConditionDomainsOrDisabledWaits() {
        val actions=ControlCapabilities.actions+HukoriNetworkActions.providers+InputActions.providers+
            GestureCapabilities.actions+setOf(WallpaperAction.PROVIDER,SqlCapability.PROVIDER,ScreenshotAction.PROVIDER)
        for(provider in actions) for(enabled in listOf(false,true)) {
            val wrong=ScriptNode(provider=provider,enabled=enabled)
            val scope=domain(ExecutionDomainSpec(condition=FlowCondition(node=wrong)),true).copy(enabled=false)
            val rule=RuleDefinition(hook=null,conditions=listOf(scope),actions=listOf(action()))
            val error=assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(rule) }
            assertEquals(provider,"动作不能放入条件列表",error.message)
            val wait=ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT,enabled=false),
                WaitUntilSpec(condition=FlowCondition(node=wrong)))
            val waitError=assertThrows(IllegalArgumentException::class.java) {
                Wire.validateRule(rule.copy(conditions=emptyList(),actions=listOf(domain(ExecutionDomainSpec(actions=listOf(wait))).copy(enabled=false))))
            }
            assertEquals(provider,"动作不能放入条件列表",waitError.message)
        }
    }
    @Test fun integratedConditionsCannotHideInsideActionDomains() {
        for(provider in ControlCapabilities.conditions+GestureCapabilities.RECORDING+ExecutionDomains.CONDITION) {
            val nested=domain(ExecutionDomainSpec(actions=listOf(ScriptNode(provider=provider))))
            val error=assertThrows(IllegalArgumentException::class.java) {
                Wire.validateRule(RuleDefinition(hook=null,actions=listOf(nested)))
            }
            assertTrue(provider,error.message in listOf("条件不能放入动作列表","执行域类型与集合不一致"))
        }
    }
    @Test fun exportActualRegistryForSharedExecutionAudit() {
        val definitions=BuiltinCapabilities.definitions
        definitions.forEach(CapabilityRules::validate)
        definitions.filter {it.kind!=CapabilityKind.TRIGGER}.forEach {
            println("EXECUTION_AUDIT ${it.id}\t${it.kind}\t${it.script?.provider.orEmpty()}\t${it.name}")
        }
    }
}
