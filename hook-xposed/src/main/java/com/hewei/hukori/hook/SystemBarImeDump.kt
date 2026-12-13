package com.hewei.hukori.hook

import com.hewei.hukori.runtime.SystemBarObservation
import java.io.InputStream

/** Retains only the framework nav-controller row. Other dump lines are discarded byte by byte. */
internal object SystemBarImeDump {
    private const val PREFIX = "mNavigationBarController="
    private val row = Regex("^mNavigationBarController=\\{mImeDrawsImeNavBar=(true|false) mNavigationBarFrame=(.+?) mShouldShowImeSwitcherWhenImeIsShown=(true|false)(?: .*)?}$")
    private val view = Regex("[^{}]+\\{[0-9a-fA-F]+ ([VIG])[^{}]*? (-?\\d+),(-?\\d+)-(-?\\d+),(-?\\d+)(?:[ #][^{}]*)?\\}")
    private fun unknown(message: String) = SystemBarObservation(null, null, message)

    fun read(input: InputStream, limit: Int = 256 * 1024): SystemBarObservation {
        var bytes = 0
        var prefixIndex = 0
        var rejected = false
        var capturing = false
        var matches = 0
        var result: SystemBarObservation? = null
        val captured = StringBuilder()
        fun endLine() {
            if (capturing) {
                matches++
                result = if (matches == 1) parseLine(captured.toString().trimEnd('\r'))
                    else unknown("输入法导航栏状态来源不唯一")
            }
            captured.setLength(0); prefixIndex = 0; rejected = false; capturing = false
        }
        val buffer = ByteArray(2048)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            bytes += count
            check(bytes <= limit) { "输入法状态超过读取上限" }
            for (index in 0 until count) {
                val c = (buffer[index].toInt() and 255).toChar()
                if (c == '\n') { endLine(); continue }
                if (capturing) {
                    check(captured.length < 4096) { "输入法导航栏状态行超过上限" }
                    captured.append(c)
                } else if (!rejected) {
                    if (prefixIndex == 0 && (c == ' ' || c == '\t')) continue
                    if (c == PREFIX[prefixIndex]) {
                        prefixIndex++
                        if (prefixIndex == PREFIX.length) { captured.append(PREFIX); capturing = true }
                    } else rejected = true
                }
            }
            buffer.fill(0, 0, count)
        }
        endLine()
        return result ?: unknown("输入法未提供可核对的导航栏实际状态")
    }
    fun parse(text: String): SystemBarObservation = text.byteInputStream().use { read(it) }
    private fun parseLine(text: String): SystemBarObservation {
        if (text == PREFIX + "No-op implementation") return SystemBarObservation(false, false)
        val match = row.matchEntire(text) ?: return unknown("输入法导航栏布局格式尚未核对")
        val draws = match.groupValues[1] == "true"
        val frame = match.groupValues[2]
        if (frame == "null") return if (!draws) SystemBarObservation(false, false)
            else unknown("输入法导航栏正在建立")
        val layout = view.matchEntire(frame) ?: return unknown("输入法导航栏布局格式尚未核对")
        val values = (2..5).map { layout.groupValues[it].toIntOrNull() }
        if (values.any { it == null }) return unknown("输入法导航栏布局不可读")
        val width = values[2]!!.toLong() - values[0]!!.toLong()
        val height = values[3]!!.toLong() - values[1]!!.toLong()
        if (width < 0 || height < 0) return unknown("输入法导航栏布局不可读")
        if (layout.groupValues[1] != "V" || width == 0L || height == 0L)
            return SystemBarObservation(false, if (draws) null else false)
        // View.toString omits parent visibility, clipping, animation and alpha. A visible flag
        // cannot prove pixels are visible; keep it unknown rather than fabricating a match.
        return SystemBarObservation(null, null, "输入法导航栏缺少父布局与动画的实际可见状态")
    }
}
