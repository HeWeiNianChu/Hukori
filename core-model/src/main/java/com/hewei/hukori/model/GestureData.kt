package com.hewei.hukori.model

/** Portable logical-display coordinates, never an Android parcel or a retained MotionEvent. */
data class GesturePointer(val id: Int, val tool: Int)
data class GestureCoords(val x: Float, val y: Float, val pressure: Float = 1f, val size: Float = 0f,
    val touchMajor: Float = 0f, val touchMinor: Float = 0f, val toolMajor: Float = 0f, val toolMinor: Float = 0f,
    val orientation: Float = 0f, val tilt: Float = 0f, val distance: Float = 0f) {
    fun values() = floatArrayOf(x,y,pressure,size,touchMajor,touchMinor,toolMajor,toolMinor,orientation,tilt,distance)
    fun validate() = require(values().all { it.isFinite() && kotlin.math.abs(it) <= 1_000_000f }) { "手势坐标无效" }
}
data class GestureSample(val timeMs: Long, val coords: List<GestureCoords>)
data class GestureMotion(val action: Int, val downMs: Long, val pointers: List<GesturePointer>,
    val samples: List<GestureSample>, val source: Int = 0x1002, val metaState: Int = 0, val buttonState: Int = 0,
    val edgeFlags: Int = 0, val flags: Int = 0) {
    val phase get() = action and 255
    val index get() = action shr 8
    val timeMs get() = samples.last().timeMs
    // Conservative retained-heap estimate, including list/object overhead. Not merely serialized bytes.
    val retainedBytes get() = 192 + pointers.size * 48 + samples.size * (64 + pointers.size * 112)
    fun shifted(originMs: Long) = copy(downMs = (downMs-originMs).coerceAtLeast(0), samples = samples.map { it.copy(timeMs = (it.timeMs-originMs).coerceAtLeast(0)) })
    fun cancel(at: Long = timeMs) = copy(action = 3, samples = listOf(samples.last().copy(timeMs = at)))
}
sealed interface GesturePacket {
    data class Geometry(val value: GestureGeometry) : GesturePacket
    data class Motion(val value: GestureMotion) : GesturePacket
    data class End(val reason: String, val truncated: Boolean) : GesturePacket
}
data class GestureSummary(val geometry: GestureGeometry, val durationMs: Long, val samples: Int,
    val events: Int, val segments: Int, val reason: String, val truncated: Boolean)

/** Shared by recording, untrusted imports and preflight. An incomplete stream is never playable. */
class GestureValidator {
    private var geometry: GestureGeometry? = null
    private var first: GestureGeometry? = null
    private var active = emptySet<Int>()
    private var down = -1L
    private var time = -1L
    private var count = 0
    private var events = 0
    private var segments = 0
    private var end: GesturePacket.End? = null
    fun accept(packet: GesturePacket) {
        require(end == null) { "手势结束标记后仍有数据" }
        when (packet) {
            is GesturePacket.Geometry -> {
                require(active.isEmpty()) { "显示几何改变前必须结束触点" }; packet.value.validate()
                geometry = packet.value; if (first == null) first = packet.value
                require(++segments <= 4096) { "手势几何段过多" }
            }
            is GesturePacket.End -> {
                require(active.isEmpty() && events > 0 && packet.reason.length in 1..128) { "手势未完整结束" }; end = packet
            }
            is GesturePacket.Motion -> {
                require(geometry != null); val m = packet.value
                require(m.action >= 0 && m.phase in setOf(0,1,2,3,5,6) && m.pointers.size in 1..32 && m.samples.size in 1..256)
                require(m.source == 0x1002 || m.source == 0x4002) { "只支持触屏或触笔手势" }
                val ids = m.pointers.map { it.id }.toSet()
                require(ids.size == m.pointers.size && m.pointers.all { it.id in 0..31 && it.tool in 0..5 })
                require(m.index < m.pointers.size && (m.phase in setOf(5,6) || m.index == 0))
                require(m.downMs in 0..m.samples.first().timeMs)
                for (s in m.samples) {
                    require(s.timeMs >= time && s.timeMs <= GestureLimits.DURATION_MS && s.coords.size == ids.size) { "手势时间或采样无效" }
                    s.coords.forEach(GestureCoords::validate); time = s.timeMs
                }
                require(m.samples.size == 1 || m.phase == 2) { "只有移动事件可包含历史采样" }
                when (m.phase) {
                    0 -> { require(active.isEmpty() && ids.size == 1); down = m.downMs; active = ids }
                    5 -> { require(active.isNotEmpty() && ids == active + m.pointers[m.index].id && ids.size == active.size+1); active = ids }
                    6 -> { require(ids == active && ids.size > 1); active = active - m.pointers[m.index].id }
                    1 -> { require(ids == active && ids.size == 1); active = emptySet() }
                    3 -> { require(ids == active && active.isNotEmpty()); active = emptySet() }
                    2 -> require(ids == active && active.isNotEmpty())
                }
                require(m.downMs == down) { "触点 downTime 不一致" }
                count += m.samples.size; require(count <= GestureLimits.SAMPLES); events++
            }
        }
    }
    fun finish(): GestureSummary {
        val e = requireNotNull(end) { "手势文件缺少完整结束标记" }
        return GestureSummary(requireNotNull(first), time.coerceAtLeast(0), count, events, segments, e.reason, e.truncated)
    }
}

object GestureTransform {
    fun motion(m: GestureMotion, from: GestureGeometry, to: GestureGeometry, fit: GestureFit): GestureMotion {
        if (fit == GestureFit.ORIGINAL) { require(from == to) { "屏幕尺寸或方向与录制不一致" }; return m }
        val turns = if (fit == GestureFit.ROTATE_SCALE) (to.rotation-from.rotation+4)%4 else 0
        return m.copy(samples = m.samples.map { s -> s.copy(coords = s.coords.map { c ->
            val u = c.x / from.width; val v = c.y / from.height
            val (x,y) = when(turns) { 1 -> v to (1-u); 2 -> (1-u) to (1-v); 3 -> (1-v) to u; else -> u to v }
            val angle = c.orientation - turns * (Math.PI.toFloat()/2)
            c.copy(x = x * to.width, y = y * to.height, orientation = ((angle+Math.PI.toFloat()/2)%Math.PI.toFloat()+Math.PI.toFloat())%Math.PI.toFloat()-Math.PI.toFloat()/2)
        }) })
    }
    fun time(relativeMs: Long, speed: Double): Long {
        require(relativeMs in 0..GestureLimits.DURATION_MS && speed.isFinite() && speed in 0.1..10.0)
        return kotlin.math.round(relativeMs/speed).toLong()
    }
}
