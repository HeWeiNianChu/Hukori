package com.hewei.hukori.model

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class StateConditionsTest {
    private fun node(id: String, vararg values: Pair<String, String>) = ScriptNode(provider = id, configuration = values.associate { it.first to JsonPrimitive(it.second) })
    private fun matches(id: String, at: String, vararg values: Pair<String, String>) =
        (StateConditions.parse(node(id, *values)).content as StateConditions.TimeSpec).matches(ZonedDateTime.parse(at))
    @Test fun normalAndOvernightRangesIncludeStartAndExcludeEnd() {
        for ((start, end) in listOf("09:00" to "18:00", "23:00" to "02:00")) {
            assertTrue(matches(StateConditions.TIME_RANGE, "2026-11-20T${start}:00+08:00", "start" to start, "end" to end))
            assertFalse(matches(StateConditions.TIME_RANGE, "2026-11-20T${end}:00+08:00", "start" to start, "end" to end))
        }
        assertTrue(matches(StateConditions.TIME_RANGE, "2026-11-21T00:00:00+08:00", "start" to "23:00", "end" to "02:00"))
        assertTrue(matches(StateConditions.TIME_RANGE, "2026-11-21T01:59:59.999+08:00", "start" to "23:00", "end" to "02:00"))
        assertFalse(matches(StateConditions.TIME_RANGE, "2026-11-21T12:00:00+08:00", "start" to "23:00", "end" to "02:00"))
        assertThrows(IllegalArgumentException::class.java) { StateConditions.parse(node(StateConditions.TIME_RANGE, "start" to "00:00", "end" to "00:00")) }
        listOf("24:00", "9:00", "12:60", "abc").forEach { value -> assertThrows(IllegalArgumentException::class.java) { StateConditions.minute(value) } }
    }
    @Test fun weekdaysUseTodayAndIsoDatesAreStrictAndInclusive() {
        assertFalse(matches(StateConditions.CALENDAR, "2026-11-21T01:00:00+08:00", "weekdays" to "5"))
        assertTrue(matches(StateConditions.CALENDAR, "2026-11-21T01:00:00+08:00", "weekdays" to "6,7"))
        assertTrue(matches(StateConditions.CALENDAR, "2028-02-29T12:00:00Z", "mode" to "DATE", "date" to "2028-02-29"))
        for (day in listOf("2026-11-20", "2026-11-21")) assertTrue(matches(StateConditions.CALENDAR, "${day}T23:59:59Z", "mode" to "RANGE", "startDate" to "2026-11-20", "endDate" to "2026-11-21"))
        for (bad in listOf("2026-02-29", "2026-13-01", "0000-01-01", "2026-1-01")) assertThrows(IllegalArgumentException::class.java) { StateConditions.date(bad) }
        for (bad in listOf("", "0", "8", "1,1", "1,")) assertThrows(IllegalArgumentException::class.java) { StateConditions.parse(node(StateConditions.CALENDAR, "weekdays" to bad)) }
        assertThrows(IllegalArgumentException::class.java) { StateConditions.parse(node(StateConditions.CALENDAR, "mode" to "RANGE", "startDate" to "2026-12-01", "endDate" to "2026-11-01")) }
    }
    @Test fun hiddenCalendarBranchesDoNotResolveStaleReferences() {
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = listOf("missing")
            override fun get(kind: InputReferences.Kind, name: String): InputReferences.Value? = error("hidden field requested $name")
        }
        val weekday = SystemControls.resolve(node(StateConditions.CALENDAR, "weekdays" to "5", "date" to "{missing}", "startDate" to "{missing}", "endDate" to "{missing}"), source)
        assertTrue((weekday.content as StateConditions.TimeSpec).matches(ZonedDateTime.parse("2026-11-20T12:00:00Z")))
        val date = SystemControls.resolve(node(StateConditions.CALENDAR, "mode" to "DATE", "date" to "2026-11-20", "weekdays" to "{missing}", "startDate" to "{missing}", "endDate" to "{missing}"), source)
        assertTrue((date.content as StateConditions.TimeSpec).matches(ZonedDateTime.parse("2026-11-20T12:00:00Z")))
        val range = SystemControls.resolve(node(StateConditions.CALENDAR, "mode" to "RANGE", "startDate" to "2026-11-20", "endDate" to "2026-11-21", "weekdays" to "{missing}", "date" to "{missing}"), source)
        assertTrue((range.content as StateConditions.TimeSpec).matches(ZonedDateTime.parse("2026-11-21T12:00:00Z")))
    }
    @Test fun currentZoneAndDstOverlapBothUseLocalWallClock() {
        val plan = StateConditions.parse(node(StateConditions.TIME_RANGE, "start" to "01:00", "end" to "02:00")).content as StateConditions.TimeSpec
        val ny = ZoneId.of("America/New_York")
        for (instant in listOf("2026-11-01T05:30:00Z", "2026-11-01T06:30:00Z")) assertTrue(plan.matches(Instant.parse(instant).atZone(ny)))
        assertFalse(plan.matches(Instant.parse("2026-11-01T07:00:00Z").atZone(ny)))
        assertFalse(plan.matches(Instant.parse("2026-11-01T05:30:00Z").atZone(ZoneId.of("Asia/Shanghai"))))
        val spring = StateConditions.parse(node(StateConditions.TIME_RANGE, "start" to "02:00", "end" to "03:00")).content as StateConditions.TimeSpec
        assertFalse(spring.matches(Instant.parse("2026-03-08T07:00:00Z").atZone(ny)))
    }
    @Test fun validateBatteryPackageAndInactiveFieldsWithoutWeakeningSharedWire() {
        for (value in listOf("-1", "101", "20.5", "NaN")) assertThrows(IllegalArgumentException::class.java) { StateConditions.parse(node(StateConditions.BATTERY_LEVEL, "value" to value)) }
        for (value in listOf("0", "100")) StateConditions.parse(node(StateConditions.BATTERY_LEVEL, "value" to value))
        for (value in listOf("", "com..app", "com.app\ncom.other", "app-*")) assertThrows(IllegalArgumentException::class.java) { StateConditions.parse(node(StateConditions.APP, "packageName" to value)) }
        StateConditions.parse(node(StateConditions.APP), template = true)
        StateConditions.parse(node(StateConditions.APP, "packageName" to "com.hewei.hukori"))
        StateConditions.parse(node(StateConditions.CALENDAR, "mode" to "WEEKDAYS", "date" to "unfinished"))
        assertThrows(IllegalArgumentException::class.java) { StateConditions.parse(node(StateConditions.CHARGING, "state" to "MAYBE")) }
    }
    @Test fun nestedAndResolvedTextInputsKeepRuntimeAndValidationBoundaries() {
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = if (kind == InputReferences.Kind.CONTEXT) listOf("end") else emptyList()
            override fun get(kind: InputReferences.Kind, name: String) = if (kind == InputReferences.Kind.CONTEXT && name == "end") InputReferences.Value("02:00") else null
        }
        val dynamic = node(StateConditions.TIME_RANGE, "start" to "23:00", "end" to "{end}")
        assertNull(SystemControls.parse(dynamic, deferred = true).content)
        assertEquals(StateConditions.MinuteRange(1380,120),SystemControls.resolve(dynamic,source).content)
        val bound = node(StateConditions.TIME_RANGE, "start" to "23:00").copy(boundParameters=mapOf("end" to JsonPrimitive("02:00")))
        assertEquals(StateConditions.MinuteRange(1380,120),SystemControls.parse(bound).content)
        val nested=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
            FlowBranch(condition=FlowCondition(node=node(StateConditions.CHARGING)),block=FlowBlock(emptyList()))))))
        assertEquals(StateConditions.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,actions=listOf(nested)))) { error("unused") })
        assertEquals(SystemControls.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,conditions=listOf(node(SystemControls.SCREEN_MATCH))))) { error("unused") })
        assertEquals(ConnectivityCapabilities.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook=null,conditions=listOf(node(ConnectivityCapabilities.WIFI_CONNECTION))))) { error("unused") })
    }
    @Test fun providersSerializeResolveAndRequireTheirOwnRuntime() {
        assertEquals(8, StateConditions.providers.size)
        for (definition in StateConditions.definitions) {
            CapabilityRules.validate(definition)
            val args = if (definition.script!!.provider == StateConditions.APP) mapOf("packageName" to JsonPrimitive("com.hewei.hukori")) else emptyMap()
            val rule = RuleDefinition(hook = null, conditions = listOf(ScriptNode(component = CapabilityRef(definition.id, definition.version, args), invert = true)))
            val resolved = CapabilityRules.resolve(rule) { definition }
            Wire.validateRule(resolved)
            assertEquals(StateConditions.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { definition })
            assertEquals(rule, Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(RuleDefinition.serializer(), rule)))
            assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(resolved.copy(actions = resolved.conditions, conditions = emptyList())) }
        }
    }
}
