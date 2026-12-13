package com.hewei.hukori.runtime

import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.ArrayDeque

class TimeSchedulerControllerTest {
    private class Store : TimePlanStore {
        val saved = HashMap<Int, TimeScheduleState>()
        var failRead = false
        var failWrite = false
        var writes = 0
        var beforeSave: () -> Unit = {}
        override fun load(user: Int): TimeScheduleState { check(!failRead) { "read" }; return saved[user] ?: TimeScheduleState() }
        override fun save(user: Int, state: TimeScheduleState) { beforeSave(); check(!failWrite) { "write" }; writes++; saved[user] = state }
    }
    private class Session : TimeSchedulerSession {
        inner class Registration(val callback: () -> Unit, val clock: Boolean) : TimeRegistration {
            var active = false
            var closes = 0
            override fun register() {
                active = true
                if (clock) { duringClockRegister?.invoke(callback); check(!failClockRegister) { "register clock" } }
                else { duringAlarmRegister(); alarmRegistrations++; check(alarmRegistrations != failAlarmAt) { "register alarm" } }
            }
            override fun close() {
                closes++
                check(if(clock) !failClockClose else !failAlarmClose) { "close handle" }
                active = false
            }
            fun fire() { if(!clock) active = false; callback() }
        }
        val queue = ArrayDeque<() -> Unit>()
        val alarms = ArrayList<Pair<Long, Registration>>()
        val clocks = ArrayList<Registration>()
        var failPrepare = false
        var failClockRegister = false
        var failClockClose = false
        var failAlarmClose = false
        var failPost = false
        var failAlarmAt = -1
        var alarmRegistrations = 0
        var prepared = 0
        var leases = 0
        var duringAlarmRegister: () -> Unit = {}
        var duringClockRegister: (((() -> Unit)) -> Unit)? = null
        override var alive = true
        override fun post(task: () -> Unit): Boolean = if(failPost || !alive) false else { queue.add(task); true }
        override fun prepare() { prepared++; check(!failPrepare) { "prepare" } }
        override fun alarm(at: Long, callback: () -> Unit) = Registration(callback, false).also { alarms += at to it }
        override fun clockChanges(callback: () -> Unit) = Registration(callback, true).also { clocks += it }
        override fun wakeLease(): AutoCloseable { leases++; var held=true; return AutoCloseable { if(held) { held=false; leases-- } } }
        override fun close() { alive=false }
        override fun awaitClosed(timeoutMs: Long): Boolean { drain();return !alive }
        fun step() { if(queue.isNotEmpty())queue.removeFirst().invoke() }
        fun drain() { var count=0;while(queue.isNotEmpty()) { check(count++ < 10000);step() } }
    }
    private class Fixture(capacity:Int=256) {
        var time=Instant.parse("2026-11-09T08:00:00Z").toEpochMilli()
        var zone=ZoneId.of("UTC")
        val store=Store()
        val gate=GenerationGate()
        val sessions=ArrayList<Session>()
        val events=ArrayList<Pair<Int,TimeOccurrence>>()
        val issues=ArrayList<String?>()
        var configure:(Session)->Unit={}
        var onEmit:((Int,TimeOccurrence)->Unit)?=null
        val controller=TimeSchedulerController({ Session().also { configure(it);sessions+=it } },store,gate,{time},{zone},
            {u,o,_,valid-> onEmit?.invoke(u,o); if(valid()) {events+=u to o;true} else false },{issues+=it},capacity)
        val session get()=sessions.last()
        fun owner(provider:String=TimeTriggers.AT,id:String="r",vararg fields:Pair<String,String>)=TimeOwner(id,"t",
            TimeTriggers.parse(TriggerSpec(provider,configuration=fields.associate {it.first to JsonPrimitive(it.second)})))
        fun start(owners:List<TimeOwner> = listOf(owner()),user:Int=0) {controller.replace(user,owners);session.drain()}
        fun fire(late:Long=0) { val (at,alarm)=session.alarms.last();time=at+late;alarm.fire();session.drain() }
    }
    @Test fun eachProviderUsesOneSharedAlarmAndStopsAllResources() {
        TimeTriggers.ids.forEach { provider ->
            val f=Fixture();val owners=(0..4).map {f.owner(provider,"r$it")}
            f.start(owners)
            assertEquals(1,f.session.alarms.count {it.second.active});assertEquals(1,f.session.clocks.count {it.active})
            assertEquals(1,f.session.prepared)
            f.fire(120)
            assertTrue(f.events.isNotEmpty());assertEquals(120,f.controller.lastLatenessMs.get())
            assertEquals(0,f.session.leases);assertEquals(0,f.gate.active)
            f.controller.replace(0,emptyList());f.session.drain()
            assertFalse(f.session.alive);assertEquals(0,f.controller.resources())
            assertTrue(f.store.saved.getValue(0).plans.isEmpty())
            assertFalse(f.session.alarms.any {it.second.active});assertFalse(f.session.clocks.any {it.active})
            f.controller.close();f.controller.close()
        }
    }
    @Test fun unrelatedEditsPreserveDeadlineAndDoNotRegisterAgain() {
        val f=Fixture();val owners=listOf(f.owner());f.start(owners)
        val registered=f.session.alarms.single()
        f.time=registered.first+50
        f.controller.replace(0,owners);f.session.drain()
        assertEquals(1,f.session.alarms.size)
        registered.second.fire();f.session.drain();assertEquals(1,f.events.size)
    }
    @Test fun addingOwnerAtTheSameMinuteDeliversBothAndOldCallbackIsRejected() {
        val f=Fixture();val a=f.owner();f.start(listOf(a));val old=f.session.alarms.last().second
        f.controller.replace(0,listOf(a,f.owner(id="second")));f.session.drain()
        old.fire();f.session.drain();assertTrue(f.events.isEmpty())
        f.fire();assertEquals(setOf("r","second"),f.events.map {it.second.owner.ruleId}.toSet())
    }
    @Test fun rapidDisableReenableCannotReviveOldOwnerOrOldRandomPlan() {
        TimeTriggers.ids.forEach { provider ->
            val f=Fixture();val a=f.owner(provider);f.start(listOf(a));val old=f.session.alarms.last().second
            f.controller.replace(0,emptyList())
            f.controller.replace(0,listOf(a))
            old.fire();f.session.drain()
            assertTrue(f.events.isEmpty());assertEquals(1,f.session.alarms.count {it.second.active})
            f.fire();assertEquals(1,f.events.size)
        }
    }
    @Test fun userSwitchInvalidatesImmediatelyAndPreservesOtherUsersDurablePlans() {
        val f=Fixture();f.start(user=10);val saved=f.store.saved[10];val old=f.session.alarms.last().second
        f.controller.invalidate();old.fire();f.session.drain();assertTrue(f.events.isEmpty())
        f.controller.replace(11,listOf(f.owner()));f.session.drain();assertEquals(saved,f.store.saved[10])
        f.fire();assertEquals(listOf(11),f.events.map {it.first})
        f.controller.replace(10,listOf(f.owner()));f.session.drain();assertTrue(f.store.saved.containsKey(11))
    }
    @Test fun nextRegistrationFailureDoesNotDiscardCommittedCurrentEvent() {
        val f=Fixture();f.configure={it.failAlarmAt=2};f.start();f.fire()
        assertEquals(1,f.events.size);assertTrue(f.issues.any {it?.contains("register alarm")==true})
        assertFalse(f.session.alive);assertEquals(0,f.session.leases)
        assertTrue(f.store.saved.getValue(0).plans.single().date>"2026-11-09")
    }
    @Test fun failedWriteNeverDeliversAndRecoveryLoadsDurableProgress() {
        val f=Fixture();f.start();val durable=f.store.saved[0];f.store.failWrite=true;f.fire()
        assertTrue(f.events.isEmpty());assertEquals(durable,f.store.saved[0]);assertFalse(f.session.alive)
        f.store.failWrite=false;f.controller.replace(0,listOf(f.owner()));f.session.drain()
        assertEquals("2026-11-10",f.store.saved.getValue(0).plans.single().date)
        assertTrue(f.events.isEmpty())
    }
    @Test fun perOwnerDeliveryFailureDoesNotCancelTheOtherOwners() {
        val f=Fixture();f.onEmit={_,o->if(o.owner.ruleId=="a")error("first owner")}
        f.start(listOf(f.owner(id="a"),f.owner(id="b")));f.fire()
        assertEquals(listOf("b"),f.events.map {it.second.owner.ruleId})
        assertEquals(1,f.session.alarms.count {it.second.active});assertEquals(1,f.controller.failures.get())
    }
    @Test fun cancellationFailureStillUnregistersClockAndRetainsFailedHandle() {
        val f=Fixture();f.start();f.session.failAlarmClose=true
        f.controller.replace(0,emptyList());f.session.drain()
        assertFalse(f.session.clocks.any {it.active});assertTrue(f.session.alarms.any {it.second.active})
        assertFalse(f.controller.isIdle());assertEquals(1,f.controller.resources())
        assertThrows(IllegalStateException::class.java) {f.controller.close()}
        f.session.failAlarmClose=false;f.controller.close();assertFalse(f.session.alive)
    }
    @Test fun clockUnregisterFailureStillCancelsAlarmAndCanBeClosedAgain() {
        val f=Fixture();f.start();f.session.failClockClose=true
        assertThrows(IllegalStateException::class.java) {f.controller.close()}
        assertFalse(f.session.alarms.any {it.second.active});assertTrue(f.session.clocks.any {it.active})
        f.session.failClockClose=false;f.controller.close();assertFalse(f.session.alive)
    }
    @Test fun partialClockRegistrationFailureAndEarlyCallbackDoNotPublishOrLeak() {
        val f=Fixture();f.configure={it.failClockRegister=true;it.duringClockRegister={cb->cb()}}
        f.start()
        assertTrue(f.events.isEmpty());assertFalse(f.session.clocks.any {it.active})
        assertFalse(f.session.alarms.any {it.second.active});assertFalse(f.session.alive)
    }
    @Test fun queueOverflowStopsAdmissionReleasesWakeAndRequiresRealUpdate() {
        val f=Fixture(2);f.start();val a=f.owner()
        f.controller.replace(0,listOf(a));f.controller.replace(0,listOf(a))
        val (at,alarm)=f.session.alarms.last();f.time=at;alarm.fire()
        assertEquals(1,f.controller.rejected.get());assertEquals(0,f.session.leases)
        f.session.drain();assertTrue(f.events.isEmpty());assertFalse(f.session.alive)
        assertEquals(0,f.gate.active)
        f.controller.replace(0,listOf(a));f.session.drain();assertEquals(2,f.sessions.size)
        assertEquals(1,f.session.alarms.count {it.second.active})
    }
    @Test fun pendingWorkParticipatesInReloadGateAndCloseInvalidatesQueuedFire() {
        val f=Fixture();f.start();val (at,a)=f.session.alarms.last();f.time=at;a.fire()
        assertFalse(f.controller.isIdle());assertEquals(1,f.gate.active);assertEquals(1,f.session.leases)
        f.controller.close();assertTrue(f.events.isEmpty());assertEquals(0,f.gate.active);assertEquals(0,f.session.leases)
    }
    @Test fun malformedStateAndMissingPlatformContractRetireWithoutAlarm() {
        val f=Fixture();f.store.saved[0]=TimeScheduleState(version=100);f.start()
        assertFalse(f.session.alive);assertTrue(f.session.alarms.isEmpty());assertTrue(f.events.isEmpty())
        val g=Fixture();g.configure={it.failPrepare=true};g.start();assertFalse(g.session.alive)
        assertTrue(g.session.clocks.isEmpty())
    }
    @Test fun inactiveUpdatesDoNotCreateThreadsAndRepeatedCyclesReturnToBaseline() {
        val f=Fixture();f.controller.replace(0,emptyList());assertTrue(f.sessions.isEmpty())
        repeat(100) {
            f.start();f.controller.replace(0,emptyList());f.session.drain();assertTrue(f.controller.isIdle())
            assertEquals(0,f.controller.resources());assertEquals(0,f.gate.active)
        }
        assertTrue(f.sessions.none {it.alive || it.leases!=0 || it.queue.isNotEmpty()})
    }
    @Test fun clockChangeSkipsExpiredButDoesNotRedrawPersistedRandomSlots() {
        val f=Fixture();val owner=f.owner(TimeTriggers.RANDOM,"r","count" to "20");f.start(listOf(owner))
        val slots=f.store.saved.getValue(0).plans.single().minutes
        f.time+=30_000;f.session.clocks.single().fire();f.session.drain()
        assertEquals(slots,f.store.saved.getValue(0).plans.single().minutes)
        f.time=Instant.parse("2026-11-09T11:00:00Z").toEpochMilli()
        f.session.clocks.single().fire();f.session.drain();assertTrue(f.events.isEmpty())
        assertEquals("2026-11-10",f.store.saved.getValue(0).plans.single().date)
    }
    @Test fun reversedUpdatePostsCannotRestoreAnObsoletePlan() {
        val f=Fixture();f.start()
        f.controller.replace(0,listOf(f.owner(id="stale")))
        f.controller.replace(0,listOf(f.owner(id="current")))
        val older=f.session.queue.removeFirst();val newer=f.session.queue.removeFirst()
        newer();older()
        assertEquals("current",f.store.saved.getValue(0).plans.single().ruleId)
        f.fire();assertEquals(listOf("current"),f.events.map {it.second.owner.ruleId})
    }
    @Test fun consumedAlarmRejectedByReloadGateIsRearmedEvenWhenClockMovesBackwards() {
        val f=Fixture();f.start();val (at,alarm)=f.session.alarms.last()
        f.gate.pause();alarm.fire();assertEquals(0,f.session.leases)
        f.gate.resume();f.controller.replace(0,listOf(f.owner()),clockChanged=true);f.session.drain()
        assertEquals(2,f.session.alarms.size);assertEquals(at,f.session.alarms.last().first)
        f.fire();assertEquals(1,f.events.size);f.controller.close()
    }
    @Test fun invalidationRetiresResourcesWithoutRequiringAnotherPlan() {
        val f=Fixture();f.start();val saved=f.store.saved[0]
        f.controller.invalidate();f.session.clocks.single().fire();f.session.drain()
        assertFalse(f.session.alive);assertEquals(saved,f.store.saved[0]);assertTrue(f.controller.isIdle())
    }
    @Test fun invalidationCleanupQueuedAfterNewUserDoesNotCancelNewUserAlarm() {
        val f=Fixture();f.start()
        f.controller.invalidate();val cleanup=f.session.queue.removeFirst()
        f.controller.replace(10,listOf(f.owner()));f.session.drain()
        cleanup()
        assertEquals(1,f.session.alarms.count {it.second.active})
        f.fire();assertEquals(listOf(10),f.events.map {it.first})
    }
    @Test fun blockedStorageOrRegistrationDoesNotBlockInvalidationAndCloseAdmission() {
        listOf(false,true).forEach { blockRegistration ->
            val entered=java.util.concurrent.CountDownLatch(1)
            val release=java.util.concurrent.CountDownLatch(1)
            val exiting=java.util.concurrent.CountDownLatch(1)
            val platform=Session()
            val store=Store()
            val blocked:()->Unit={entered.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
            if(blockRegistration)platform.duringAlarmRegister=blocked else store.beforeSave=blocked
            val executor=java.util.concurrent.Executors.newSingleThreadExecutor()
            val closing=java.util.concurrent.Executors.newSingleThreadExecutor()
            val session=object:TimeSchedulerSession by platform {
                override fun post(task:()->Unit):Boolean {executor.execute(task);return true}
                override val alive get()=!executor.isTerminated
                override fun close() {executor.shutdown()}
                override fun awaitClosed(timeoutMs:Long):Boolean {
                    exiting.countDown();return executor.awaitTermination(timeoutMs,java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            }
            val gate=GenerationGate();val events=java.util.concurrent.atomic.AtomicInteger()
            val controller=TimeSchedulerController({session},store,gate,
                {Instant.parse("2026-11-09T08:00:00Z").toEpochMilli()},{ZoneId.of("UTC")},
                {_,_,_,valid->if(valid()) {events.incrementAndGet();true} else false},{})
            try {
                controller.replace(0,listOf(Fixture().owner()))
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS))
                controller.invalidate() // Must return while the external operation remains blocked.
                val close=closing.submit {controller.close()}
                assertTrue(exiting.await(1,java.util.concurrent.TimeUnit.SECONDS))
                controller.replace(10,listOf(Fixture().owner())) // closed admission, no new work
                assertEquals(1L,gate.active);assertEquals(1L,release.count)
                release.countDown();close.get(5,java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(0,events.get());assertEquals(0L,gate.active)
                assertFalse(platform.alarms.any {it.second.active});assertFalse(platform.clocks.any {it.active})
                assertTrue(executor.isTerminated);assertEquals(0,controller.resources())
            } finally {release.countDown();executor.shutdown();closing.shutdown()}
        }
    }

    @Test fun finalAdmissionRechecksOwnerAfterExternalWakeAcquisition() {
        TimeTriggers.ids.forEach {provider->
            val f=Fixture();val owner=f.owner(provider);f.start(listOf(owner))
            f.onEmit={_,_->f.controller.replace(0,emptyList());f.controller.replace(0,listOf(owner))}
            f.fire();assertTrue(f.events.isEmpty());assertEquals(0L,f.controller.delivered.get())
            f.onEmit=null;f.fire();assertEquals(1,f.events.size)
        }
    }

    @Test fun pausedGenerationDoesNotStartAnUnownedWorker() {
        val f=Fixture();f.gate.pause();f.controller.replace(0,listOf(f.owner()))
        assertTrue(f.sessions.isEmpty());assertEquals(0L,f.gate.active)
        f.gate.resume();f.controller.replace(0,listOf(f.owner()));f.session.drain()
        assertEquals(1,f.sessions.size);f.controller.close()
    }
    @Test fun closingDuringConstructionReportsInFlightAndEventuallyClosesItsSession() {
        val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        val f=Fixture();f.configure={entered.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
        val executor=java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val update=executor.submit {f.controller.replace(0,listOf(f.owner()))}
            assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));assertFalse(f.controller.isIdle())
            assertEquals(1L,f.gate.active)
            assertThrows(IllegalStateException::class.java) {f.controller.close()}
            release.countDown();update.get(5,java.util.concurrent.TimeUnit.SECONDS)
            f.controller.close();assertFalse(f.session.alive);assertEquals(0L,f.gate.active)
        } finally {release.countDown();executor.shutdown()}
    }

    @Test fun oldPublicationSnapshotCannotOverrideNewPlanOrEraseRetiredUserProgress() {
        val f=Fixture();val first=f.owner(id="old")
        f.controller.replace(0,listOf(first),sourceRevision=1);f.session.drain()
        val original=f.store.saved[0]
        f.controller.invalidate(minimumSourceRevision=3)
        f.controller.replace(0,listOf(first),sourceRevision=1)
        f.controller.replace(0,emptyList(),sourceRevision=2)
        f.session.drain();assertEquals(original,f.store.saved[0]);assertFalse(f.session.alive)
        f.controller.replace(10,listOf(f.owner(id="new")),sourceRevision=3);f.session.drain()
        f.controller.replace(0,listOf(first),sourceRevision=1);f.session.drain()
        f.fire();assertEquals(listOf(10),f.events.map {it.first})
        assertEquals(original,f.store.saved[0]);f.controller.close()
    }

}
