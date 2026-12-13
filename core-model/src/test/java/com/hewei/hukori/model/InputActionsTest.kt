package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class InputActionsTest {
    private fun values(vararg pairs:Pair<String,String>)=pairs.associate{it.first to JsonPrimitive(it.second)}
    private val window=ScreenWindow(1,0,42,"sample.app",bounds=ScreenRect(0,0,1000,2000))
    private fun snapshot(vararg nodes:ScreenNode)=ScreenSnapshot(capturedAt=1,capturedNanos=1,durationNanos=1,userId=0,displayId=0,generation=1,windows=listOf(window),nodes=nodes.toList())
    private fun node(id:String,text:String="",description:String="",viewId:String?=null)=ScreenNode(id,1,42,packageName="sample.app",text=text,contentDescription=description,viewId=viewId,boundsInScreen=ScreenRect(100,100,200,200))
    @Test fun textEditorRequiresOneTargetBeforeCheckingEditability() {
        val selector=InputTargetSelector(InputTargetSpec(kind=InputTargetKind.NODE,viewId="edit"))
        val field=ScreenNode("input",window.id,window.generation,viewId="edit",editable=true,visible=true,enabled=true)
        assertEquals(field,selector.editableTarget(snapshot(field)))
        assertNull(selector.editableTarget(snapshot()))
        assertThrows(IllegalArgumentException::class.java) { selector.editableTarget(snapshot(field,field.copy(id="readOnly",editable=false))) }
        assertThrows(IllegalArgumentException::class.java) { selector.editableTarget(snapshot(field.copy(editable=false))) }
        // Password visibility is not an editability rule: paste/undo and selection still
        // use the real connection. Extraction policy is checked for the actual operation.
        val password = field.copy(password=true, text=null)
        assertEquals(password, selector.editableTarget(snapshot(password)))
    }
    @Test fun legacyDialogHostDoesNotAdvertisePickerSupport() {
        val old=Wire.json.decodeFromString<DialogHostState>("""{"connected":true,"version":1}""")
        assertEquals(0,old.inputPickerVersion)
        val updated=old.copy(inputPickerVersion=1)
        assertEquals(updated,Wire.json.decodeFromString<DialogHostState>(Wire.json.encodeToString(updated)))
    }
    @Test fun allFourDefaultsAreValidAndTextInsertsAtSelection(){
        InputActions.providers.forEach{assertEquals(it,InputActions.parse(ScriptNode(provider=it)).provider)}
        assertEquals(InputTextOperation.INSERT,InputActions.parse(ScriptNode(provider=InputActions.TEXT)).operation)
        assertEquals(InputTargetKind.FOCUSED,InputActions.parse(ScriptNode(provider=InputActions.TEXT)).target.kind)
    }
    @Test fun everyMethodAndAdvancedFormSurvivesWireAndRuleValidation(){
        InputActions.methods.forEach{(provider,methods)->methods.forEach{method->
            val node=ScriptNode(provider=provider,configuration=values("method" to method.name,"target" to "NODE","viewId" to "editor","description" to "图标","matchText" to "文字","text" to "甲👩🏽‍💻乙","chunks" to "GRAPHEME","intervalMinMs" to "12","intervalMaxMs" to "42"))
            val decoded=Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(node))
            assertEquals(node,decoded);InputActions.parse(decoded)
            Wire.validateRule(RuleDefinition(hook=null,automatic=false,actions=listOf(decoded)))
        }}
    }
    @Test fun targetFieldsAndAllPatternsMustMatchTheSameNode(){
        val s=snapshot(node("1","下载"),node("2",description="图标"),node("3","下载",description="图标",viewId="sample.app:id/download"))
        val spec=InputActions.parse(InputActions.CLICK,values("target" to "NODE","matchText" to "下载","description" to "图标","viewId" to "download")).target
        assertEquals("3",InputTargetSelector(spec).select(s)?.id)
        assertNull(InputTargetSelector(spec.copy(text=TextMatchSpec(listOf("下载","不存在"),combination=MatchCombination.ALL))).select(s))
    }
    @Test fun contextIdentityRejectsOldWindowsAndMissingReference(){
        val n=node("1");val s=snapshot(n);val ref=InputTargetSelector.reference(s,n)
        assertEquals(n,InputTargetSelector(InputTargetSpec(kind=InputTargetKind.CONTEXT,reference=ref)).select(s))
        assertNull(InputTargetSelector(InputTargetSpec(kind=InputTargetKind.CONTEXT,reference=ref.copy(windowGeneration=41))).select(s))
        assertNull(InputTargetSelector(InputTargetSpec(kind=InputTargetKind.CONTEXT,reference=ref.copy(source="APP_VIEW"))).select(s))
        assertTrue(runCatching{InputActions.parse(InputActions.CLICK,values("target" to "CONTEXT"))}.isFailure)
        InputActions.parse(InputActions.CLICK,values("target" to "CONTEXT","targetRef" to "{inputResult.target}"),deferred=true)
    }
    @Test fun inactiveTrajectoryCannotOverrideDirectionAndPercentBoundsAreEnforced(){
        val spec=InputActions.parse(InputActions.SWIPE,values("points" to "garbage","pathMode" to "DIRECTION"))
        assertTrue(spec.points.isEmpty())
        assertTrue(runCatching{InputActions.parse(InputActions.SWIPE,values("pathMode" to "PATH","points" to "1,2"))}.isFailure)
        assertTrue(runCatching{InputActions.parse(InputActions.CLICK,values("x" to "101"))}.isFailure)
        val result=InputTargetSelector.point(InputTargetSpec(point=InputPoint(100.0,100.0)),ScreenRect(0,0,1000,2000))
        assertEquals(InputPoint(999.0,1999.0),result)
    }
    @Test fun dormantMethodFieldsDoNotBlockDifferentMethodsAndContextDefaultsToNodeCoordinates(){
        val wheel=InputActions.parse(InputActions.SWIPE,values("method" to "WHEEL","pathMode" to "PATH","points" to "invalid","durationMs" to "invalid","row" to "invalid"))
        assertEquals(InputMethod.WHEEL,wheel.method)
        val whole=InputActions.parse(InputActions.TEXT,values("chunks" to "ALL","chunkSize" to "invalid","intervalMinMs" to "invalid"))
        assertEquals(InputTextChunks.ALL,whole.chunks)
        val ref=InputTargetSelector.reference(snapshot(node("1")),node("1"))
        val context=InputActions.parse(InputActions.CLICK,values("target" to "CONTEXT","targetRef" to Wire.json.encodeToString(ref)))
        assertEquals(InputCoordinateSpace.NODE_PERCENT,context.target.space)
        assertEquals(InputPoint(149.5,149.5),InputTargetSelector.point(context.target,ScreenRect(0,0,1000,2000),node("1")))
    }
    @Test fun pickerStoresStableIdsAndMatchingIndexInsteadOfEphemeralNodeHandles(){
        val a=node("old-1",viewId="sample.app:id/icon");val b=node("old-2",viewId="sample.app:id/icon").copy(order=1)
        val result=InputPicker.selection(InputPickRequest(InputPickMode.NODE),snapshot(a,b),listOf(InputPoint(150.0,150.0)),b)
        val spec=InputActions.parse(InputActions.CLICK,result.values)
        assertEquals(2,spec.target.index);assertNull(spec.target.reference);assertEquals("sample.app:id/icon",spec.target.viewId)
        val recreated=snapshot(a.copy(id="new-1"),b.copy(id="new-2"))
        assertEquals("new-2",InputTargetSelector(spec.target).select(recreated)?.id)
        assertFalse(result.values.toString().contains("old-2"))
    }
    @Test fun builtInInputComponentCanRetainMoreThanThirtyTwoAdvancedAndDormantFields(){
        val config=values("method" to "NODE","target" to "NODE","viewId" to "sample:id/list","className" to "android.view.View", "matchText" to "列表","matchTextMode" to "CONTAINS","matchTextCombination" to "ANY",
            "description" to "内容","descriptionMode" to "CONTAINS","descriptionCombination" to "ANY","packages" to "sample","nodeIndex" to "1","waitMs" to "3000","space" to "NODE_PERCENT","x" to "50","y" to "50","offsetX" to "0","offsetY" to "0",
            "displayId" to "0","region" to "","windowTypes" to "1","enhancedPackages" to "","pathMode" to "PATH","points" to "20,80\n80,20","startX" to "50","startY" to "80","endX" to "50","endY" to "20","direction" to "BOTTOM","distance" to "60","durationMs" to "300","sampleHz" to "60","curve" to "LINEAR","wheelStep" to "3","count" to "1","row" to "0","column" to "0","maxScrolls" to "100","scrollTimeoutMs" to "30000","intervalMinMs" to "100","intervalMaxMs" to "100")
        assertTrue(config.size>32);InputActions.parse(InputActions.SWIPE,config)
        val rule=RuleDefinition(hook=null,automatic=false,actions=listOf(ScriptNode(component=CapabilityRef("builtin.${InputActions.SWIPE}",1,config))))
        Wire.validateRule(Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(rule)))
        val resolved = CapabilityRules.resolve(rule) { InputActions.definitions.single { it.id == "builtin.${InputActions.SWIPE}" } }
        assertEquals(config, resolved.actions.single().boundParameters)
        InputActions.parse(resolved.actions.single())
    }
    @Test fun nestedNativeAndComponentInputActionsRequireNewRuntime(){
        val def=InputActions.definitions.first()
        val rule=RuleDefinition(hook=null,automatic=false,actions=listOf(ScriptNode(component=CapabilityRef(def.id,def.version))))
        assertEquals(InputActions.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(rule)){def})
    }
    @Test fun editedInputComponentsResolveThroughTheNativeConfigurationContract() {
        for (definition in InputActions.definitions) {
            val provider = definition.script!!.provider
            val options = if (provider in InputActions.editors) InputActions.editOperations else listOf("COPY")
            for (operation in options) {
                val fields = values("editAction" to operation, "text" to "中文 😀 {argument}",
                    "viewId" to "sample.app:id/editor", "className" to "android.widget.EditText",
                    "packages" to "sample.app", "matchText" to "目标", "matchTextMode" to "CONTAINS")
                val source = RuleDefinition(hook = null, automatic = false, actions = listOf(ScriptNode(
                    component = CapabilityRef(definition.id, definition.version, fields))))
                val resolved = CapabilityRules.resolve(source) { definition }
                Wire.validateRule(resolved)
                val actual = resolved.actions.single()
                assertEquals(provider, actual.provider)
                assertEquals(fields, actual.boundParameters)
                val parsed = InputActions.parse(actual, deferred = true)
                if (provider in InputActions.editors) assertEquals(operation, parsed.editAction)
                if (provider == InputActions.EDIT_NODE) assertEquals("sample.app:id/editor", parsed.target.viewId)
                assertEquals(source.actions.single().component, actual.component)
            }
        }
    }
    @Test fun inputComponentResolutionKeepsValidationAndCustomParameterBoundaries() {
        val definition = InputActions.definitions.single { it.script!!.provider == InputActions.EDIT_NODE }
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.arguments(definition, values("editAction" to "UNKNOWN"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.arguments(definition, values("target" to "POINT"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.arguments(definition, (0..64).associate { "field$it" to JsonPrimitive("value") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.arguments(definition.copy(id = "custom.input"), values("viewId" to "sample:id/editor"))
        }
        val deferred = values("target" to "CONTEXT", "targetRef" to "{inputResult.target}", "editAction" to "PASTE")
        assertEquals(deferred, CapabilityRules.arguments(definition, deferred))
    }

    @Test fun runtimeDefersPatternCompilationWhileNodeConfirmationStillValidatesIt() {
        val configuration=values("target" to "NODE","matchText" to "[","matchTextMode" to "REGEX_FULL")
        assertThrows(IllegalArgumentException::class.java) { InputActions.parse(InputActions.EDIT_NODE,configuration) }
        val plan=InputActions.parse(InputActions.EDIT_NODE,configuration,validatePatterns=false)
        assertEquals(listOf("["),plan.target.text.patterns)
        assertEquals(TextMatchMode.REGEX_FULL,plan.target.text.mode)
    }

}
