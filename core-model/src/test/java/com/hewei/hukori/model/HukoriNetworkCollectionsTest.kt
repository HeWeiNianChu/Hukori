package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*

class HukoriNetworkCollectionsTest {
    private fun node() = ScriptNode(provider=HukoriNetworkActions.HTTP)
    @Test fun emptyEditorTemplateHasStableIdsAcrossRenders() {
        assertEquals(EditorCollections.entries(node(),"requests").map { it.id },EditorCollections.entries(node(),"requests").map { it.id })
        assertEquals(HukoriNetworkActions.download(ScriptNode(provider=HukoriNetworkActions.DOWNLOAD)),HukoriNetworkActions.download(ScriptNode(provider=HukoriNetworkActions.DOWNLOAD)))
    }
    @Test fun duplicateRequestsRegenerateNestedIdentitiesAndAvoidOutputCollisions() {
        val base = HukoriHttpRequestSpec(url="https://example.invalid",query=listOf(HukoriHttpField(name="q",value="v")),
            body=HukoriHttpBody(HukoriHttpBodyKind.FORM,fields=listOf(HukoriHttpField(name="x",value="y"))))
        val original=node().copy(configuration=HukoriNetworkActions.configuration(HukoriHttpBatchSpec(requests=listOf(base))))
        val rows=EditorCollections.entries(original,"requests")
        val duplicate=Wire.json.decodeFromJsonElement<HukoriHttpRequestSpec>(EditorCollections.duplicate(rows.first(),rows))
        assertNotEquals(base.id,duplicate.id);assertNotEquals(base.query[0].id,duplicate.query[0].id)
        assertNotEquals(base.body.fields[0].id,duplicate.body.fields[0].id)
        assertTrue(base.outputs.map { it.name }.toSet().intersect(duplicate.outputs.map { it.name }.toSet()).isEmpty())
        assertEquals(base.url,duplicate.url)
    }
    @Test fun nestedCollectionUsesStableRequestIdAndPreservesPartialParentDraft() {
        var parent=node()
        val id=HukoriNetworkActions.http(parent).requests.single().id
        val address="requests/$id/headers"
        val child=EditorCollections.newEntry(EditorCollections.Type.HTTP_FIELD,emptyList())
        parent=EditorCollections.set(parent,address,listOf(child))
        EditorCollections.validateDraft(parent,address)
        assertEquals(1,EditorCollections.entries(parent,address).size)
        assertThrows(IllegalArgumentException::class.java) { HukoriNetworkActions.validate(parent) }
        val rows=EditorCollections.entries(parent,"requests")
        val added=EditorCollections.newEntry(EditorCollections.Type.HTTP_REQUEST,rows)
        parent=EditorCollections.set(parent,"requests",listOf(added,rows.single().value))
        assertEquals(1,EditorCollections.entries(parent,address).size)
    }
    @Test fun inactiveConfigurationDoesNotBlockAnExecutableBranch() {
        val active=HukoriHttpRequestSpec(url="https://example.invalid",network=HukoriNetworkProfile(proxy=HukoriProxySpec(mode=HukoriProxyMode.NONE)),invalidInputs=mapOf("proxyPort" to "no"))
        HukoriNetworkActions.validate(HukoriHttpBatchSpec(requests=listOf(active,HukoriHttpRequestSpec(enabled=false)),invalidInputs=mapOf("concurrency" to "no")))
        HukoriNetworkActions.validate(HukoriDownloadSpec(operation=HukoriDownloadOperation.QUERY,taskId="task",invalidInputs=mapOf("connections" to "no")))
        val inactive=active.copy(body=HukoriHttpBody(HukoriHttpBodyKind.NONE,text="{httpBody}"),auth=HukoriHttpAuth(HukoriHttpAuthKind.NONE,token="{httpCode}"))
        HukoriNetworkActions.validate(HukoriHttpBatchSpec(mode=HukoriHttpBatchMode.PARALLEL,requests=listOf(inactive)),true)
    }
    @Test fun denseJsonIsRejectedBeforeTreeAllocation() {
        HukoriNetworkActions.checkJson("{\"commas\":\"[[[,,,,\"}")
        assertThrows(IllegalArgumentException::class.java) { HukoriNetworkActions.checkJson("["+List(17000){"0"}.joinToString(",")+"]") }
    }
}
