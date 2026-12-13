package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*

class HukoriNetworkActionsTest {
    @Test fun defaultsAndShareRoundTrip() {
        val spec=HukoriHttpBatchSpec(requests=listOf(HukoriHttpRequestSpec(url="https://example.org/")))
        HukoriNetworkActions.validate(spec); val node=ScriptNode(provider=HukoriNetworkActions.HTTP,configuration=HukoriNetworkActions.configuration(spec))
        assertEquals(spec,HukoriNetworkActions.http(Wire.json.decodeFromString(Wire.json.encodeToString(node))))
        assertEquals(4,spec.concurrency); assertEquals(HukoriHttpFailureMode.COLLECT_ALL,spec.failureMode)
    }
    @Test fun pointersPreserveNullMissingAndEscapes() {
        val json=Wire.json.parseToJsonElement("{\"a/b\":{\"~\":[null,7]}}")
        assertEquals(HukoriJsonExtraction(HukoriJsonState.VALUE,JsonNull),HukoriNetworkActions.extract(json,"/a~1b/~0/0"))
        assertEquals(7L,HukoriNetworkActions.native(HukoriNetworkActions.extract(json,"/a~1b/~0/1").value))
        assertEquals(HukoriJsonState.MISSING,HukoriNetworkActions.extract(json,"/a~1b/~0/01").state)
    }
    @Test fun conflictsAndParallelDependenciesAreRejected() {
        val first=HukoriHttpRequestSpec(url="https://example.org")
        assertThrows(IllegalArgumentException::class.java) { HukoriNetworkActions.validate(HukoriHttpBatchSpec(requests=listOf(first,first.copy(id="second")))) }
        val second=first.copy(id="second",url="https://example.org/{httpCode}",outputs=emptyList())
        HukoriNetworkActions.validate(HukoriHttpBatchSpec(requests=listOf(first,second)),true)
        assertThrows(IllegalArgumentException::class.java) { HukoriNetworkActions.validate(HukoriHttpBatchSpec(mode=HukoriHttpBatchMode.PARALLEL,requests=listOf(first,second)),true) }
    }
    @Test fun filenameAndHashAreCheckedWithoutMislabelingUriPaths() {
        val spec=HukoriDownloadSpec(request=HukoriHttpRequestSpec(url="https://example.org/f"),destination=HukoriDownloadDestination(directory="/storage/emulated/0/Download"))
        HukoriNetworkActions.validate(spec)
        assertThrows(IllegalArgumentException::class.java) { HukoriNetworkActions.validate(spec.copy(destination=spec.destination.copy(fileName="../other"))) }
        val result=HukoriDownloadTaskSnapshot("task",uri="content://provider/document/42")
        assertNull(HukoriNetworkActions.outputs(spec,result)["downloadPath"])
    }
    @Test fun multipleJsonVariableNamesReuseOneTypedConversion() {
        val json=Wire.json.parseToJsonElement("{\"items\":[1,2,3]}")
        val spec=HukoriHttpRequestSpec(outputs=listOf(
            HukoriHttpOutput(field=HukoriHttpOutputField.JSON,name="one"),HukoriHttpOutput(field=HukoriHttpOutputField.JSON,name="two")))
        val output=HukoriNetworkActions.outputs(spec,HukoriHttpOutcome(spec.id,json=json,jsonState=HukoriJsonState.VALUE))
        assertSame(output["one"],output["two"])
    }

    @Test fun networkAndGestureAdmissionRemainIndependentAfterAbiAppend() {
        val gesture=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=GestureCapabilities.STOP)))
        assertEquals(GestureCapabilities.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(gesture)) { error("No component in native fixture") })
        HukoriNetworkActions.builtins.forEach { definition ->
            listOf(requireNotNull(definition.script),ScriptNode(component=CapabilityRef(definition.id,definition.version))).forEach { node ->
                val rule=gesture.copy(actions=gesture.actions+node)
                assertEquals(HukoriNetworkActions.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(rule)) { definition })
            }
        }
    }

}
