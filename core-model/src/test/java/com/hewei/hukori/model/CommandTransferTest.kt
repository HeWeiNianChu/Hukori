package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class CommandTransferTest {
    private fun share(body: String,type: String = "da") = "$body\n###------###\n{\"type\":\"$type\"}"
    @Test fun nativeRoundTripKeepsCompleteDefinitionAndCreatesNewIds() {
        val original = Samples.screen().copy(enabled = true,group = "工作",locals = mapOf("answer" to VariableValue("42",type = VariableType.INT64)))
        val group = CommandCollection(name = "工作",command = false)
        val preview = CommandTransfer.parse(CommandTransfer.export(listOf(original),listOf(group)))
        assertEquals(original,preview.rules.single())
        val imported = CommandTransfer.materialize(preview)
        assertNotEquals(original.id,imported.rules.single().id)
        assertNotEquals(original.actions.single().id,imported.rules.single().actions.single().id)
        assertFalse(imported.rules.single().enabled)
        assertEquals(original.locals,imported.rules.single().locals)
        assertEquals("工作",imported.collections.single().name)
    }
    @Test fun emptyCollectionCanBeSharedAndImported() {
        val preview = CommandTransfer.parse(CommandTransfer.export(emptyList(),listOf(CommandCollection(name="空集合",command=true))))
        assertTrue(preview.canImport)
        assertEquals(0,preview.rules.size)
    }
    @Test fun supportedShortXActionsPreserveChannelsOutputsAndErrorPolicy() {
        val input = share("""{"title":"test","conflictPolicy":"ConflictStrategy_SkipNew","actions":[
            {"@type":"type.googleapis.com/ExecuteJS","expression":"1+2","context":"CoroutineContext_IO","customContextDataKey":{"keys":[{"key":"jsRet","value":"answer"}]}},
            {"@type":"type.googleapis.com/ExecuteMVEL","expression":"true","actionOnError":"Break"},
            {"@type":"type.googleapis.com/ShellCommand","command":"printf ok","singleShot":true}]}""")
        val preview = CommandTransfer.parse(input)
        assertEquals(emptyList<String>(),preview.issues)
        val nodes = preview.rules.single().actions
        assertEquals("answer",nodes[0].outputKey)
        assertEquals(ScriptThread.IO,nodes[0].thread)
        assertTrue(nodes[0].continueOnError)
        assertFalse(nodes[1].continueOnError)
        assertEquals(Language.SHELL,nodes[2].language)
        assertTrue(nodes[2].singleShot)
    }
    @Test fun methodHookConstraintsUseProtoTypeUrls() {
        val input = share("""{"title":"hook","conflictPolicy":"ConflictStrategy_SkipNew","facts":[
            {"@type":"type.googleapis.com/MethodHook","packageName":"android","className":"android.example.Target","methodName":"read",
             "constraint":[{"@type":"type.googleapis.com/MethodHookConstraintParamsCount","count":1},
                {"@type":"type.googleapis.com/MethodHookConstraintParamsType","type":["java.lang.String"]},
                {"@type":"type.googleapis.com/MethodHookConstraintReturnType","type":"boolean"}]}],
             "conditions":[{"@type":"type.googleapis.com/MatchJS","expression":"true"}],"actions":[]}""", "rule")
        val preview = CommandTransfer.parse(input)
        assertEquals(emptyList<String>(),preview.issues)
        assertEquals(listOf("java.lang.String"),preview.rules.single().hook!!.parameterTypes)
        assertEquals("boolean",preview.rules.single().hook!!.returnType)
    }
    @Test fun unsupportedNodesNeverSilentlyDisappear() {
        val preview = CommandTransfer.parse(share("""{"title":"unsafe","conflictPolicy":"ConflictStrategy_SkipNew","actions":[{"@type":"type.googleapis.com/ShowToast","message":"x"}]}"""))
        assertFalse(preview.canImport)
        assertTrue(preview.issues.any { "ShowToast" in it })
        assertThrows(IllegalArgumentException::class.java) { CommandTransfer.materialize(preview) }
    }
    @Test fun concurrencyAndLifecycleChangesBlockConversion() {
        val preview = CommandTransfer.parse(share("""{"title":"test","hook":{"actionsOnStart":[{"@type":"type.googleapis.com/NoAction"}]},"actions":[]} """))
        assertFalse(preview.canImport)
        assertTrue(preview.issues.any { "并发" in it })
        assertTrue(preview.issues.any { "hook" in it })
    }
    @Test fun unsupportedNativeVersionIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { CommandTransfer.parse("""{"format":"hukori","version":99,"rules":[],"collections":[]}""") }
    }
    @Test fun nativeUnknownExecutableFieldsAreRejected() {
        assertThrows(Exception::class.java) { CommandTransfer.parse("""{"format":"hukori","version":1,"rules":[],"surprise":true}""") }
    }
    @Test fun duplicateRegeneratesEveryNodeIdentity() {
        val original = Samples.command()
        val copy = original.duplicate()
        assertNotEquals(original.id,copy.id)
        assertTrue((copy.actions+copy.conditions).none { node -> (original.actions+original.conditions).any { it.id == node.id } })
        assertEquals(original.actions.map { it.source },copy.actions.map { it.source })
    }
    @Test fun synchronousMutationNativeRoundTrip(){
        val original=Samples.screen().copy(hook=HookSpec(packageName="sample.app",processName="sample.app:worker",mode=HookMode.MUTATE,
            expressions=listOf(HookExpression("param.setResult(7)","answer")),priority=23,callbackBudgetMs=0))
        assertEquals(original,CommandTransfer.parse(CommandTransfer.export(listOf(original))).rules.single())
    }
}
