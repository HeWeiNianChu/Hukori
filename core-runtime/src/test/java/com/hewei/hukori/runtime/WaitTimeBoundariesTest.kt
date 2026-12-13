package com.hewei.hukori.runtime

import com.hewei.hukori.model.StateConditions
import org.junit.Assert.*
import org.junit.Test
import java.time.*

class WaitTimeBoundariesTest {
    private fun at(value:String) = ZonedDateTime.parse(value)
    @Test fun overnightAndFullDayRangesScheduleOnlyTruthChanges() {
        val range=StateConditions.MinuteRange(22*60,6*60)
        assertEquals(at("2026-11-24T06:00:00+08:00"),WaitTimeBoundaries.next(range,at("2026-11-23T23:00:00+08:00")))
        assertEquals(at("2026-11-23T22:00:00+08:00"),WaitTimeBoundaries.next(range,at("2026-11-23T06:00:00+08:00")))
        assertNull(WaitTimeBoundaries.next(StateConditions.MinuteRange(0,0),at("2026-11-23T23:59:00Z")))
    }
    @Test fun springGapAndFallOverlapUseRealInstants() {
        val zone=ZoneId.of("America/New_York")
        val spring=ZonedDateTime.of(2026,3,8,1,59,0,0,zone)
        val gap=StateConditions.MinuteRange(150,240)
        assertEquals(Instant.parse("2026-03-08T07:00:00Z"),WaitTimeBoundaries.next(gap,spring)!!.toInstant())
        val overlap=StateConditions.MinuteRange(90,120)
        val first=ZonedDateTime.ofLocal(LocalDateTime.of(2026,11,1,1,45),zone,ZoneOffset.ofHours(-4))
        val rollback=WaitTimeBoundaries.next(overlap,first)!!
        assertEquals(Instant.parse("2026-11-01T06:00:00Z"),rollback.toInstant())
        assertEquals(Instant.parse("2026-11-01T06:30:00Z"),WaitTimeBoundaries.next(overlap,rollback)!!.toInstant())
    }
    @Test fun weekdaysSkipMidnightsThatDoNotChangeTruth() {
        val workdays=StateConditions.Weekdays(setOf(1,2,3,4,5))
        assertEquals(at("2026-11-28T00:00:00Z"),WaitTimeBoundaries.next(workdays,at("2026-11-23T12:00:00Z")))
        assertNull(WaitTimeBoundaries.next(StateConditions.Weekdays((1..7).toSet()),at("2026-11-23T12:00:00Z")))
    }
    @Test fun dateRangeIncludesItsLastDayAndStopsSchedulingAfterward() {
        val dates=StateConditions.Dates(LocalDate.of(2026,11,23),LocalDate.of(2026,11,25))
        assertEquals(at("2026-11-26T00:00:00Z"),WaitTimeBoundaries.next(dates,at("2026-11-25T23:59:59Z")))
        assertNull(WaitTimeBoundaries.next(dates,at("2026-11-26T00:00:00Z")))
    }
}
