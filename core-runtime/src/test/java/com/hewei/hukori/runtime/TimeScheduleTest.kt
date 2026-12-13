package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.*
import kotlin.random.Random

class TimeScheduleTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val monday = LocalDate.of(2026,11,9)
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private fun config(provider: String = TimeTriggers.PERIOD, vararg values: Pair<String,String>) =
        TimeTriggers.parse(TriggerSpec(provider,configuration = values.associate { it.first to JsonPrimitive(it.second) }))
    private fun owner(c: TimeConfiguration, id: String = "t") = TimeOwner("r",id,c)
    @Test fun fixedCountIncludesBothEndsAndDistributesRemainder() {
        val c = config(TimeTriggers.PERIOD,"count" to "8")
        val minutes = TimePlanner.minutes(c,monday,zone,Random(1))
        assertEquals(8,minutes.size);assertEquals(540,minutes.first());assertEquals(600,minutes.last())
        assertTrue(minutes.zipWithNext { a,b -> b-a }.all { it in 8..9 })
        assertEquals(listOf(540),TimePlanner.minutes(c.copy(count=1),monday,zone,Random(1)))
    }
    @Test fun intervalStartsAtStartAndDoesNotInventEnd() {
        val c = config(TimeTriggers.PERIOD,"mode" to "INTERVAL","interval" to "17")
        assertEquals(listOf(540,557,574,591),TimePlanner.minutes(c,monday,zone,Random(1)))
    }
    @Test fun randomHasExactDistinctMinuteCountAcrossSeeds() {
        val c = config(TimeTriggers.RANDOM,"count" to "61")
        repeat(100) { seed -> assertEquals((540..600).toList(),TimePlanner.minutes(c,monday,zone,Random(seed))) }
        val pair = c.copy(count=2)
        repeat(100) { seed ->
            val slots = TimePlanner.minutes(pair,monday,zone,Random(seed))
            assertEquals(2,slots.size);assertTrue(slots.first() < slots.last());assertTrue(slots.all { it in 540..600 })
        }
    }
    @Test fun overnightBelongsToStartingWeekday() {
        val c = config(TimeTriggers.PERIOD,"weekdays" to "1","start" to "23:00","end" to "01:00","count" to "3")
        val book = TimeSchedule(zone,Random(2))
        book.replace(listOf(owner(c)),at("2026-11-10T00:00:01"))
        assertEquals(at("2026-11-10T01:00:00"),book.nextAt)
        assertEquals("2026-11-09",book.snapshot().plans.single().date)
        book.fire(book.nextAt!!,book.nextAt!!)
        assertEquals(at("2026-11-16T23:00:00"),book.nextAt)
    }
    @Test fun partialRandomGetsFullCountAndInsufficientWindowWaits() {
        val c = config(TimeTriggers.RANDOM,"start" to "01:00","end" to "02:00","count" to "2")
        val book = TimeSchedule(zone,Random(4))
        book.replace(listOf(owner(c)),at("2026-11-09T01:30:00"))
        val state = book.snapshot().plans.single()
        assertEquals(2,state.minutes.size);assertTrue(state.minutes.all { it in 91..120 })
        val late = TimeSchedule(zone,Random(4))
        late.replace(listOf(owner(c)),at("2026-11-09T01:59:01"))
        assertEquals("2026-11-10",late.snapshot().plans.single().date)
    }
    @Test fun persistedRandomIsNotDrawnAgainOnRecovery() {
        val c = config(TimeTriggers.RANDOM,"count" to "12")
        val book = TimeSchedule(zone,Random(1));val owners = listOf(owner(c))
        book.replace(owners,at("2026-11-09T08:00:00"))
        val first = book.nextAt!!;val before = book.snapshot().plans.single().minutes
        val fired = book.fire(first,first+234).single()
        assertEquals(1,fired.index);assertEquals(234,fired.actualAt-fired.scheduledAt)
        val json = Wire.json.encodeToString(TimeScheduleState.serializer(),book.snapshot())
        val restored = TimeSchedule(zone,Random(999),Wire.json.decodeFromString<TimeScheduleState>(json))
        restored.replace(owners,first+500)
        assertEquals(before,restored.snapshot().plans.single().minutes)
        assertEquals(1,restored.snapshot().plans.single().cursor)
        assertEquals(book.nextAt,restored.nextAt)
        assertTrue(restored.fire(first,first+500).isEmpty())
    }
    @Test fun recoverySkipsPastWhileLiveEditPreservesArmedDeadline() {
        val c = config(TimeTriggers.PERIOD,"count" to "3")
        val book = TimeSchedule(zone);val owners = listOf(owner(c))
        book.replace(owners,at("2026-11-09T08:00:00"));val stored=book.snapshot()
        book.replace(owners,at("2026-11-09T09:00:01"))
        assertEquals(at("2026-11-09T09:00:00"),book.nextAt)
        assertEquals(1,book.fire(book.nextAt!!,at("2026-11-09T09:00:01")).size)
        val recovered=TimeSchedule(zone,restored=stored);recovered.replace(owners,at("2026-11-09T09:31:00"))
        assertEquals(at("2026-11-09T10:00:00"),recovered.nextAt);assertEquals(2L,recovered.skipped())
    }
    @Test fun rollbackDoesNotDuplicateAndDeletionInvalidatesCallbacks() {
        val c=config(TimeTriggers.PERIOD,"count" to "3");val book=TimeSchedule(zone);val owners=listOf(owner(c))
        book.replace(owners,at("2026-11-09T08:00:00"));val first=book.nextAt!!
        book.fire(first,first);book.rebase(at("2026-11-09T08:50:00"),zone)
        assertEquals(at("2026-11-09T09:30:00"),book.nextAt)
        assertTrue(book.fire(first,first).isEmpty())
        val armed=book.nextAt!!;book.replace(emptyList(),at("2026-11-09T09:05:00"))
        assertNull(book.nextAt);assertTrue(book.fire(armed,armed).isEmpty())
    }
    @Test fun dstGapIsSkippedAndOverlapUsesFirstInstant() {
        val ny=ZoneId.of("America/New_York")
        assertNull(TimePlanner.instant(LocalDate.of(2026,3,8),150,ny))
        assertEquals(Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(),TimePlanner.instant(LocalDate.of(2026,11,1),90,ny))
    }
    @Test fun simultaneousOwnersHaveOneSharedDeadlineAndNoLostOccurrences() {
        val c=config(TimeTriggers.AT);val book=TimeSchedule(zone)
        val owners=(0 until 1000).map { TimeOwner("rule$it","t",c) }
        book.replace(owners,at("2026-11-09T08:00:00"));val deadline=book.nextAt!!
        val begin=System.nanoTime();val events=book.fire(deadline,deadline)
        assertEquals(1000,events.size);assertEquals(1000,events.map { it.owner.key }.toSet().size)
        assertEquals(1000,book.size);assertEquals(at("2026-11-10T09:00:00"),book.nextAt)
        println("1000 simultaneous time owners: ${(System.nanoTime()-begin)/1_000_000.0} ms (host algorithm only)")
    }
    @Test fun routerTargetsOnlyOriginalOwnerAndConfiguration() {
        val spec=TriggerSpec(TimeTriggers.AT);val trigger=TriggerInstance(id="t",spec=spec)
        val rule=RuleDefinition(id="r",enabled=true,hook=null,triggers=listOf(trigger))
        val router=TriggerRouter();router.replace(listOf(rule,rule.copy(id="other")),1)
        val event=TriggerEvent(provider=TimeTriggers.AT,userId=0,values=mapOf("ruleId" to JsonPrimitive("r"),"triggerId" to JsonPrimitive("t"),"scheduleKey" to JsonPrimitive(TimeTriggers.parse(spec).fingerprint)))
        assertEquals(listOf("r"),router.candidates(event).map { it.rule.id })
        router.replace(listOf(rule.copy(name="rename")),2)
        assertEquals(1,router.candidates(event).size)
        router.replace(listOf(rule.copy(triggers=listOf(trigger.copy(spec=spec.copy(configuration=mapOf("time" to JsonPrimitive("10:00"))))))),3)
        assertTrue(router.candidates(event).isEmpty())
    }
    @Test fun malformedV1PlansFailClosedWithoutRandomRedraw() {
        val c=config(TimeTriggers.RANDOM,"count" to "2")
        val valid=TimePlanState("r","t",c,"2026-11-09",listOf(540,600))
        val invalid=listOf(
            valid.copy(minutes=listOf(540)), valid.copy(minutes=listOf(540,540)),
            valid.copy(configuration=c.copy(mode="BROKEN")), valid.copy(configuration=c.copy(start=c.end)),
            valid.copy(configuration=c.copy(weekdays=listOf(2))), valid.copy(cursor=3),
            valid.copy(configuration=c.copy(weekdays=listOf(1,1))), valid.copy(skipped=-1),
            valid.copy(configuration=config(TimeTriggers.AT)),
            valid.copy(configuration=config(TimeTriggers.PERIOD,"mode" to "INTERVAL","interval" to "17"),minutes=listOf(540,600)),
        )
        invalid.forEach {p->assertThrows(IllegalArgumentException::class.java) {TimeSchedule(zone,restored=TimeScheduleState(plans=listOf(p)))}}
        val roundTrip=Wire.json.decodeFromString<TimeScheduleState>(Wire.json.encodeToString(TimeScheduleState.serializer(),TimeScheduleState(plans=listOf(valid))))
        val restored=TimeSchedule(zone,restored=roundTrip);restored.replace(listOf(owner(c)),at("2026-11-09T08:00:00"))
        assertEquals(valid,restored.snapshot().plans.single())
    }
    @Test fun disablingBeforeFirstRestoreCannotReviveDurableRandomSlots() {
        val c=config(TimeTriggers.RANDOM,"count" to "2")
        val durable=TimePlanState("r","t",c,"2026-11-09",listOf(540,541))
        val book=TimeSchedule(zone,restored=TimeScheduleState(plans=listOf(durable)))
        book.replace(emptyList(),at("2026-11-09T08:00:00"))
        book.replace(listOf(owner(c)),at("2026-11-09T09:30:00"))
        assertEquals("2026-11-09",book.snapshot().plans.single().date)
        assertTrue(book.snapshot().plans.single().minutes.all {it>570})
    }

}
