package com.hewei.hukori.hook

import android.os.Binder
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class WaitPeerReadinessTest {
    private fun owner(id:String,revision:Long=1)=HookPlanOwner(id,revision,HookSpec(packageName="test.peer",processName="test.peer"))
    private fun hub()=HookPeerHub({ HookPeerIdentity(Binder.getCallingUid(),Binder.getCallingPid(),0,"test.peer",setOf("test.peer")) },{_,_->})
    private fun IHukoriHookPeer.fetch(version:Int=ControlCapabilities.MIN_RUNTIME_VERSION)=getPlan(P.Request.newBuilder().setVersion(1).setOperation("hook-plan:$version").build().toByteArray())
    @Test fun acknowledgementsBindTheActuallyInstalledRevisionAndSurviveUnrelatedUpdates() {
        val hub=hub()
        try {
            hub.publish(1,0,listOf(owner("a")));val peer=hub.connect(Binder());peer.fetch()
            assertEquals(setOf("a"),hub.sourceReadiness(setOf("a")).pending)
            peer.reportErrors(arrayOf("a"),arrayOf(""));assertTrue("legacy diagnostics are not an installation acknowledgement",hub.sourceReadiness(setOf("a")).pending.isNotEmpty())
            peer.reportSources(1,0,arrayOf("a"),longArrayOf(1),arrayOf(""))
            assertTrue(hub.sourceReadiness(setOf("a")).pending.isEmpty())
            hub.publish(2,0,listOf(owner("a"),owner("b")))
            assertEquals(setOf("b"),hub.sourceReadiness(setOf("a","b")).pending)
            hub.publish(3,0,listOf(owner("a",2)));peer.fetch()
            peer.reportSources(2,0,arrayOf("a"),longArrayOf(1),arrayOf(""))
            assertEquals(setOf("a"),hub.sourceReadiness(setOf("a")).pending)
            peer.reportSources(3,0,arrayOf("a"),longArrayOf(2),arrayOf("install failed"))
            assertEquals("install failed",hub.sourceReadiness(setOf("a")).errors["a"])
            peer.close();assertTrue(hub.sourceReadiness(setOf("a")).errors.getValue("a").contains("退出"))
        } finally { hub.close();assertTrue(hub.awaitClosed(3000)) }
    }
    @Test fun mediaSourceAcknowledgementUpdatesBothWaitAndPublicReadiness() {
        val hub=hub()
        val marker=owner("media").copy(provider=FileMediaTriggers.MEDIA_ADDED)
        try {
            hub.publish(1,0,listOf(marker));val peer=hub.connect(Binder());peer.fetch()
            assertTrue(hub.diagnostics().keys.any { it.endsWith(FileMediaTriggers.MEDIA_ADDED) })
            peer.reportSources(1,0,arrayOf(marker.id),longArrayOf(marker.revision),arrayOf(""))
            assertTrue(hub.sourceReadiness(setOf(marker.id)).pending.isEmpty())
            assertFalse(hub.diagnostics().keys.any { it.endsWith(FileMediaTriggers.MEDIA_ADDED) })
            hub.publish(2,0,listOf(marker,owner("unrelated")))
            assertTrue(hub.sourceReadiness(setOf(marker.id)).pending.isEmpty())
            peer.fetch()
            peer.reportSources(2,0,arrayOf(marker.id),longArrayOf(marker.revision),arrayOf(""))
            assertFalse(hub.diagnostics().keys.any { it.endsWith(FileMediaTriggers.MEDIA_ADDED) })
            peer.close()
            assertTrue(hub.sourceReadiness(setOf(marker.id)).errors.isNotEmpty())
        } finally { hub.close();assertTrue(hub.awaitClosed(3000)) }
    }
    @Test fun reportsMergeAcrossChunksAndOlderPeersFailVisibly() {
        val hub=hub()
        try {
            val owners=List(40) { owner("owner-$it") };val ids=owners.map { it.id }.toSet()
            hub.publish(1,0,owners);val peer=hub.connect(Binder());peer.fetch(ControlCapabilities.MIN_RUNTIME_VERSION-1)
            assertEquals(ids,hub.sourceReadiness(ids).errors.keys)
            peer.fetch(ControlCapabilities.MIN_RUNTIME_VERSION)
            owners.chunked(32).forEach { chunk -> peer.reportSources(1,0,chunk.map { it.id }.toTypedArray(),LongArray(chunk.size) { 1 },Array(chunk.size) { "" }) }
            assertTrue(hub.sourceReadiness(ids).pending.isEmpty());assertTrue(hub.sourceReadiness(ids).errors.isEmpty())
            peer.close()
        } finally { hub.close();assertTrue(hub.awaitClosed(3000)) }
    }
    @Test fun identicalOwnersInAnotherUserDoNotInheritDisconnectFailures() {
        val hub=hub()
        try {
            hub.publish(1,0,listOf(owner("a")));val peer=hub.connect(Binder());peer.fetch()
            peer.reportSources(1,0,arrayOf("a"),longArrayOf(1),arrayOf(""));peer.close()
            assertTrue(hub.sourceReadiness(setOf("a")).errors.isNotEmpty())
            hub.publish(2,10,listOf(owner("a")))
            assertTrue(hub.sourceReadiness(setOf("a")).errors.isEmpty())
            assertEquals(setOf("a"),hub.sourceReadiness(setOf("a")).pending)
        } finally { hub.close();assertTrue(hub.awaitClosed(3000)) }
    }
    @Test fun menuFailuresRequireTheFetchedCatalogAndNeverAcknowledgeMethodInstallation() {
        var plan=ContextMenuPeerPlan(0,10,listOf(ContextMenuPeerEntry("menu","Menu","local-token")))
        val reports=mutableListOf<Set<String>>()
        val hub=HookPeerHub({ HookPeerIdentity(Binder.getCallingUid(),Binder.getCallingPid(),0,"test.peer",setOf("test.peer")) },{_,_->},
            menus={_,_->Wire.json.encodeToString(plan).toByteArray()})
        hub.onContextMenuFailure={_,_,ids,_->reports+=ids}
        try {
            hub.publish(1,0,listOf(owner("method")));val peer=hub.connect(Binder());peer.fetch()
            peer.reportContextMenuFailure(10,0,"not fetched")
            assertTrue(reports.isEmpty())
            peer.getContextMenuPlan("test.peer")
            peer.reportContextMenuFailure(9,0,"stale");peer.reportContextMenuFailure(10,10,"foreign")
            assertTrue(reports.isEmpty())
            peer.reportContextMenuFailure(10,0,"failed callback")
            assertEquals(listOf(setOf("menu")),reports)
            assertEquals(setOf("method"),hub.sourceReadiness(setOf("method")).pending)
            plan=plan.copy(revision=11);peer.getContextMenuPlan("test.peer")
            peer.reportContextMenuFailure(10,0,"late callback")
            hub.publish(2,10,listOf(owner("method")))
            peer.reportContextMenuFailure(11,0,"old user")
            peer.close();peer.reportContextMenuFailure(11,0,"closed session")
            assertEquals(1,reports.size)
            assertEquals(6L,hub.rejected.get())
        } finally { hub.close();assertTrue(hub.awaitClosed(3000)) }
    }
}
