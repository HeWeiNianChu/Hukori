package com.hewei.hukori.hook

import com.hewei.hukori.hook.ApplicationObservations as O
import com.hewei.hukori.model.ApplicationTriggers as A
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ApplicationObservationsTest {
    private val app=O.Owner("test.app",0)
    private val other=O.Owner("other.app",0)
    private fun activity(id:Long=1,owner:O.Owner=app,display:Int=0,state:String="RESUMED",visible:Boolean=true)=O.Activity(id,owner,"${owner.packageName}/.Main","${owner.packageName}.Main",display,1,state,visible)
    private fun process(pid:Int=100,seq:Long=1,pkg:String="test.app",uid:Int=10001,user:Int=0)=O.Process(uid,pid,seq,user,pkg,pkg,setOf(pkg))
    private fun notice(id:Long=1,title:String="one",owner:O.Owner=app)=O.Notice("${owner.userId}:${owner.packageName}:n",id,owner,7,null,"jobs",title,"body",false,false)
    private fun List<O.Event>.kinds(provider:String)=filter {it.provider==provider}.map {(it.values["event"] as JsonPrimitive).content}
    @Test fun resumedIsAcknowledgedOncePerCycleAndRecreationIsANewInstance() {
        val s=O();s.seedActivities(emptyList())
        assertTrue(s.activity(activity()).isEmpty());assertEquals(listOf("RESUMED"),s.activity(activity(),true).kinds(A.ACTIVITY))
        assertTrue(s.activity(activity(),true).isEmpty())
        s.activity(activity(state="PAUSED"));s.activity(activity())
        assertEquals(listOf("RESUMED"),s.activity(activity(),true).kinds(A.ACTIVITY))
        assertEquals(listOf("STOPPED"),s.activity(activity(state="STOPPED"),stoppedAcknowledged=true).kinds(A.ACTIVITY))
        assertTrue(s.activity(activity(state="STOPPED"),stoppedAcknowledged=true).isEmpty())
        assertEquals(listOf("DESTROYED"),s.activity(activity(state="DESTROYED")).kinds(A.ACTIVITY))
        s.removeActivity(1);assertEquals(listOf("RESUMED"),s.activity(activity(2),true).kinds(A.ACTIVITY))
    }
    @Test fun stoppedStateWithoutAcknowledgementDoesNotInventOnStopCompletion() {
        val s=O();s.seedActivities(listOf(activity()))
        assertTrue(s.activity(activity(state="STOPPED")).isEmpty())
        assertEquals(listOf("STOPPED"),s.activity(activity(state="STOPPED"),stoppedAcknowledged=true).kinds(A.ACTIVITY))
        assertTrue(s.activity(activity(state="STOPPED"),stoppedAcknowledged=true).isEmpty())
    }
    @Test fun removedDisplayDropsVisibilityAndWindowFocus() {
        val s=O();s.seedActivities(listOf(activity(display=2)));s.seedWindows(mapOf(2 to app))
        s.removeDisplayActivities(2);assertEquals(listOf("BACKGROUND"),s.visibilityCommitted().kinds(A.VISIBILITY))
        assertEquals(listOf("LOSS"),s.window(2,null).kinds(A.WINDOW_FOCUS))
    }
    @Test fun enablingSeedsWithoutSyntheticResumeOrForeground() {
        val s=O();s.seedActivities(listOf(activity()))
        assertTrue(s.activity(activity(),true).isEmpty());assertTrue(s.visibilityCommitted().isEmpty())
    }
    @Test fun sameAppPageReplacementCommitsAsOneVisibilityTransaction() {
        val s=O();s.seedActivities(listOf(activity()))
        s.activity(activity(visible=false));s.activity(activity(2))
        assertTrue(s.visibilityCommitted().isEmpty())
        s.removeActivity(1);s.removeActivity(2)
        val bg=s.visibilityCommitted().single();assertEquals("BACKGROUND",(bg.values["event"] as JsonPrimitive).content)
        assertEquals(setOf("MAIN","ALL"),(bg.values["displayScopes"] as JsonArray).map {it.jsonPrimitive.content}.toSet())
    }
    @Test fun splitScreenPipAndExternalDisplaysKeepOtherVisibleActivities() {
        val s=O();s.seedActivities(listOf(activity(),activity(2,other),activity(3,app,2)))
        s.activity(activity(visible=false))
        val edge=s.visibilityCommitted().single();assertEquals(app,edge.owner)
        assertEquals(JsonArray(listOf(JsonPrimitive("MAIN"))),edge.values["displayScopes"])
        s.removeActivity(3)
        assertEquals(JsonArray(listOf(JsonPrimitive("ALL"))),s.visibilityCommitted().single().values["displayScopes"])
        s.activity(activity(2,other,state="PAUSED"));assertTrue(s.visibilityCommitted().isEmpty())
    }
    @Test fun multipleProcessesProduceOnlyFirstStartAndLastStopForTheApp() {
        val s=O();s.seedProcesses(emptyList());val main=process();val child=process(101).copy(name="test.app:worker")
        assertEquals(listOf("STARTED"),s.processStarted(main).kinds(A.RUNNING))
        assertTrue(s.processStarted(main).isEmpty());assertTrue(s.processStarted(child).kinds(A.RUNNING).isEmpty())
        assertTrue(s.processStopped(main).kinds(A.RUNNING).isEmpty());assertTrue(s.processStopped(main).isEmpty())
        assertEquals(listOf("STOPPED"),s.processStopped(child).kinds(A.RUNNING))
        assertEquals(listOf("STARTED"),s.processStarted(main.copy(sequence=2)).kinds(A.RUNNING))
    }
    @Test fun existingProcessesAreABaselineAndStalePidDeathCannotRemoveNewProcess() {
        val s=O();val old=process();s.seedProcesses(listOf(old))
        assertTrue(s.processStarted(old).isEmpty())
        val fresh=old.copy(sequence=2)
        assertEquals(listOf("STOPPED","STARTED"),s.processStarted(fresh).kinds(A.PROCESS))
        assertTrue(s.processStopped(old).isEmpty());assertEquals(listOf("STOPPED"),s.processStopped(fresh).kinds(A.RUNNING))
    }
    @Test fun sharedUidDoesNotMakeAnUnrelatedPackageRunningAndUsersStaySeparate() {
        val s=O();s.seedProcesses(emptyList())
        assertEquals(setOf(app),s.processStarted(process()).filter {it.provider==A.RUNNING}.map {it.owner}.toSet())
        assertEquals(setOf(other),s.processStarted(process(101,pkg="other.app")).filter {it.provider==A.RUNNING}.map {it.owner}.toSet())
        val user10=process(102,pkg="test.app",uid=1010001,user=10)
        assertEquals(O.Owner("test.app",10),s.processStarted(user10).first {it.provider==A.RUNNING}.owner)
        assertEquals(listOf("STOPPED"),s.processStopped(process()).kinds(A.RUNNING))
    }
    @Test fun sharedProcessMembershipUsesActualPackagesNotAllPackagesOfUid() {
        val s=O();s.seedProcesses(emptyList())
        val p=process().copy(packages=setOf("test.app","linked.app"))
        assertEquals(setOf("test.app","linked.app"),s.processStarted(p).filter {it.provider==A.RUNNING}.map {it.owner.packageName}.toSet())
    }
    @Test fun joiningAndLeavingSharedProcessChangesOnlyActualAppMembership() {
        val s=O();val primary=process();s.seedProcesses(listOf(primary))
        val joined=primary.copy(packages=setOf("test.app","linked.app"))
        val start=s.processMembership(joined)
        assertTrue(start.kinds(A.PROCESS).isEmpty());assertEquals("linked.app",start.single().owner.packageName)
        assertEquals(listOf("STARTED"),start.kinds(A.RUNNING))
        val stop=s.processMembership(primary);assertEquals("linked.app",stop.single().owner.packageName)
        assertEquals(listOf("STOPPED"),stop.kinds(A.RUNNING))
        assertTrue(s.processMembership(process(pid=999)).isEmpty())
    }
    @Test fun notificationsDistinguishIdenticalRepostsAndRemovalThenNewPost() {
        val s=O();val first=notice();s.seedNotices(emptyList())
        assertEquals(listOf("POSTED"),s.posted(first,null).kinds(A.NOTIFICATION));assertTrue(s.posted(first,null).isEmpty())
        val second=notice(2)
        val update=s.posted(second,first).single();assertEquals("UPDATED",update.values["event"]!!.jsonPrimitive.content)
        assertEquals(first.values(),update.values["oldNotification"]!!.jsonObject)
        assertTrue(s.removed(first,2).isEmpty())
        assertEquals(JsonPrimitive("USER"),s.removed(second,2).single().values["reasonGroup"])
        assertTrue(s.removed(second,2).isEmpty());assertEquals(listOf("POSTED"),s.posted(notice(3),null).kinds(A.NOTIFICATION))
    }
    @Test fun existingNotificationsCanBeRemovedWithoutSyntheticPost() {
        val s=O();s.seedNotices(listOf(notice()));assertTrue(s.posted(notice(),null).isEmpty())
        assertEquals(JsonPrimitive("APP"),s.removed(notice(),8).single().values["reasonGroup"])
    }
    @Test fun taskIdentityIncludesUserAndRemovalIsNotAnActivityOrProcessEvent() {
        val s=O();val task=O.Task(app,3);val another=O.Task(O.Owner(app.packageName,10),3)
        s.seedTasks(listOf(task,another));s.taskAdded(task)
        assertEquals(listOf(A.TASK),s.taskRemoved(task).map {it.provider});assertTrue(s.taskRemoved(task).isEmpty())
        assertEquals(10,s.taskRemoved(another).single().owner.userId)
    }
    @Test fun windowFocusLosesOldBeforeGainingNewAndSupportsNullAndNewDisplays() {
        val s=O();s.seedWindows(mapOf(0 to app))
        assertTrue(s.window(0,app).isEmpty());val switch=s.window(0,other)
        assertEquals(listOf("LOSS","GAIN"),switch.kinds(A.WINDOW_FOCUS));assertEquals(listOf(app,other),switch.map {it.owner})
        assertEquals(JsonPrimitive(app.packageName),switch[0].values["oldPackageName"])
        assertEquals(listOf("LOSS"),s.window(0,null).kinds(A.WINDOW_FOCUS));assertTrue(s.window(0,null).isEmpty())
        assertEquals(listOf("GAIN"),s.window(2,app).kinds(A.WINDOW_FOCUS))
    }
    @Test fun audioFocusTracksRealCodesAndDoesNotInventPlayback() {
        val s=O();s.seedFocus(emptyList());val gain=O.Focus(app,10001,"client",1)
        assertEquals(listOf("GAIN"),s.focus(gain,"GRANTED").kinds(A.AUDIO_FOCUS));assertTrue(s.focus(gain,"GAIN").isEmpty())
        assertEquals(listOf("LOSS"),s.focus(gain.copy(value=-3),"LOSS").kinds(A.AUDIO_FOCUS))
        assertEquals(listOf("LOSS"),s.focus(gain.copy(value=-2),"LOSS").kinds(A.AUDIO_FOCUS))
        assertEquals(listOf("GAIN"),s.focus(gain,"GAIN").kinds(A.AUDIO_FOCUS))
        val release=s.focus(gain.copy(value=null),"RELEASED");assertEquals(listOf("LOSS"),release.kinds(A.AUDIO_FOCUS));assertTrue(release.kinds(A.PLAYBACK).isEmpty())
        assertTrue(s.focus(gain.copy(value=null),"RELEASED").isEmpty())
    }
    @Test fun sameClientReplacementDoesNotGenerateALossButFailedReplacementReleases() {
        val pending=FocusRequestReplacements<String>();val key=Triple(10001,"test.app","client")
        assertFalse(pending.defer(key,"ordinary release"))
        pending.begin();assertTrue(pending.defer(key,"old request"));pending.granted(key);assertTrue(pending.end().isEmpty())
        pending.begin();pending.defer(key,"released before failure");assertEquals(listOf("released before failure"),pending.end())
        pending.begin();pending.begin();pending.defer(key,"inner release");assertTrue(pending.end().isEmpty());pending.granted(key);assertTrue(pending.end().isEmpty())
        assertTrue(pending.end().isEmpty())
    }
    @Test fun releaseUsesObservedPolicyGainInsteadOfStaleRequesterLossField() {
        val s=O();val focus=O.Focus(app,10001,"client",1)
        s.seedFocus(listOf(focus.copy(value=-2)))
        s.focus(focus,"POLICY")
        val removed=s.releaseFocus(focus.copy(value=-2),"PROCESS_DIED").single()
        assertEquals(JsonPrimitive("LOSS"),removed.values["event"])
        assertEquals(JsonPrimitive("PROCESS_DIED"),removed.values["reason"])
        assertTrue(s.releaseFocus(focus,"PROCESS_DIED").isEmpty())
        s.focus(focus.copy(value=-1),"LOSS");assertTrue(s.releaseFocus(focus,"RELEASED").isEmpty())
    }
    @Test fun playbackCountsPlayersAndProcessDeathStopsTheLastPlayer() {
        val s=O();val p=process();s.seedProcesses(listOf(p));s.seedPlayers(emptyList())
        val one=O.Player(1,p.uid,p.pid,2);val two=one.copy(id=2)
        assertEquals(listOf("PLAYING"),s.player(one).kinds(A.PLAYBACK));assertTrue(s.player(two).isEmpty())
        assertTrue(s.player(one.copy(state=3)).isEmpty());assertEquals(listOf("STOPPED"),s.player(two.copy(state=4)).kinds(A.PLAYBACK))
        s.player(one);assertEquals(listOf("STOPPED"),s.processStopped(p).kinds(A.PLAYBACK))
        assertTrue(s.player(one.copy(state=0)).isEmpty())
    }
    @Test fun enablingPlaybackDoesNotReplayActivePlayers() {
        val s=O();val p=process();s.seedProcesses(listOf(p));val player=O.Player(1,p.uid,p.pid,2);s.seedPlayers(listOf(player))
        assertTrue(s.player(player).isEmpty());assertEquals(listOf("STOPPED"),s.player(player.copy(state=0)).kinds(A.PLAYBACK))
    }
    @Test fun replacingBroadcastCycleSuppressesDuplicateDeliveryWithoutSuppressingAnotherUpdate() {
        val s=O();s.seedVersions(mapOf(app to 1L))
        assertTrue(s.packageChanged(app,"INSTALLED",null).isEmpty())
        assertTrue(s.packageChanged(app,"REPLACING",null).isEmpty())
        assertEquals(listOf("UPDATED"),s.packageChanged(app,"UPDATED",null).kinds(A.PACKAGE))
        assertTrue(s.packageChanged(app,"UPDATED",null).isEmpty())
        s.packageChanged(app,"REPLACING",null)
        assertEquals(listOf("UPDATED"),s.packageChanged(app,"UPDATED",null).kinds(A.PACKAGE))
        s.packageChanged(app,"UNINSTALLED",null)
        assertTrue(s.packageChanged(app,"UNINSTALLED",null).isEmpty())
        assertEquals(listOf("INSTALLED"),s.packageChanged(app,"INSTALLED",null).kinds(A.PACKAGE))
    }
    @Test fun packageUpdatesPreserveUnknownVersionsInsteadOfQueryingLaterState() {
        val s=O();s.seedVersions(mapOf(app to 3L));val event=s.packageChanged(app,"UPDATED",null).single()
        assertEquals(JsonPrimitive(3L),event.values["oldVersionCode"]);assertEquals(JsonNull,event.values["versionCode"])
        assertEquals(listOf("UNINSTALLED"),s.packageChanged(app,"UNINSTALLED",null).kinds(A.PACKAGE))
        assertEquals(JsonNull,s.packageChanged(app,"INSTALLED",5).single().values["oldVersionCode"])
    }
    @Test fun packageBaselineRacesKeepTheFirstRealInstallAndRemoval() {
        val owner=O.Owner("test.app",0)
        val m=O()
        m.seedVersions(mapOf(owner to null),listOf(owner to "INSTALLED"))
        assertEquals(1,m.packageChanged(owner,"INSTALLED",null).size)
        assertTrue(m.packageChanged(owner,"INSTALLED",null).isEmpty())
        m.seedVersions(emptyMap(),listOf(owner to "UNINSTALLED"))
        assertEquals(1,m.packageChanged(owner,"UNINSTALLED",null).size)
        m.seedVersions(emptyMap(),listOf(owner to "INSTALLED",owner to "UNINSTALLED"))
        assertEquals(1,m.packageChanged(owner,"INSTALLED",null).size)
        assertEquals(1,m.packageChanged(owner,"UNINSTALLED",null).size)
    }
    @Test fun retainedIndexesAreBoundedAndClearedOnRetirement() {
        val m=O(capacity=2)
        m.window(0,app);m.window(1,other)
        assertThrows(IllegalStateException::class.java){m.window(2,app)}
        assertEquals(2,m.window(0,other).size)
        m.clear();assertEquals(1,m.window(2,app).size)
        m.seedVersions(mapOf(app to null,other to null))
        assertThrows(IllegalStateException::class.java){m.packageChanged(O.Owner("third.app",0),"INSTALLED",null)}
        m.clear();assertEquals(1,m.packageChanged(O.Owner("third.app",0),"INSTALLED",null).size)
    }
    @Test fun retainedNotificationTextIsBudgetedAcrossPostsAndReleasedOnRemoval() {
        val first=notice();val second=first.copy(key="second",identity=2)
        val m=O(noticeBudget=first.characters+second.characters-1)
        assertEquals(1,m.posted(first,null).size)
        assertThrows(IllegalStateException::class.java){m.posted(second,null)}
        assertEquals(1,m.removed(first,8).size)
        assertEquals(1,m.posted(second,null).size)
        m.clear();assertEquals(1,m.posted(first,null).size)
    }
    @Test fun displayRetirementDoesNotRetainNullOwners() {
        val m=O(capacity=1)
        m.window(0,app);m.window(0,null)
        assertEquals(1,m.window(1,app).size)
    }

}
