package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class ScreenshotActionTest {
    @Test fun systemServerRenamePreservesTheExistingWireValue() {
        val old="""{"uiHost":"SYSTEM_UI","windowType":2010,"mode":"SELECT"}"""
        val decoded=Wire.json.decodeFromString<ScreenshotSpec>(old)
        assertEquals(ScreenshotUiHost.SYSTEM_SERVER,decoded.uiHost)
        assertTrue(Wire.json.encodeToString(decoded).contains("\"uiHost\":\"SYSTEM_UI\""))
        assertEquals("\"SYSTEM_UI\"",Wire.json.encodeToString(ScreenshotUiHost.SYSTEM_SERVER))
        assertEquals(ScreenshotUiHost.APPLICATION,Wire.json.decodeFromString<ScreenshotUiHost>("\"APPLICATION\""))
    }
    @Test fun screenshotNodeHasItsOwnTitleAndPreview() {
        val fragment=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(provider=ScreenshotAction.PROVIDER))
        assertEquals("截图",fragment.title);assertEquals(ScreenshotAction.definition.description,fragment.preview)
    }
    @Test fun defaultsAndSilentDoNotDestroyConfiguredFeedback() {
        val spec=ScreenshotAction.parse(ScriptNode(provider=ScreenshotAction.PROVIDER))
        assertEquals(ScreenshotUiHost.SYSTEM_SERVER,spec.uiHost);assertEquals(2010,spec.windowType)
        assertTrue(spec.confirmSelection);assertEquals(ScreenshotProtection.CAPTURE,spec.secureContent)
        assertEquals(ScreenshotProtection.CAPTURE,spec.protectedContent)
        assertFalse(spec.feedback.flash);assertFalse(spec.feedback.preview);assertFalse(spec.feedback.saveNotice)
        assertTrue(spec.mediaIndex);assertEquals(ScreenshotCorner.BOTTOM_LEFT,spec.feedback.corner)
        val chosen=ScreenshotFeedback(silent=true,sound=true,vibration=true,preview=true)
        assertFalse(chosen.effective().sound);assertFalse(chosen.effective().preview)
        assertTrue(chosen.copy(silent=false).sound);assertTrue(chosen.copy(silent=false).preview)
    }
    @Test fun serializationPreservesEveryOptionAndTypedResult() {
        val spec=ScreenshotSpec(mode=ScreenshotMode.RECTANGLE,uiHost=ScreenshotUiHost.APPLICATION,windowType=2038,
            right="120",bottom="240",storage=ScreenshotStorage.TEMPORARY,format=ScreenshotFormat.JPEG,feedback=ScreenshotFeedback(silent=true))
        val node=ScriptNode(provider=ScreenshotAction.PROVIDER,configuration=ScreenshotAction.configuration(spec))
        assertEquals(spec,ScreenshotAction.parse(Wire.json.decodeFromString(Wire.json.encodeToString(node))))
        val result=ScreenshotResult("content://fixture/image",width=120,height=240,displayId=0,capturedAt=1234,
            rectangle=ScreenshotRect(0,0,120,240),mimeType="image/jpeg",temporary=true).asMap()
        assertEquals(120,result["width"]);assertNull(result["path"]);assertEquals(true,result["temporary"])
    }
    @Test fun explicitCropAndDynamicCoordinatesNeverFallBackToFullScreen() {
        val spec=ScreenshotSpec(mode=ScreenshotMode.RECTANGLE,left="{x}",top="0",right="{right}",bottom="100")
        ScreenshotAction.validate(spec,deferred=true)
        val source=object:InputReferences.Source {
            override fun names(kind:InputReferences.Kind)=listOf("x","right")
            override fun get(kind:InputReferences.Kind,name:String)=when(name){"x"->InputReferences.Value(20);"right"->InputReferences.Value(60);else->null}
        }
        assertEquals(ScreenshotRect(20,0,60,100),ScreenshotAction.rectangle(ScreenshotAction.resolve(spec,source),200,300))
        assertEquals(ScreenshotRect(0,0,200,300),ScreenshotAction.rectangle(ScreenshotSpec(),200,300))
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.rectangle(spec.copy(left="20",right="201"),200,300) }
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(spec.copy(right="{missing}")) }
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(spec.copy(left="20",right="20")) }
    }
    @Test fun preventsTraversalInvalidVersionsAndUnsafeFileNames() {
        for(directory in listOf("Pictures/../DCIM","Pictures//Screenshots","Pictures/./shots"))
            assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(ScreenshotSpec(directory=directory)) }
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(ScreenshotSpec(fileName="../image")) }
        for(directory in listOf("/sdcard/Pictures","Download","/storage/1234-5678/Images"))ScreenshotAction.validate(ScreenshotSpec(directory=directory))
        ScreenshotAction.validate(ScreenshotSpec(storage=ScreenshotStorage.TEMPORARY,directory=""))
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(ScreenshotSpec(version=3)) }
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(ScreenshotSpec(jpegQuality=0)) }
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(ScreenshotSpec(windowType=2005)) }
    }
    @Test fun olderExplicitChoicesSurviveAndScaledOutputKeepsSourceRectangle() {
        val old=Wire.json.decodeFromString<ScreenshotSpec>("""{"version":1,"secureContent":"DEFAULT","protectedContent":"CAPTURE","feedback":{"flash":true,"preview":true,"saveNotice":true}}""")
        ScreenshotAction.validate(old)
        assertTrue(old.feedback.preview);assertTrue(old.feedback.flash);assertTrue(old.feedback.saveNotice)
        assertEquals(ScreenshotProtection.CAPTURE,old.protectedContent)
        val spec=ScreenshotSpec(scaleX="0.5",scaleY="2",lockAspectRatio=false)
        assertEquals(60 to 160,ScreenshotAction.outputSize(spec,ScreenshotRect(10,20,130,100)))
        for(value in listOf("NaN","Infinity","0","-1","5"))assertThrows(IllegalArgumentException::class.java) {
            ScreenshotAction.validate(spec.copy(scaleX=value))
        }
    }
    @Test fun unsupportedAndConflictingOptionsCannotSilentlyProceed() {
        val caps=ScreenshotCapabilities(features=setOf(ScreenshotFeature.SECURE_CAPTURE,ScreenshotFeature.EXCLUDE_LAYERS,ScreenshotFeature.OPTIMIZED),exclusionRequiresRedaction=true)
        caps.validate(ScreenshotSpec())
        assertThrows(IllegalArgumentException::class.java) { caps.validate(ScreenshotSpec(excludeLayers=setOf(ScreenshotLayer.STATUS_BAR))) }
        caps.validate(ScreenshotSpec(secureContent=ScreenshotProtection.REDACT,excludeLayers=setOf(ScreenshotLayer.STATUS_BAR)))
        assertThrows(IllegalArgumentException::class.java) { caps.validate(ScreenshotSpec(captureMode=ScreenshotCaptureMode.REQUIRE_OPTIMIZED,uidMode=ScreenshotUidMode.UID,uid="1000")) }
        assertThrows(IllegalArgumentException::class.java) { caps.validate(ScreenshotSpec(installationOrientation=true)) }
    }
    @Test fun protectedCapturePreferenceUsesOnlyTheSelectedRoutesCapabilities() {
        val spec=ScreenshotSpec(mode=ScreenshotMode.RECTANGLE,left="20",top="30",right="120",bottom="150",
            excludeLayers=setOf(ScreenshotLayer.STATUS_BAR),scaleX="0.5",scaleY="0.5")
        val features=setOf(ScreenshotFeature.SECURE_CAPTURE,ScreenshotFeature.PROTECTED_CAPTURE,
            ScreenshotFeature.EXCLUDE_LAYERS,ScreenshotFeature.FRAME_SCALE)
        val caps=ScreenshotCapabilities(features=features)
        assertSame(spec,caps.resolveProtectedContent(spec))
        val filtered=caps.copy(layerRequired=setOf(ScreenshotFeature.EXCLUDE_LAYERS),
            layerFeatures=features-ScreenshotFeature.PROTECTED_CAPTURE)
        val selected=filtered.resolveProtectedContent(spec)
        assertEquals(spec.copy(protectedContent=ScreenshotProtection.REDACT),selected)
        assertEquals(ScreenshotProtection.CAPTURE,spec.protectedContent)
        filtered.validate(spec);filtered.validate(selected)
        assertEquals(ScreenshotProtection.REDACT,ScreenshotCapabilities().resolveProtectedContent(ScreenshotSpec()).protectedContent)
        assertThrows(IllegalArgumentException::class.java) { ScreenshotCapabilities().validate(ScreenshotSpec()) }
    }
    @Test fun explicitProtectedChoicesAndSavedDefaultsSurviveCapabilityFallback() {
        val caps=ScreenshotCapabilities(features=setOf(ScreenshotFeature.SECURE_CAPTURE))
        for(policy in listOf(ScreenshotProtection.REDACT,ScreenshotProtection.DEFAULT,ScreenshotProtection.THROW_EXCEPTION)) {
            val saved=ScreenshotSpec(protectedContent=policy)
            val restored=ScreenshotAction.parse(ScriptNode(provider=ScreenshotAction.PROVIDER,configuration=ScreenshotAction.configuration(saved)))
            assertEquals(policy,restored.protectedContent)
            assertSame(restored,caps.resolveProtectedContent(restored))
        }
        assertThrows(IllegalArgumentException::class.java) { caps.validate(ScreenshotSpec(protectedContent=ScreenshotProtection.THROW_EXCEPTION)) }
        val missing=Wire.json.decodeFromString<ScreenshotSpec>("""{"version":2}""")
        assertEquals(ScreenshotProtection.CAPTURE,missing.protectedContent)
        val saved=ScreenshotAction.configuration(missing)
        caps.resolveProtectedContent(missing)
        assertEquals(ScreenshotProtection.CAPTURE,ScreenshotAction.parse(ScriptNode(provider=ScreenshotAction.PROVIDER,configuration=saved)).protectedContent)
    }
    @Test fun legacyPolicyRestrictionsSurviveTransportWithoutChangingOldDefaults() {
        val old=Wire.json.decodeFromString<ScreenshotCapabilities>("""{"features":["SECURE_CAPTURE"]}""")
        assertTrue(old.unsupportedSecurePolicies.isEmpty());old.validate(ScreenshotSpec())
        val caps=old.copy(unsupportedSecurePolicies=mapOf(ScreenshotProtection.REDACT to "no independent redaction",
            ScreenshotProtection.DEFAULT to "no independent redaction"))
        val received=Wire.json.decodeFromString<ScreenshotCapabilities>(Wire.json.encodeToString(caps))
        received.validate(ScreenshotSpec())
        for(policy in listOf(ScreenshotProtection.REDACT,ScreenshotProtection.DEFAULT)) {
            assertEquals("no independent redaction",assertThrows(IllegalArgumentException::class.java) {
                received.validate(ScreenshotSpec(secureContent=policy))
            }.message)
        }
        assertEquals(ScreenshotProtection.CAPTURE,ScreenshotSpec().secureContent)
    }
    @Test fun runtimeGateCoversNestedActions() {
        val rule=RuleDefinition(name="截图",hook=null,actions=listOf(ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
            FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(listOf(ScriptNode(provider=ScreenshotAction.PROVIDER))))))))))
        Wire.validateRule(rule)
        assertEquals(ScreenshotAction.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(rule)) { error("no component") })
    }
    @Test fun coordinatePickingAllowsUnfinishedCaptureFieldsButStillValidatesItsOwnInputs() {
        val draft=ScreenshotSpec(mode=ScreenshotMode.RECTANGLE,right="",bottom="",scaleX="",scaleY="{scale}",
            uidMode=ScreenshotUidMode.UID,uid="",directory="",jpegQuality=0,feedback=ScreenshotFeedback(marginX=Float.NaN))
        ScreenshotAction.validateSelection(draft)
        assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(draft) }
        for(invalid in listOf(draft.copy(displayId=""),draft.copy(displayId="-1"),draft.copy(displayId="{display}"),
            draft.copy(displayId="1".repeat(1025)),draft.copy(windowType=2005),draft.copy(version=3))) {
            assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validateSelection(invalid) }
        }
        for(invalid in listOf(ScreenshotSpec(scaleX=""),ScreenshotSpec(directory=""),ScreenshotSpec(uidMode=ScreenshotUidMode.UID),
            ScreenshotSpec(mode=ScreenshotMode.RECTANGLE),ScreenshotSpec(jpegQuality=0))) {
            ScreenshotAction.validateSelection(invalid)
            assertThrows(IllegalArgumentException::class.java) { ScreenshotAction.validate(invalid) }
        }
    }
}
