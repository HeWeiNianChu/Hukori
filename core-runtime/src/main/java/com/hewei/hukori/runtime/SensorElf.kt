package com.hewei.hukori.runtime

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.tukaani.xz.XZInputStream

/** Only symbol metadata is retained. No executable bytes, guessed offsets or ROM allowlist. */
object SensorElf {
    const val MAX_FILE = 64 * 1024 * 1024
    private const val MAX_DEBUG = 16 * 1024 * 1024
    private const val PREFIX = "_ZN7android13SensorService9UidPolicy"
    const val READ = "${PREFIX}11isUidActiveEj"
    const val UPDATE = "${PREFIX}17updateOverrideUidEjbb"
    const val ADD = "${PREFIX}14addOverrideUidEjb"
    const val RESET = "${PREFIX}17removeOverrideUidEj"
    const val VTABLE = "_ZTVN7android13SensorService9UidPolicyE"
    const val DESTRUCTOR = "${PREFIX}D1Ev"
    const val DELETE = "${PREFIX}D0Ev"
    const val GONE = "${PREFIX}9onUidGoneEjb"
    const val ACTIVE = "${PREFIX}11onUidActiveEj"
    const val IDLE = "${PREFIX}9onUidIdleEjb"
    private val ordered = listOf(READ, UPDATE, ADD, RESET, DESTRUCTOR, DELETE, GONE, ACTIVE, IDLE, VTABLE)
    private val wanted = ordered.toSet()
    data class Symbol(val value: Long, val size: Long, val type: Int)
    data class Image(val bits: Int, val machine: Int, val symbols: Map<String, Symbol>) {
        fun addresses(): LongArray {
            require(symbols[READ] != null) { "缺少 UidPolicy::isUidActive" }
            listOf(DESTRUCTOR, DELETE, GONE, ACTIVE, IDLE).forEach { require(symbols[it] != null) { "缺少 UidPolicy 对象类型验证符号：$it" } }
            symbols.forEach { (name, symbol) -> require(symbol.type == (if(name == VTABLE) 1 else 2) && symbol.size > 0) }
            return ordered.flatMap { name -> listOf(symbols[name]?.value ?: 0, symbols[name]?.size ?: 0) }.toLongArray()
        }
    }
    fun parse(bytes: ByteArray): Image = parse(bytes, true)
    private fun parse(bytes: ByteArray, nested: Boolean): Image {
        require(bytes.size in 52..MAX_FILE) { "传感器 ELF 长度无效" }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getInt(0) == 0x464c457f && bytes[5] == 1.toByte() && bytes[6] == 1.toByte()) { "仅支持已验证的小端 ELF" }
        val wide = when (bytes[4].toInt()) { 1 -> false; 2 -> true; else -> error("ELF class 无效") }
        val header = if (wide) 64 else 52
        require(bytes.size >= header && b.getShort(16).toInt() == 3) { "需要共享 ELF" }
        fun u16(at: Int) = b.getShort(at).toInt() and 65535
        fun u32(at: Int) = b.getInt(at).toLong() and 0xffffffffL
        fun word(at: Int) = if (wide) b.getLong(at).also { require(it >= 0) } else u32(at)
        fun range(offset: Long, size: Long): Int {
            require(offset >= 0 && size >= 0 && offset <= bytes.size.toLong() - size) { "ELF 区段超出输入边界" }
            return offset.toInt()
        }
        val offset = word(if (wide) 40 else 32)
        val stride = u16(if (wide) 58 else 46)
        val count = u16(if (wide) 60 else 48)
        val strings = u16(if (wide) 62 else 50)
        require(stride == if (wide) 64 else 40)
        require(count in 1..4096 && strings in 1 until count) { "ELF 区段数量/名称表无效" }
        range(offset, stride.toLong() * count)
        data class Section(val name: Int, val type: Int, val offset: Long, val size: Long, val link: Int, val entry: Long)
        val sections = (0 until count).map { i ->
            val at = offset.toInt() + i * stride
            Section(u32(at).toInt(), u32(at + 4).toInt(), word(at + if (wide) 24 else 16),
                word(at + if (wide) 32 else 20), u32(at + if (wide) 40 else 24).toInt(), word(at + if (wide) 56 else 36))
        }
        fun string(section: Section, index: Int): String {
            require(section.type == 3 && index >= 0 && index < section.size)
            val start = range(section.offset, section.size) + index
            val endLimit = minOf((section.offset + section.size).toInt(), start + 1024)
            var end = start
            while (end < endLimit && bytes[end] != 0.toByte()) end++
            require(end < endLimit) { "ELF 字符串未终止或过长" }
            return String(bytes, start, end - start, Charsets.UTF_8)
        }
        val found = linkedMapOf<String, Symbol>()
        fun add(name: String, symbol: Symbol) {
            require(symbol.value > 0 && symbol.size > 0) { "ELF 符号地址或长度无效" }
            val old = found.put(name, symbol)
            require(old == null || old == symbol) { "ELF 符号存在歧义：$name" }
        }
        for (section in sections) {
            if (section.type != 2 && section.type != 11) continue
            require(section.entry == if (wide) 24L else 16L)
            require(section.size % section.entry == 0L && section.size / section.entry <= 250000)
            require(section.link in sections.indices)
            val start = range(section.offset, section.size)
            repeat((section.size / section.entry).toInt()) { i ->
                val at = start + i * section.entry.toInt()
                val name = string(sections[section.link], u32(at).toInt())
                if (name in wanted && u16(at + if (wide) 6 else 14) != 0) add(name,
                    Symbol(word(at + if (wide) 8 else 4), word(at + if (wide) 16 else 8), bytes[at + if (wide) 4 else 12].toInt() and 15))
            }
        }
        if (nested) {
            val debug = sections.filter { string(sections[strings], it.name) == ".gnu_debugdata" }
            require(debug.size <= 1) { "重复的 ELF debugdata" }
            debug.singleOrNull()?.let { section ->
                val start = range(section.offset, section.size)
                val decompressed = XZInputStream(ByteArrayInputStream(bytes, start, section.size.toInt()), 8192).use { stream ->
                    val data = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (true) { val n = stream.read(chunk); if (n == -1) break; require(data.size() <= MAX_DEBUG - n) { "ELF debugdata 超出预算" }; data.write(chunk, 0, n) }
                    data.toByteArray()
                }
                val inner = parse(decompressed, false)
                require(inner.bits == if (wide) 64 else 32); require(inner.machine == u16(18))
                inner.symbols.forEach(::add)
            }
        }
        return Image(if (wide) 64 else 32, u16(18), found)
    }
}
