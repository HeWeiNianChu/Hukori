package com.hewei.hukori.ui

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ParameterScopeTest {
    private val original=CapabilityDefinition(id="component",parameters=listOf(ParameterField("input","运行名称",editorId="field")),script=ScriptNode(source="original"))
    @Test fun applyPreservesConcurrentParentMetadataAndLargeScript() {
        val baseline=ParameterScope.from(original)
        val current=original.copy(name="另一个编辑",script=ScriptNode(source="x".repeat(300000)),editor=EditorMetadata(collections=mapOf("other" to "保留")))
        val next=baseline.copy(name="输入分组",fields=baseline.fields.map{it.copy(editor=EditorMetadata(name="编辑名称"))})
        val applied=next.applyTo(current,baseline)
        assertEquals(current.name,applied.name)
        assertEquals(current.script,applied.script)
        assertEquals("保留",applied.editor.collections["other"])
        assertEquals("输入分组",applied.editor.collections["parameters"])
        assertEquals("运行名称",applied.parameters.single().label)
    }
    @Test fun conflictingParentParameterChangesAreRejected() {
        val baseline=ParameterScope.from(original)
        val changed=original.copy(parameters=listOf(original.parameters.single().copy(label="另一个修改")))
        assertThrows(IllegalStateException::class.java){baseline.copy(name="新组").applyTo(changed,baseline)}
        assertEquals("另一个修改",changed.parameters.single().label)
    }
    @Test fun legacyBlankIdentityIsAssignedOnlyOnExplicitApply() {
        val legacy=original.copy(parameters=original.parameters.map{it.copy(editorId="")})
        val baseline=ParameterScope.from(legacy)
        assertEquals("",legacy.parameters.single().editorId)
        assertEquals("parameter-0",baseline.applyTo(legacy,baseline).parameters.single().editorId)
    }
}
