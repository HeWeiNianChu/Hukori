package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

class CapabilityUnavailable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

interface ScreenPowerPort : AutoCloseable {
    /** Observe topology once; conditions never poll displays or install power hooks. */
    fun observeDisplays() {}
    fun displays(): List<DeviceDisplay>
    /** MAIN has an independent route; all other selections share the bounded physical topology. */
    fun displays(mainOnly: Boolean): List<DeviceDisplay> = displays().let { if(mainOnly) it.filter { d -> d.primary } else it }
    /** Read-only validation of every target, before the first panel submission. */
    fun prepareControl(displays: List<DeviceDisplay>) {}
    /** Mutate one physical display. Other display operations may proceed concurrently. */
    fun apply(display: DeviceDisplay, enabled: Boolean, connected: Boolean = true): Map<String, String>
    fun failures(): Map<String, String> = emptyMap()
    fun failure(id: String): String? = failures()[id]
    fun sleeping(id: String): Boolean = false
    fun disconnected(id: String): Boolean = false
}
fun interface TouchIdleReader { fun readMillis(spec: TouchIdleSpec, token: RunToken): Long }

class DeviceRuntime(private val screens: (RunToken, (ScreenControlManager) -> Any?) -> Any?, private val touch: TouchIdleReader, private val guard: (RunToken) -> Unit = {}) {
    private data class SampleKey(val source: TouchSource, val displays: DisplaySelection)
    fun register(handlers: CapabilityHandlers) {
        DeviceCapabilities.providers.forEach { id -> handlers.registerPrepared(id, { node ->
            val plan = DeviceCapabilities.parse(node)
            val sampleKey = (plan as? DevicePlan.Touch)?.spec?.let { SampleKey(it.source,it.displays) }
            PreparedScript { _, token ->
                token.check(); guard(token)
                when(plan) {
                    is DevicePlan.ScreenControl -> screens(token) { it.control(plan.displays, plan.operation, token) }
                    is DevicePlan.ScreenMatch -> screens(token) { it.matches(plan.displays, plan.state, plan.mode,token) }
                    DevicePlan.RetiredScreen -> throw CapabilityUnavailable(LegacyScreenCapabilities.MESSAGE)
                    is DevicePlan.Touch -> {
                        val key = requireNotNull(sampleKey)
                        val millis = (token.nativeSamples[key] as? Long) ?: touch.readMillis(plan.spec, token).also {
                            if(it < 0) throw CapabilityUnavailable("触摸时间无效")
                            if(token.nativeCondition) token.nativeSamples[key] = it
                        }
                        val value = millis / plan.spec.unit.millis
                        plan.comparison?.matches(value, plan.threshold) ?: value
                    }
                }
            }
        }, ConditionHandler { it as? Boolean ?: error("原生条件必须返回 Boolean") }) }
    }
}

/** Parses only timestamp/device association fields; never retains coordinates or raw diagnostic text. */
object RawTouchSnapshot {
    private const val MAX_TEXT_CHARS=4*1024*1024
    private const val MAX_RECORDS=256
    data class Record(val deviceId: Int, val displayId: Int?, val whenNanos: Long)
    fun parse(text: String): List<Record> {
        if(text.length>MAX_TEXT_CHARS)throw CapabilityUnavailable("原始触摸快照超出解析预算")
        val records = ArrayList<Record>()
        var device = -1; var display: Int? = null; var touchDevice = false; var raw = false
        var reader = false
        fun finishRaw(time: Long = 0) {
            if(raw && device >= 0 && touchDevice) {
                if(records.size>=MAX_RECORDS)throw CapabilityUnavailable("原始触摸设备记录超出预算")
                records += Record(device,display,time)
            }
            raw = false
        }
        text.lineSequence().forEach { line ->
            val s = line.trim()
            if(s.startsWith("Input Reader State")) { reader = true; return@forEach }
            if(reader && line.isNotEmpty() && !line[0].isWhitespace()) { finishRaw(); reader = false }
            if(!reader) return@forEach
            if(s.startsWith("Device ")) {
                finishRaw()
                device = s.substringAfter("Device ").substringBefore(':').toIntOrNull() ?: -1
                display = null; touchDevice = false
            }
            if(s.startsWith("Sources:")) touchDevice = s.contains("TOUCHSCREEN") || s.substringAfter(':').trim().removePrefix("0x").toLongOrNull(16)?.let { it and 0x1002 == 0x1002L } == true
            // The viewport is the resolved logical display, unlike AssociatedDisplay's unique-id string.
            if(s.contains("Viewport") && s.contains("displayId=")) display = numberAfter(s, "displayId=")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
            if(s.startsWith("Last Raw Touch:")) { finishRaw(); raw = true }
            else if(raw && s.startsWith("When:")) finishRaw(s.substringAfter(':').trim().toLongOrNull() ?: 0)
            else if(raw && (s.startsWith("Last Cooked") || s.startsWith("Stylus Fusion"))) finishRaw()
        }
        finishRaw()
        return records
    }
    private fun numberAfter(s: String, key: String): Long? {
        val start = s.indexOf(key).takeIf { it >= 0 }?.plus(key.length) ?: return null
        var end = start
        while(end < s.length && (s[end].isDigit() || s[end] == '-')) end++
        return s.substring(start, end).toLongOrNull()
    }
    fun idleMillis(records: List<Record>, logicalIds: Set<Int>, nowMillis: Long): Long {
        if(records.isEmpty()) throw CapabilityUnavailable("系统没有可用的原始触摸时间记录")
        if(records.any { it.displayId == null }) throw CapabilityUnavailable("原始触摸记录缺少明确的显示关联")
        val selected = records.filter { it.displayId in logicalIds }
        // A selected display without a touch device cannot hide a newer unknown touch record.
        if(selected.isEmpty()) throw CapabilityUnavailable("目标屏幕没有原始触摸记录")
        if(selected.any { it.whenNanos <= 0 }) throw CapabilityUnavailable("目标触摸设备尚无有效时间记录")
        val lastMillis = selected.maxOf { it.whenNanos } / 1_000_000
        if(lastMillis > nowMillis) throw CapabilityUnavailable("原始触摸时钟不一致")
        return nowMillis - lastMillis
    }
}
