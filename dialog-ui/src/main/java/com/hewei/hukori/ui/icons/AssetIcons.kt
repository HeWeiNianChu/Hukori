package com.hewei.hukori.ui.icons

import android.util.LruCache
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap
import com.hewei.hukori.artwork.legacy.MiuixIcons
import com.hewei.hukori.artwork.legacy.extended.Layers

/** Vector data with O(log N) binary index lookup and bounded cache; zero startup JSON parsing. */
internal object AssetIcons {
    private val common = mapOf(
        "Bolt" to listOf("M10.67 21c-.35 0-.62-.31-.57-.66L11 14H7.5c-.88 0-.33-.75-.31-.78 1.26-2.23 3.15-5.53 5.65-9.93a.577.577 0 0 1 1.07.37l-.9 6.34h3.51c.4 0 .62.19.4.66-3.29 5.74-5.2 9.09-5.75 10.05-.1.18-.29.29-.5.29z"),
        "Code" to listOf("M8.7 15.9 4.8 12l3.9-3.9a.984.984 0 0 0 0-1.4.984.984 0 0 0-1.4 0l-4.59 4.59a.996.996 0 0 0 0 1.41l4.59 4.6c.39.39 1.01.39 1.4 0a.984.984 0 0 0 0-1.4zm6.6 0 3.9-3.9-3.9-3.9a.984.984 0 0 1 0-1.4.984.984 0 0 1 1.4 0l4.59 4.59c.39.39.39 1.02 0 1.41l-4.59 4.6a.984.984 0 0 1-1.4 0 .984.984 0 0 1 0-1.4z"),
        "Terminal" to listOf("M20 4H4a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h16c1.1 0 2-.9 2-2V6a2 2 0 0 0-2-2zm0 14H4V8h16v10zm-8-2c0-.55.45-1 1-1h4c.55 0 1 .45 1 1s-.45 1-1 1h-4c-.55 0-1-.45-1-1zM6.79 9.71a.996.996 0 0 1 1.41 0l2.59 2.59c.39.39.39 1.02 0 1.41L8.2 16.3a.996.996 0 1 1-1.41-1.41L8.67 13l-1.88-1.88a.996.996 0 0 1 0-1.41z"),
    )

    private class BinaryIconIndex(private val bytes: ByteArray) {
        val count: Int
        private val payloadStart: Int

        init {
            require(bytes.size >= 12 &&
                bytes[0] == 'H'.code.toByte() &&
                bytes[1] == 'K'.code.toByte() &&
                bytes[2] == 'I'.code.toByte() &&
                bytes[3] == '1'.code.toByte()) { "Invalid icon index header" }
            count = readInt(4)
            payloadStart = 8 + (count + 1) * 4
            require(count >= 0 && payloadStart <= bytes.size) { "Corrupt icon index table" }
        }

        private fun readInt(pos: Int): Int =
            ((bytes[pos].toInt() and 0xFF) shl 24) or
                ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)

        private fun readUShort(pos: Int): Int =
            ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)

        private fun entryPos(index: Int): Int = payloadStart + readInt(8 + index * 4)

        private fun compareNameAt(entryOffset: Int, query: ByteArray): Int {
            val nameLen = readUShort(entryOffset)
            val nameStart = entryOffset + 2
            val len = minOf(nameLen, query.size)
            for (i in 0 until len) {
                val diff = (bytes[nameStart + i].toInt() and 0xFF) - (query[i].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return nameLen - query.size
        }

        fun findPaths(name: String): List<String>? {
            val query = name.toByteArray(Charsets.UTF_8)
            var low = 0
            var high = count - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val pos = entryPos(mid)
                val cmp = compareNameAt(pos, query)
                when {
                    cmp < 0 -> low = mid + 1
                    cmp > 0 -> high = mid - 1
                    else -> {
                        var cursor = pos + 2 + readUShort(pos)
                        val pathCount = readUShort(cursor)
                        cursor += 2
                        val paths = ArrayList<String>(pathCount)
                        repeat(pathCount) {
                            val pathLen = readUShort(cursor)
                            cursor += 2
                            paths.add(String(bytes, cursor, pathLen, Charsets.UTF_8))
                            cursor += pathLen
                        }
                        return paths
                    }
                }
            }
            return null
        }

        fun names(): List<String> {
            val result = ArrayList<String>(count)
            for (i in 0 until count) {
                val pos = entryPos(i)
                val nameLen = readUShort(pos)
                result.add(String(bytes, pos + 2, nameLen, Charsets.UTF_8))
            }
            return result
        }
    }

    private val binarySets = ConcurrentHashMap<String, BinaryIconIndex>()
    private val jsonSets = ConcurrentHashMap<String, JsonObject>()
    private val cache = LruCache<String, ImageVector>(160)

    private fun binaryIndex(family: String): BinaryIconIndex? {
        binarySets[family]?.let { return it }
        val stream = javaClass.getResourceAsStream("/icons/$family.hki") ?: return null
        val loaded = BinaryIconIndex(stream.use { it.readBytes() })
        return binarySets.putIfAbsent(family, loaded) ?: loaded
    }

    private fun jsonFallback(family: String): JsonObject = jsonSets.getOrPut(family) {
        val text = checkNotNull(javaClass.getResourceAsStream("/icons/$family.json")).bufferedReader().use { it.readText() }
        Json.parseToJsonElement(text).jsonObject
    }

    private fun resolvePaths(family: String, name: String): List<String>? {
        if (family == "material") common[name]?.let { return it }
        binaryIndex(family)?.let { return it.findPaths(name) }
        return jsonFallback(family)[name]?.jsonArray?.map { it.jsonPrimitive.content }
    }

    fun entries(family: String): List<IconEntry> {
        val names = binaryIndex(family)?.names() ?: jsonFallback(family).keys.sorted()
        return names.map { name -> IconEntry("$family:$name", name, family) { vector(family, name) } }
    }

    fun vector(family: String, name: String): ImageVector {
        val key = "$family:$name"
        cache[key]?.let { return it }
        val paths = resolvePaths(family, name) ?: return MiuixIcons.Layers
        val built = ImageVector.Builder(key, 24.dp, 24.dp, 24f, 24f).apply {
            paths.forEach { value ->
                addPath(
                    pathData = PathParser().parsePathString(value).toNodes(),
                    fill = if (family == "material") SolidColor(Color.Black) else null,
                    stroke = if (family == "tabler") SolidColor(Color.Black) else null,
                    strokeLineWidth = 2f,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            }
        }.build()
        synchronized(cache) {
            cache[key]?.let { return it }
            cache.put(key, built)
            return built
        }
    }
}
