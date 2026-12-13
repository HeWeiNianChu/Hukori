package com.hewei.hukori.screentools.pin

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class PinPoolReminderTimeParserTest {
    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        Calendar.getInstance().apply { clear(); set(year, month - 1, day, hour, minute) }.timeInMillis

    @Test fun relativeDateDoesNotLoseToItsStandaloneTime() {
        val now = at(2030, 5, 10, 10)
        assertEquals(at(2030, 5, 11, 15), PinPoolReminderTimeParser.findBest("明天下午3点开会", now)?.triggerAt)
        assertEquals(at(2030, 5, 13, 15, 30), PinPoolReminderTimeParser.findBest("大后天下午3点半", now)?.triggerAt)
    }
    @Test fun yearComesFromTheSuppliedClock() {
        assertEquals(at(2041, 11, 26, 14), PinPoolReminderTimeParser.findBest("11月26日 14:00", at(2041, 11, 25, 10))?.triggerAt)
    }
    @Test fun invalidOrPastExplicitDateDoesNotScheduleAnotherDay() {
        val now = at(2030, 5, 10, 10)
        assertNull(PinPoolReminderTimeParser.findBest("2030年2月31日 14:00", now))
        assertNull(PinPoolReminderTimeParser.findBest("2029年12月31日 下午3点", now))
    }
    @Test fun yearRolloverWithoutYearAndUnicodeDigitsRemainSupported() {
        assertEquals(at(2031, 1, 2, 15, 45), PinPoolReminderTimeParser.findBest("１月２日 下午３：４５", at(2030, 12, 31, 10))?.triggerAt)
    }
    @Test fun nextLocalDayKeepsHourAcrossDaylightSavingChange() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            assertEquals(at(2026, 3, 8, 10), PinPoolReminderTimeParser.findBest("10:00", at(2026, 3, 7, 12))?.triggerAt)
        } finally { TimeZone.setDefault(previous) }
    }
}
